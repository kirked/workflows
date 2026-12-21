;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.external
  "/external-task (Camunda 7.24) over wf.service.external. Mounted under an engine prefix with
   `routes`. retries-async is in wf.http.batch. Not provided: historicProcessInstanceQuery, tenants."
  (:require [clojure.string :as str]
            [ring.middleware.params :as params]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.http.errors :as errors]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.coerce :as coerce]
            [wf.service.external :as external]
            [wf.service.instance :as instance]))

(def ^:private sorts
  #{"id" "lockExpirationTime" "processInstanceId" "processDefinitionId" "processDefinitionKey"
    "taskPriority" "createTime" "tenantId"})

(defn- wrap-refusals
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (let [{:keys [type status error code]} (ex-data e)]
          (if (= :external/refused type)
            (errors/error-response status error (ex-message e) code)
            (throw e)))))))

(defn- opts
  [req]
  {:actor (dto/actor req)})

(defn- task-id
  [req]
  (dto/path-uuid req :id))

(defn- missing
  "Camunda's answer for an id that cannot be read."
  [req]
  (dto/fail 404 "RestException" (str "External task with id " (dto/path req :id) " does not exist")))

;;; DTOs

(defn- date
  [x]
  (some-> x coerce/format-date))

(defn- dto
  "From the ids as UUIDs and the rest as they appear in the response."
  [{:keys [id run step activity definition definition-key definition-version] :as t}]
  (merge {:activityId activity
          :activityInstanceId (some->> step (id/activity-text activity))
          :executionId (some-> step id/uuid->text)
          :id (id/uuid->text id)
          :processDefinitionId (id/definition-text definition-key definition-version definition)
          :processDefinitionKey definition-key
          :processInstanceId (id/uuid->text run)
          :tenantId nil}
         (select-keys t [:errorMessage :lockExpirationTime :createTime :processDefinitionVersionTag
                         :retries :suspended :workerId :topicName :priority :businessKey])))

(defn- row->dto
  [r]
  (dto (assoc r
              :id (id/text->uuid (:id r))
              :run (id/text->uuid (:processInstanceId r))
              :step (some-> (:executionId r) id/text->uuid)
              :activity (:activityId r)
              :definition (id/text->uuid (:processDefinitionId r))
              :definition-key (:processDefinitionKey r)
              :definition-version (:definitionVersion r))))

(defn- locked->dto
  [t]
  (assoc (dto {:id (:job-id t) :run (:run-id t) :step (:step-id t) :activity (:process-step t)
               :definition (:definition-id t) :definition-key (:definition-key t)
               :definition-version (:definition-version t)
               :processDefinitionVersionTag (:version-tag t)
               :errorMessage (:error-message t) :lockExpirationTime (date (:lock-until t))
               :createTime (date (:created-at t)) :retries (:retries t) :suspended false
               :workerId (:worker-id t) :topicName (:topic t) :priority (:priority t)
               :businessKey (:business-key t)})
         :errorDetails (:error-details t)
         :variables (vars/encode (:variables t))
         :extensionProperties (:extension-properties t)))

;;; Lists

(defn- definition-uuid
  [x]
  (some-> x id/parse-definition :id))

(defn- prepared
  "The request with a definition id in API form turned into the stored one."
  [req]
  (cond-> req
    (get-in req [:query-params "processDefinitionId"])
    (update-in [:query-params "processDefinitionId"] definition-uuid)
    (:processDefinitionId (:body-params req))
    (update-in [:body-params :processDefinitionId] definition-uuid)))

(defn- list-handler
  [svc]
  (fn [req] (dto/ok (mapv row->dto (dto/list-rows svc :external-task sorts (prepared req))))))

(defn- count-handler
  [svc]
  (fn [req] (dto/ok (dto/count-rows svc :external-task sorts (prepared req)))))

(defn- rows
  "Readable tasks matching the filters."
  [{:keys [ds engine]} filters]
  (:items (q/fetch! ds engine (authz/scoped {:entity :external-task :filter filters
                                             :style :compat}))))

(defn- get-handler
  [svc]
  (fn [req]
    (dto/ok (row->dto (or (first (rows svc {"externalTaskId" (task-id req)})) (missing req))))))

(defn- topic-names
  [svc]
  (fn [req]
    (let [filters (into {}
                        (for [[param filter-name] [["withLockedTasks" "locked"]
                                                   ["withUnlockedTasks" "notLocked"]
                                                   ["withRetriesLeft" "withRetriesLeft"]]
                              :when (dto/flag req param)]
                          [filter-name true]))]
      (dto/ok (vec (sort (distinct (keep :topicName (rows svc filters)))))))))

;;; Fetch and lock

(defn- order
  "Whether newest comes first."
  [sorting]
  (doseq [{:keys [sortBy sortOrder]} sorting]
    (when-not (= "createTime" sortBy)
      (dto/bad-request (str "Cannot set query sortBy parameter to value " sortBy)))
    (case sortOrder
      ("asc" "desc") nil
      nil (dto/fail 400 "NotValidException"
                    "Invalid query: call asc() or desc() after using orderByXX(): direction is null" 0)
      (dto/bad-request (str "Cannot set query sortOrder parameter to value " sortOrder))))
  (= "desc" (:sortOrder (first sorting))))

(defn- topic
  [t]
  {:topic (:topicName t)
   :lock-ms (:lockDuration t)
   :variable-names (:variables t)
   :local? (vars/flag (:localVariables t))
   :extension-properties? (vars/flag (:includeExtensionProperties t))
   :business-key (:businessKey t)
   :definition-id (some-> (:processDefinitionId t) definition-uuid str)
   :definition-ids (some->> (:processDefinitionIdIn t) (map (comp str definition-uuid)))
   :definition-key (:processDefinitionKey t)
   :definition-keys (:processDefinitionKeyIn t)
   :version-tag (:processDefinitionVersionTag t)
   :tenant-ids (:tenantIdIn t)
   :process-variables (update-keys (:processVariables t) name)})

(defn- fetch-handler
  [{:keys [external]}]
  (fn [req]
    (let [b (dto/body req)
          request {:worker-id (:workerId b)
                   :max-tasks (:maxTasks b)
                   :use-priority? (vars/flag (:usePriority b))
                   :newest? (order (:sorting b))
                   :wait-ms (:asyncResponseTimeout b)
                   :topics (mapv topic (:topics b))}]
      (dto/ok (mapv locked->dto
                    (external/fetch-and-lock external request
                                             {:client-gone? (:wf.http/client-gone? req)}))))))

;;; Operations on one task

(defn- operation
  "A handler answering 204; (f service id body opts)."
  [{:keys [external]} f]
  (fn [req]
    (f external (task-id req) (dto/body req) (opts req))
    dto/no-content))

(defn- complete
  [svc id b o]
  (external/complete! svc id {:worker-id (:workerId b)
                              :variables (vars/decode (:variables b))
                              :local-variables (vars/decode (:localVariables b))}
                      o))

(defn- failure
  [svc id b o]
  (external/fail! svc id {:worker-id (:workerId b)
                          :error-message (:errorMessage b)
                          :error-details (:errorDetails b)
                          :retries (:retries b)
                          :retry-timeout-ms (:retryTimeout b)
                          :variables (vars/decode (:variables b))
                          :local-variables (vars/decode (:localVariables b))}
                  o))

(defn- bpmn-error
  [svc id b o]
  (external/bpmn-error! svc id {:worker-id (:workerId b)
                                :error-code (:errorCode b)
                                :error-message (:errorMessage b)
                                :variables (vars/decode (:variables b))}
                        o))

(defn- error-details
  [{:keys [external]}]
  (fn [req]
    ;; the message names the id as given
    (if-let [details (external/error-details external (or (task-id req) (dto/path req :id)))]
      {:status 200 :headers {"Content-Type" "text/plain;charset=utf-8"} :body details}
      dto/no-content)))

;;; Retries

(defn- query-request
  [query]
  {:request-method :post :body-params query :query-params {}})

(defn- ids-of
  [svc filters]
  (mapv (comp id/text->uuid :id) (rows svc filters)))

(defn- selected
  "Task ids named by a SetRetriesForExternalTasksDto."
  [svc {:keys [externalTaskIds processInstanceIds externalTaskQuery processInstanceQuery
               historicProcessInstanceQuery]}]
  (when historicProcessInstanceQuery
    (dto/bad-request "historicProcessInstanceQuery is not supported"))
  (let [instances (concat (map id/text->uuid processInstanceIds)
                          (when processInstanceQuery
                            (map (comp id/text->uuid :id)
                                 (dto/list-rows svc :process-instance
                                                #{"instanceId" "definitionKey" "definitionId"
                                                  "tenantId" "businessKey"}
                                                (query-request processInstanceQuery)))))]
    (vec (distinct
          (concat (map id/text->uuid externalTaskIds)
                  (when (seq instances) (ids-of svc {"processInstanceIdIn" (vec instances)}))
                  (when externalTaskQuery
                    (map (comp id/text->uuid :id)
                         (dto/list-rows svc :external-task sorts
                                        (prepared (query-request externalTaskQuery))))))))))

(defn- set-many-retries
  [{:keys [external] :as svc}]
  (fn [req]
    (let [{:keys [retries] :as b} (dto/body req)
          ids (selected svc b)]
      (when (empty? ids) (dto/bad-request "externalTaskIds is empty"))
      (try
        (external/set-retries! external ids retries (opts req))
        (catch clojure.lang.ExceptionInfo e
          (if (= 404 (:status (ex-data e)))
            (dto/fail 404 "InvalidRequestException"
                      (str "Cannot find external task with id "
                           (str/replace (ex-message e) #"^External task with id | does not exist$" "")
                           ": externalTask is null"))
            (throw e))))
      dto/no-content)))

(defn routes
  "Reitit route data below `prefix`; `svc` needs :ds :kind :command."
  [{:keys [ds kind command]} poller prefix]
  (let [svc {:ds ds
             :engine (q/engine kind)
             :external (external/service command poller)
             :instances (instance/service {:ds ds :kind kind :command command})}]
    [prefix {:middleware [dto/wrap-errors wrap-refusals params/wrap-params]}
     ["/external-task" {:get {:handler (list-handler svc)}
                        :post {:handler (list-handler svc)}}]
     ["/external-task/count" {:get {:handler (count-handler svc)}
                              :post {:handler (count-handler svc)}}]
     ["/external-task/topic-names" {:get {:handler (topic-names svc)}}]
     ["/external-task/fetchAndLock" {:post {:handler (fetch-handler svc)}}]
     ["/external-task/retries" {:put {:handler (set-many-retries svc)}}]
     ["/external-task/{id}" {:get {:handler (get-handler svc)}}]
     ["/external-task/{id}/complete" {:post {:handler (operation svc complete)}}]
     ["/external-task/{id}/failure" {:post {:handler (operation svc failure)}}]
     ["/external-task/{id}/bpmnError" {:post {:handler (operation svc bpmn-error)}}]
     ["/external-task/{id}/lock"
      {:post {:handler (operation svc (fn [s id b _]
                                        (external/lock! s id {:worker-id (:workerId b)
                                                              :lock-ms (:lockDuration b)})))}}]
     ["/external-task/{id}/extendLock"
      {:post {:handler (operation svc (fn [s id b _]
                                        (external/extend-lock! s id {:worker-id (:workerId b)
                                                                     :lock-ms (:newDuration b)})))}}]
     ["/external-task/{id}/unlock"
      {:post {:handler (operation svc (fn [s id _ _] (external/unlock! s id)))}}]
     ["/external-task/{id}/retries"
      {:put {:handler (operation svc (fn [s id b o] (external/set-retries! s [id] (:retries b) o)))}}]
     ["/external-task/{id}/priority"
      {:put {:handler (operation svc (fn [s id b o] (external/set-priority! s id (:priority b) o)))}}]
     ["/external-task/{id}/errorDetails" {:get {:handler (error-details svc)}}]]))
