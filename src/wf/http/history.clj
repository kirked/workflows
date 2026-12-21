;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.history
  "/history of Camunda 7.24 over the runtime tables: process instance, activity instance, task,
   variable instance, incident and decision instance, with counts, sorting, paging and orQueries.
   The logs built from events (wf.http.historylog) and the metrics (wf.http.metrics) are separate.
   Differences from Camunda: cases and tenants are not supported (their filters match nothing or
   are refused); execution ids are those of our steps. Only the deletions Camunda has routes for exist here."
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.variables :as variables]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.coerce :as coerce]
            [wf.query.registry :as reg]
            [wf.service.history :as hist]
            [wf.service.instance :as instance]
            [wf.store.events :as events]))

;;; Request to spec

(defn- sorts-of
  [{:keys [engine]} entity]
  (let [e (reg/entity (:registry engine) entity)]
    (set (concat (keys (:sorts e)) (:ignored-sorts e)))))

(defn- listed
  [v]
  (cond (string? v) (into [] (comp (map str/trim) (remove str/blank?)) (str/split v #","))
        (sequential? v) (vec v)
        :else [v]))

(def ^:private definition-filters
  #{"processDefinitionId" "decisionDefinitionId" "decisionRequirementsDefinitionId"})

(def ^:private definition-list-filters #{"decisionDefinitionIdIn"})

(def ^:private activity-filters #{"activityInstanceIdIn"})

(defn- convert
  "Id texts with a key, version or activity prefix reduced to the id they hold."
  [params]
  (reduce-kv (fn [m k v]
               (assoc m k (cond
                            (nil? v) v
                            (definition-filters k) (:id (id/parse-definition v))
                            (definition-list-filters k) (mapv (comp :id id/parse-definition) (listed v))
                            (activity-filters k) (mapv (comp :id id/parse-activity) (listed v))
                            (= "activityInstanceId" k) (:id (id/parse-activity v))
                            (= "variableTypeIn" k) (mapv str/lower-case (listed v))
                            :else v)))
             {} params))

(defn- known
  [names params]
  (into {} (filter (fn [[k v]] (and (names k) (some? v)))) params))

(defn- unknown-flag?
  [v]
  (or (false? v) (= "false" v)))

(defn- group
  [names params]
  {:filter (convert (known names (into {} (remove (comp unknown-flag? val)) (dissoc params "orQueries"))))
   :names-ignore-case (true? (get params "variableNamesIgnoreCase"))
   :values-ignore-case (true? (get params "variableValuesIgnoreCase"))})

(defn- spec
  "The wf.query spec of a list or count request; `or?` allows orQueries."
  [{:keys [engine] :as svc} entity or? req]
  (let [post? (= :post (:request-method req))
        params (if post?
                 (update-keys (dto/body req) name)
                 (:query-params req))
        names (set (q/filter-names engine entity :compat))
        sort-items (if post?
                     (:sorting (dto/body req))
                     (when (or (get params "sortBy") (get params "sortOrder"))
                       [{:sortBy (get params "sortBy") :sortOrder (get params "sortOrder")}]))
        allowed (sorts-of svc entity)
        ors (when (and or? post?) (get params "orQueries"))]
    (when (and ors (not (sequential? ors)))
      (dto/bad-request "orQueries must be a list"))
    (authz/scoped
     (cond-> (-> (group names params)
                 (assoc :entity entity :open :any))
       (seq ors) (assoc :or (mapv #(group names (update-keys % name)) ors))
       (seq sort-items)
       (assoc :sort (mapv (fn [{:keys [sortBy sortOrder]}]
                            (doseq [[k v ok] [["sortBy" sortBy allowed] ["sortOrder" sortOrder #{"asc" "desc"}]]]
                              (when (and v (not (ok v)))
                                (dto/bad-request (str "Cannot set query parameter '" k "' to value '" v "'"))))
                            (when-not (and sortBy sortOrder)
                              (dto/bad-request "Only a single sorting parameter specified. sortBy and sortOrder required"))
                            {:by sortBy :order sortOrder})
                          sort-items))))))

(defn- paged
  [svc sp req]
  (let [n (fn [k]
            (when-let [v (dto/query req k)]
              (or (when (re-matches #"-?\d{1,9}" v) (parse-long v))
                  (dto/fail 404 "QueryParamException" "HTTP 404 Not Found"))))
        first-result (n "firstResult")
        max-results (n "maxResults")]
    (if (and max-results (neg? max-results))
      []
      (dto/fetch svc (assoc sp :first-result (some-> first-result (max 0)) :max-results max-results)))))

(defn process-instance-ids
  "Run ids (UUIDs) of a HistoricProcessInstanceQueryDto map, finished or not, as the caller may read them."
  [{:keys [engine] :as svc} query]
  (let [names (set (q/filter-names engine :history-process-instance :compat))
        params (update-keys query name)]
    (->> (dto/fetch svc (authz/scoped (-> (group names params)
                                          (assoc :entity :history-process-instance :open :any))))
         (map (comp id/text->uuid :id)))))

;;; Rows to DTOs

(defn- definition-infos
  [{:keys [instances]} rows k]
  (instance/definition-info instances (map #(some-> (get % k) id/text->uuid) rows)))

(defn- def-text
  [infos id-text]
  (:text (get infos (some-> id-text id/text->uuid))))

(defn- millis
  [start end]
  (when (and start end)
    (- (.toEpochMilli ^java.time.Instant (coerce/->instant end))
       (.toEpochMilli ^java.time.Instant (coerce/->instant start)))))

(def ^:private states
  {"active" "ACTIVE" "suspended" "SUSPENDED" "completed" "COMPLETED"
   "terminated-externally" "EXTERNALLY_TERMINATED" "terminated-internally" "INTERNALLY_TERMINATED"})

(defn process-instances
  [svc rows]
  (let [infos (definition-infos svc rows :processDefinitionId)]
    (mapv (fn [r]
            {:id (:id r)
             :rootProcessInstanceId (:rootProcessInstanceId r)
             :superProcessInstanceId (:superProcessInstanceId r)
             :superCaseInstanceId nil :caseInstanceId nil
             :processDefinitionName (:processDefinitionName r)
             :processDefinitionKey (:processDefinitionKey r)
             :processDefinitionVersion (:processDefinitionVersion r)
             :processDefinitionId (def-text infos (:processDefinitionId r))
             :businessKey (:businessKey r)
             :startTime (:startTime r) :endTime (:endTime r)
             :removalTime (:removalTime r)
             :durationInMillis (millis (:startTime r) (:endTime r))
             :startUserId (:startUserId r) :startActivityId (:startActivityId r)
             :deleteReason (:deleteReason r)
             :tenantId nil
             :restartedProcessInstanceId (:restartedProcessInstanceId r)
             :state (states (:status r))})
          rows)))

(defn- elements
  "Fn from a definition id text and an activity id to the model element, cached per call."
  [{:keys [instances]}]
  (let [cache (atom {})]
    (fn [definition-id activity]
      (let [u (id/text->uuid definition-id)
            els (or (get @cache u)
                    (get (swap! cache assoc u (instance/model-elements instances u)) u))]
        (get els activity)))))

(defn activity-instances
  [svc rows]
  (let [infos (definition-infos svc rows :processDefinitionId)
        element (elements svc)]
    (mapv (fn [r]
            (let [el (element (:processDefinitionId r) (:activityId r))
                  step (id/text->uuid (:id r))]
              {:id (id/activity-text (:activityId r) step)
               :parentActivityInstanceId (if (:parentId r)
                                           (id/activity-text (:parentProcessStepId r)
                                                             (id/text->uuid (:parentId r)))
                                           (:processInstanceId r))
               :activityId (:activityId r)
               :activityName (:name el)
               :activityType (if (:calledProcessInstanceId r)
                               "callActivity"
                               (instance/activity-type el))
               :processDefinitionKey (:processDefinitionKey r)
               :processDefinitionId (def-text infos (:processDefinitionId r))
               :processInstanceId (:processInstanceId r)
               :executionId (:id r)
               :taskId (:taskId r)
               :calledProcessInstanceId (:calledProcessInstanceId r)
               :calledCaseInstanceId nil
               :assignee (:assignee r)
               :startTime (:startTime r) :endTime (:endTime r)
               :durationInMillis (millis (:startTime r) (:endTime r))
               :canceled (= "cancelled" (:status r))
               :completeScope (boolean (:completeScope r))
               :tenantId nil
               :removalTime (:removalTime r)
               :rootProcessInstanceId (:rootProcessInstanceId r)}))
          rows)))

(defn tasks
  [svc rows]
  (let [infos (definition-infos svc rows :processDefinitionId)]
    (mapv (fn [r]
            (let [status (:status r)]
              {:id (or (:clientId r) (:id r))
               :processDefinitionKey (:processDefinitionKey r)
               :processDefinitionId (def-text infos (:processDefinitionId r))
               :processInstanceId (:processInstanceId r)
               :executionId (:executionId r)
               :caseDefinitionKey nil :caseDefinitionId nil :caseInstanceId nil :caseExecutionId nil
               :activityInstanceId (when (:executionId r)
                                     (id/activity-text (:stepProcessStepId r)
                                                       (id/text->uuid (:executionId r))))
               :name (:name r) :description (:description r)
               :deleteReason (when (:endTime r)
                               (or (:endReason r) (if (= "completed" status) "completed" "deleted")))
               :owner (:owner r) :assignee (:assignee r)
               :startTime (:startTime r) :endTime (:endTime r)
               :duration (millis (:startTime r) (:endTime r))
               :taskDefinitionKey (:taskDefinitionKey r)
               :priority (:priority r)
               :due (:due r) :followUp (:followUp r)
               :parentTaskId (or (:parentClientId r) (:parentTaskId r))
               :tenantId nil
               :removalTime (:removalTime r)
               :rootProcessInstanceId (:rootProcessInstanceId r)
               :taskState (case status "completed" "Completed" "deleted" "Deleted" "Created")}))
          rows)))

(defn variable-instances
  [{:keys [instances] :as svc} rows]
  (let [info (instance/definition-info
              instances (map #(some-> (:definitionId %) id/text->uuid) rows))]
    (mapv (fn [v r]
            (-> v
                (dissoc :batchId)
                (assoc :state "CREATED" :createTime (:createTime r) :removalTime (:removalTime r)
                       :rootProcessInstanceId (:rootProcessInstanceId r)
                       :processDefinitionKey (:key (get info (some-> (:definitionId r) id/text->uuid)))
                       :caseDefinitionKey nil :caseDefinitionId nil)))
          (dto/variable-instances svc rows)
          rows)))

(defn incidents
  [svc rows]
  (let [infos (definition-infos svc rows :processDefinitionId)]
    (mapv (fn [r]
            (let [status (:status r)]
              {:id (:id r)
               :processDefinitionKey (:processDefinitionKey r)
               :processDefinitionId (def-text infos (:processDefinitionId r))
               :processInstanceId (:processInstanceId r)
               :executionId (:executionId r)
               :createTime (:createTime r) :endTime (:endTime r)
               :incidentType (:incidentType r)
               :activityId (:activityId r)
               :failedActivityId (when-not (or (not (dto/engine-incident-types (:incidentType r)))
                                               (and (= "failedExternalTask" (:incidentType r))
                                                    (= (:id r) (:causeIncidentId r))))
                                   (:activityId r))
               :causeIncidentId (:causeIncidentId r)
               :rootCauseIncidentId (:rootCauseIncidentId r)
               :configuration (:configuration r)
               :historyConfiguration (:configuration r)
               :incidentMessage (:incidentMessage r)
               :tenantId nil
               :jobDefinitionId (:jobDefinitionId r)
               :open (= "open" status) :deleted (= "deleted" status) :resolved (= "resolved" status)
               :annotation (:annotation r)
               :removalTime (:removalTime r)
               :rootProcessInstanceId (:rootProcessInstanceId r)}))
          rows)))

;;; Decision instances

(defn- local-date
  [s]
  (java.time.LocalDate/parse (str s)))

(defn- evaluations
  "{[stream seq] event} of the :decision/evaluated events the rows point to."
  [{:keys [command ds]} rows]
  (let [store (:store command)
        by-stream (group-by (juxt :streamId :period) rows)]
    (into {}
          (mapcat (fn [[[stream period] rs]]
                    (let [wanted (set (map :seq rs))]
                      (for [e (events/stream-events store ds (local-date period) (id/text->uuid stream))
                            :when (wanted (:seq e))]
                        [[stream (:seq e)] e]))))
          by-stream)))

(defn- typed
  [v]
  (some-> v vars/encode-value))

(defn- decision-inputs
  [id at root e]
  (mapv (fn [i]
          (merge {:id (str id ":" (:id i)) :decisionInstanceId id :clauseId (:id i)
                  :clauseName (:label i) :createTime at :removalTime nil
                  :rootProcessInstanceId root :errorMessage nil}
                 (typed (:value i))))
        (:inputs (:data e))))

(defn- decision-outputs
  [id at root e]
  (mapv (fn [o]
          (merge {:id (str id ":" (:id o)) :decisionInstanceId id :clauseId (:id o)
                  :clauseName (:label o) :ruleId (:rule-id o) :ruleOrder (:rule-order o)
                  :variableName (:name o) :createTime at :removalTime nil
                  :rootProcessInstanceId root :errorMessage nil}
                 (typed (:value o))))
        (:outputs (:data e))))

(defn decision-instances
  [{:keys [instances] :as svc} rows include-inputs include-outputs]
  (let [evs (when (or include-inputs include-outputs) (evaluations svc rows))
        infos (definition-infos svc rows :processDefinitionId)
        decisions (instance/definition-info instances (map #(some-> (:decisionDefinitionId %) id/text->uuid) rows))
        requirements (instance/definition-info instances (map #(some-> (:requirementsId %) id/text->uuid) rows))]
    (mapv (fn [r]
            (let [e (get evs [(:streamId r) (:seq r)])
                  step (some-> (:activityInstanceId r) id/text->uuid)]
              (cond-> {:id (:id r)
                       :decisionDefinitionId (def-text decisions (:decisionDefinitionId r))
                       :decisionDefinitionKey (:decisionDefinitionKey r)
                       :decisionDefinitionName (:decisionDefinitionName r)
                       :evaluationTime (:evaluationTime r)
                       :removalTime (:removalTime r)
                       :processDefinitionId (def-text infos (:processDefinitionId r))
                       :processDefinitionKey (:processDefinitionKey r)
                       :processInstanceId (:processInstanceId r)
                       :caseDefinitionId nil :caseDefinitionKey nil :caseInstanceId nil
                       :activityId (:activityId r)
                       :activityInstanceId (when step (id/activity-text (:activityId r) step))
                       :userId (:userId r)
                       :collectResultValue (:collect-result (:data e))
                       :rootDecisionInstanceId (:rootDecisionInstanceId r)
                       :decisionRequirementsDefinitionId (def-text requirements (:requirementsId r))
                       :decisionRequirementsDefinitionKey (:requirementsKey r)
                       :rootProcessInstanceId (:rootProcessInstanceId r)
                       :tenantId nil}
                include-inputs (assoc :inputs (decision-inputs (:id r) (:evaluationTime r)
                                                               (:rootProcessInstanceId r) e))
                include-outputs (assoc :outputs (decision-outputs (:id r) (:evaluationTime r)
                                                                  (:rootProcessInstanceId r) e)))))
          rows)))

;;; Routes

(defn- missing
  [what req]
  (dto/fail 404 "InvalidRequestException"
            (if (= what "variable instance")
              (str "Historic variable instance with Id '" (dto/path req :id) "' does not exist.")
              (str "Historic " what " with id " (dto/path req :id) " does not exist"))
            nil))

(defn- one
  [svc entity filter-name req]
  (first (dto/fetch svc (authz/scoped {:entity entity :open :any
                                       :filter (convert {filter-name (dto/path req :id)})}))))

;;; Deletion

(defn- deleting
  "Runs (f); a deletion that finds nothing is Camunda's 404 with `message` and `code`."
  [message code f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (if (= :history/not-found (:type (ex-data e)))
           (dto/fail 404 "InvalidRequestException" message code)
           (throw e)))))

(defn- delete-run
  [{:keys [history]} req]
  (let [text (dto/path req :id)]
    (deleting (str "Historic process instance with id " text " does not exist") 0
              #(hist/delete-run! history (id/text->uuid text) {:actor (dto/actor req)}))))

(defn- delete-run-variables
  [{:keys [history]} req]
  (let [text (dto/path req :id)]
    (deleting (str "No historic process instance found with id: " text ": instance is null") nil
              #(hist/delete-run-variables! history (id/text->uuid text) {:actor (dto/actor req)}))))

(defn- delete-variable
  [{:keys [history]} req]
  (let [text (dto/path req :id)]
    (deleting (str "No historic variable instance found with id: " text ": variable is null") 0
              #(hist/delete-variable! history (id/text->uuid text) {:actor (dto/actor req)}))))

(defn- resource
  "Routes of one history resource: list, count and by id; `delete` is (fn [svc req]) for DELETE by id."
  [svc path {:keys [entity dto-fn or? id-filter what by-id delete]}]
  (let [list-handler (fn [req]
                       (dto/ok (dto-fn svc (paged svc (spec svc entity or? req) req) req)))
        count-handler (fn [req] (dto/ok (dto/count-spec svc (spec svc entity or? req))))
        get-handler (fn [req]
                      (if-let [r (one svc entity id-filter req)]
                        (dto/ok (first (dto-fn svc [r] req)))
                        (missing what req)))
        delete-handler (when delete (fn [req] (delete svc req) dto/no-content))]
    [path
     ["" {:get {:handler list-handler} :post {:handler list-handler}}]
     ["/count" {:get {:handler count-handler} :post {:handler count-handler}}]
     (when id-filter
       (into ["/{id}" ["" (cond-> {:get {:handler get-handler}}
                           delete-handler (assoc :delete {:handler delete-handler}))]]
            by-id))]))

(defn- flag
  [req k]
  (dto/flag req k))

(defn routes
  "Route data for the table-backed /history resources."
  [svc]
  [(resource svc "/process-instance"
             {:entity :history-process-instance :or? true :id-filter "processInstanceId"
              :what "process instance" :delete delete-run
              :by-id [["/variable-instances" {:delete {:handler (fn [req]
                                                                    (delete-run-variables svc req)
                                                                    dto/no-content)}}]]
              :dto-fn (fn [svc rows _] (process-instances svc rows))})
   (resource svc "/activity-instance"
             {:entity :history-activity-instance :id-filter "activityInstanceId"
              :what "activity instance"
              :dto-fn (fn [svc rows _] (activity-instances svc rows))})
   (resource svc "/task"
             {:entity :history-task :or? true :what "task"
              :dto-fn (fn [svc rows _] (tasks svc rows))})
   (resource svc "/variable-instance"
             {:entity :history-variable-instance :id-filter "variableId" :what "variable instance"
              :delete delete-variable
              :by-id [["/data" {:get {:handler
                                      (fn [req]
                                        (if-let [r (one svc :history-variable-instance "variableId" req)]
                                          (variables/binary svc r (dto/path req :id))
                                          (missing "variable instance" req)))}}]]
              :dto-fn (fn [svc rows _] (variable-instances svc rows))})
   (resource svc "/incident"
             {:entity :history-incident :what "incident"
              :dto-fn (fn [svc rows _] (incidents svc rows))})
   (resource svc "/decision-instance"
             {:entity :history-decision-instance :id-filter "decisionInstanceId"
              :what "decision instance"
              :dto-fn (fn [svc rows req]
                        (decision-instances svc rows (flag req "includeInputs") (flag req "includeOutputs")))})])
