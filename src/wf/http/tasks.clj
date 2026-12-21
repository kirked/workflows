;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.tasks
  "/task (Camunda 7.24), without its variable resources (wf.http.variables), comments and
   attachments (wf.http.notes): single task, basic list and count, create, update, delete, the
   lifecycle operations and identity links. Forms are not provided yet."
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.taskquery :as taskquery]
            [wf.http.variables :as variables]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.service.instance :as instance]
            [wf.service.note :as note]
            [wf.service.task :as task]))

;;; Rows

(defn dtos
  "Task DTOs of :task rows."
  [{:keys [instances]} rows]
  (let [info (instance/definition-info
               instances (map #(some-> (:processDefinitionId %) id/text->uuid) rows))]
    (mapv (fn [r]
            (-> (select-keys r [:name :assignee :owner :created :lastUpdated :due :followUp
                                :description :executionId :priority :processInstanceId
                                :taskDefinitionKey :formKey])
                (assoc :id (or (:clientId r) (:id r))
                       :parentTaskId (or (:parentClientId r) (:parentTaskId r))
                       :delegationState (some-> (:delegationState r) str/upper-case)
                       :processDefinitionId (:text (get info (some-> (:processDefinitionId r)
                                                                     id/text->uuid)))
                       :suspended (boolean (:suspended r))
                       :taskState (if (:lastUpdated r) "Updated" "Created")
                       :caseExecutionId nil :caseDefinitionId nil :caseInstanceId nil
                       :camundaFormRef nil :tenantId nil)))
          rows)))

(defn- no-match
  [req]
  (dto/fail 404 "InvalidRequestException" (str "No matching task with id " (dto/path req :id))))

(defn- row
  [svc req]
  (first (dto/fetch svc (authz/scoped {:entity :task
                                       :filter {"taskId" (dto/path-uuid req :id)}}))))

;;; Errors

(defn- failure
  "Camunda's answer to a failed operation `op`."
  [op task-id e]
  (let [{t :type} (ex-data e)
        complete? (= :complete op)
        prefix (if complete? (str "Cannot complete task " task-id ": ") "")
        bpmn? (#{:bpmn-error :escalate} op)]
    (cond
      (= :task/not-found t)
      (let [msg (str prefix (ex-message e))]
        (cond
          complete? (dto/fail 500 "RestException" msg 0)
          bpmn? (dto/fail 404 "RestException" msg 0)
          (#{:unclaim :assignee} op) (dto/fail 400 "NotFoundException" msg 0)
          :else (dto/fail 500 "NullValueException" msg 0)))
      (= :engine/suspended t)
      (let [msg (str prefix "ENGINE-03043 task with id '" task-id "' is suspended.")]
        (cond
          complete? (dto/fail 500 "RestException" msg 0)
          bpmn? (dto/fail 400 "RestException" msg 0)
          :else (dto/fail 400 "SuspendedEntityInteractionException" msg 0)))
      (= :task/propagation t) (dto/fail 500 "ProcessEngineException" (ex-message e) 0)
      (= :engine/task-claimed t) (dto/fail 500 "TaskAlreadyClaimedException" (ex-message e) 0)
      (= :engine/no-escalation-handler t) (dto/fail 500 "ProcessEngineException" (ex-message e) 0)
      (some-> t namespace #{"engine" "command"}) (dto/fail 500 "RestException" (str prefix (ex-message e)) 0)
      :else (throw e))))

(defn- operate!
  [svc req op command]
  (let [task-id (dto/path-uuid req :id)]
    (try
      (task/execute! svc task-id command (dto/actor req))
      (catch clojure.lang.ExceptionInfo e
        (failure op (dto/path req :id) e)))))

;;; Operations

(defn- decoded
  [m]
  (let [vs (vars/decode (:variables m))]
    (cond-> {} (seq vs) (assoc :variables vs))))

(defn- user-operation
  [svc op type]
  (fn [req]
    (operate! svc req op {:type type :user-id (:userId (dto/body req))})
    dto/no-content))

(defn- complete
  [svc]
  (fn [req]
    (let [body (dto/body req)
          r (operate! svc req :complete (assoc (decoded body) :type :task/complete))]
      (if (vars/flag (:withVariablesInReturn body))
        (dto/ok (vars/encode (update-vals (get (:vs r) (:run-id r) {}) :value)))
        dto/no-content))))

(defn- resolve-task
  [svc]
  (fn [req]
    (operate! svc req :resolve (assoc (decoded (dto/body req)) :type :task/resolve))
    dto/no-content))

(defn- required
  [body k]
  (let [v (get body k)]
    (when (str/blank? (some-> v str))
      (dto/fail 400 "RestException" (str (name k) (if (nil? v) " is null" " is empty")) 0))
    (str v)))

(defn- bpmn-error
  [svc]
  (fn [req]
    (let [{:keys [errorMessage] :as body} (dto/body req)
          code (required body :errorCode)]
      (operate! svc req :bpmn-error (assoc (decoded body) :type :task/bpmn-error :error-code code
                                           :error-message errorMessage))
      dto/no-content)))

(defn- escalation
  [svc]
  (fn [req]
    (let [body (dto/body req)
          code (required body :escalationCode)]
      (operate! svc req :escalate (assoc (decoded body) :type :task/escalate :escalation-code code))
      dto/no-content)))

(defn- date
  [body k]
  (when-let [v (get body k)]
    (or (coerce/->instant v)
        (dto/bad-request (str "Cannot read date value of '" (name k) "': " v)))))

(defn- fields
  "The mutable fields of a TaskDto."
  [{:keys [name description assignee owner delegationState priority tenantId parentTaskId] :as body}]
  (when (some? tenantId) (dto/refuse-tenant nil))
  (when-not (or (nil? priority) (int? priority))
    (dto/bad-request (str "Cannot read integer value of 'priority': " priority)))
  (let [delegation (when delegationState
                     (or ({"PENDING" "pending" "RESOLVED" "resolved"} (str/upper-case (str delegationState)))
                         (dto/bad-request (str "Valid values for property 'delegationState' are 'PENDING' "
                                               "or 'RESOLVED', but was '" delegationState "'"))))]
    {:name (some-> name str) :description (some-> description str)
     :assignee (some-> assignee str) :owner (some-> owner str) :delegation delegation
     :priority (long (or priority 0))
     :due (date body :due) :follow-up (date body :followUp)
     :parent-id (some-> parentTaskId str)}))

(defn- changes
  "A TaskDto replaces every mutable field; a missing one is cleared."
  [task body]
  (let [{:keys [parent-id] :as f} (fields body)]
    (when (and parent-id (:run-id task))
      (dto/bad-request "A process task cannot become a subtask: parentTaskId"))
    (cond-> (assoc (dissoc f :parent-id) :type :task/update)
      (not (:run-id task)) (assoc :parent-id (some-> parent-id id/text->uuid)))))

(defn- update-task
  [svc]
  (fn [req]
    (let [t (or (task/lookup svc (dto/path-uuid req :id)) (no-match req))]
      (operate! svc req :update (changes t (dto/body req)))
      dto/no-content)))

(defn- guarded
  "Runs f, answering the failures of creating and deleting."
  [f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (case (:type (ex-data e))
        :task/persistence (dto/fail 500 "ProcessEnginePersistenceException" (ex-message e)
                                    (:code (ex-data e) 0))
        :task/no-parent (dto/fail 400 "InvalidRequestException" (ex-message e) 0)
        :task/in-process (dto/fail 500 "ProcessEngineException" (ex-message e) 0)
        (throw e)))))

(defn- create-task
  [svc]
  (fn [req]
    (let [body (dto/body req)
          f (assoc (fields body) :id (some-> (:id body) str))]
      (guarded #(task/create! svc f (dto/actor req)))
      dto/no-content)))

(defn- delete-task
  [svc]
  (fn [req]
    (guarded #(task/delete! svc (dto/path-uuid req :id) (dto/actor req)))
    dto/no-content))

;;; Identity links

(defn- link-list
  [svc]
  (fn [req]
    (let [t (or (task/lookup svc (dto/path-uuid req :id))
                (dto/fail 500 "NullValueException" (ex-message (task/not-found (dto/path req :id))) 0))
          wanted (dto/query req "type")]
      (dto/ok (vec (for [{:keys [user-id group-id role]} (task/identity-links svc t)
                         :when (or (nil? wanted) (= wanted role))]
                     {:userId user-id :groupId group-id :type role}))))))

(defn- identity-link
  [svc op]
  (fn [req]
    (let [{:keys [userId groupId type]} (dto/body req)
          user (not-empty (some-> userId str))
          group (not-empty (some-> groupId str))
          add? (= :add op)
          role (not-empty (some-> type str))
          task-id (dto/path-uuid req :id)]
      (when-not (task/lookup svc task-id)
        (let [msg (ex-message (task/not-found (dto/path req :id)))]
          (if add?
            (dto/fail 400 "NotFoundException" msg 0)
            (dto/fail 500 "NullValueException" msg 0))))
      (when (and user group)
        (dto/fail 400 "InvalidRequestException" "Identity Link requires userId or groupId, but not both."))
      (when-not (or user group)
        (dto/fail 400 "InvalidRequestException" "Identity Link requires userId or groupId."))
      (when (and (not add?) (nil? role))
        (dto/fail 500 "NullValueException"
                  "type is required when adding a new task identity link: type is null" 0))
      (when (and group (#{"assignee" "owner"} role) (not (and add? (= "owner" role))))
        (dto/fail (if add? 400 500) (if add? "BadUserRequestException" "ProcessEngineException")
                  (str "Incompatible usage: cannot use "
                       (if add? "ASSIGNEE" (str "type '" role "'"))
                       " together with a groupId")
                  0))
      ;; Camunda accepts a group as owner; there is no field for it
      (when-not (and group (= "owner" role))
        (operate! svc req :link (cond-> {:type :task/link :op op :role (or role "candidate")}
                                  user (assoc :user-id user)
                                  group (assoc :group-id group))))
      dto/no-content)))

(defn- query-spec
  [req]
  (authz/scoped (assoc (taskquery/spec req) :entity :task)))

(defn task-list
  "Task DTOs for the list request `req`, or for `spec` (parts of a task query) when given."
  ([svc req] (task-list svc (query-spec req) req))
  ([svc spec req]
   (let [rows (dto/page-rows svc spec req)
         opt (fn [k] (or (dto/flag req k) (vars/flag (get (dto/body req) (keyword k)))))
         all-vars? (opt "withTaskVariablesInReturn")
         local-vars? (opt "withTaskLocalVariablesInReturn")
         notes? (opt "withCommentAttachmentInfo")]
     (mapv (fn [r dto]
             (let [u (or (parse-uuid (:id r)) (id/text->uuid (:id r)))
                   vs (when (or all-vars? local-vars?)
                        (not-empty (variables/task-variables svc u (not all-vars?))))]
               (cond-> dto
                 vs (assoc :variables vs)
                 notes? (assoc :attachment (boolean (seq (note/task-notes svc "attachment" u)))
                               :comment (boolean (seq (note/task-notes svc "comment" u)))))))
           rows (dtos svc rows)))))

(defn- get-task
  [svc]
  (fn [req]
    (if-let [r (row svc req)]
      (cond-> (first (dtos svc [r]))
        (dto/flag req "withCommentAttachmentInfo")
        (assoc :attachment (boolean (seq (note/task-notes svc "attachment" (dto/path-uuid req :id))))
               :comment (boolean (seq (note/task-notes svc "comment" (dto/path-uuid req :id)))))
        true dto/ok)
      (no-match req))))

(defn- candidate-group-count
  [{:keys [instances] :as svc}]
  (fn [_]
    (let [ids (map :id (dto/fetch svc (authz/scoped {:entity :task :filter {"unassigned" true}})))]
      (dto/ok (mapv (fn [{:keys [group-name task-count]}] {:groupName group-name :taskCount task-count})
                    (instance/candidate-group-counts instances (keep id/text->uuid ids)))))))

(defn routes
  "Route data for /task; `variables` are the subroutes below /{id}."
  [svc variables]
  (let [list-handler (fn [req] (dto/ok (task-list svc req)))
        count-handler (fn [req] (dto/ok (dto/count-spec svc (query-spec req))))
        post (fn [h] {:post {:handler h}})]
    ["/task"
     ["" {:get {:handler list-handler} :post {:handler list-handler}}]
     ["/report/candidate-group-count" {:get {:handler (candidate-group-count svc)}}]
     ["/count" {:get {:handler count-handler} :post {:handler count-handler}}]
     ["/create" {:post {:handler (create-task svc)}}]
     (into ["/{id}"
            ["" {:get {:handler (get-task svc)}
                 :put {:handler (update-task svc)}
                 :delete {:handler (delete-task svc)}}]
            ["/identity-links" {:get {:handler (link-list svc)} :post {:handler (identity-link svc :add)}}]
            ["/identity-links/delete" (post (identity-link svc :remove))]
            ["/claim" (post (user-operation svc :claim :task/claim))]
            ["/unclaim" (post (fn [req]
                                (operate! svc req :unclaim {:type :task/claim :user-id nil})
                                dto/no-content))]
            ["/assignee" (post (user-operation svc :assignee :task/assign))]
            ["/delegate" (post (user-operation svc :delegate :task/delegate))]
            ["/resolve" (post (resolve-task svc))]
            ["/complete" (post (complete svc))]
            ["/bpmnError" (post (bpmn-error svc))]
            ["/bpmnEscalation" (post (escalation svc))]]
           variables)]))
