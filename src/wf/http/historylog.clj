;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.historylog
  "/history/detail, job-log, external-task-log, identity-link-log and user-operation of Camunda
   7.24. They are queries on events (wf.history.log): the visible runs come from the history
   process instance entity, so authorization is the same; their events are read and turned into
   entries, then filtered, sorted and paged in memory (DESIGN D6: no query looks inside JSON).
   Runs are the unit of reading, so a query without a process instance or definition filter reads
   every visible run (at most `max-runs`).
   Differences from Camunda: no job definition ids, hostnames or removal times; the user operation
   log covers task, identity link, variable, process instance and job operations; standalone tasks
   and form fields are not logged."
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.history.log :as log]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.variables :as variables]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.service.history :as hist]
            [wf.service.instance :as instance]
            [wf.store.events :as events]
            [wf.store.sql :as sql]))

(def ^:private max-runs 5000)

;;; Reading

(defn- listed
  [v]
  (cond (string? v) (into [] (comp (map str/trim) (remove str/blank?)) (str/split v #","))
        (sequential? v) (vec v)
        :else [v]))

(defn- run-filter
  [params]
  (let [one (fn [k] (get params k))]
    (cond-> {}
      (one "processInstanceId") (assoc "processInstanceId" (one "processInstanceId"))
      (one "processInstanceIdIn") (assoc "processInstanceIds" (listed (one "processInstanceIdIn")))
      (one "rootProcessInstanceId") (assoc "rootProcessInstanceId" (one "rootProcessInstanceId"))
      (one "processDefinitionId") (assoc "processDefinitionId" (:id (id/parse-definition (one "processDefinitionId"))))
      (one "processDefinitionKey") (assoc "processDefinitionKey" (one "processDefinitionKey")))))

(defn- visible-runs
  [svc params]
  (dto/fetch svc (authz/scoped {:entity :history-process-instance :open :any
                                :filter (run-filter params)
                                :max-results max-runs})))

(defn- entries-of
  [{:keys [command ds instances]} runs]
  (let [store (:store command)
        infos (instance/definition-info
               instances (map #(some-> (:processDefinitionId %) id/text->uuid) runs))]
    (into []
          (mapcat (fn [r]
                    (let [def-id (id/text->uuid (:processDefinitionId r))
                          info (get infos def-id)
                          run-id (id/text->uuid (:id r))
                          evs (events/stream-events store ds (java.time.LocalDate/parse (str (:period r)))
                                                    run-id)
                          gone (into #{} (comp (filter #(= :history/deleted (:type %)))
                                               (mapcat #(:seqs (:data %))))
                                     evs)
                          evs (remove #(contains? gone (:seq %)) evs)]
                      (map #(cond-> (assoc % :processDefinitionId (:text info)
                                           :processDefinitionKey (:key info))
                              (:value %) (assoc :variableType (:type (vars/encode-value (:value %)))))
                           (log/entries {:run-id run-id :definition-id def-id
                                         :root-id (id/text->uuid (:rootProcessInstanceId r))}
                                        evs)))))
          runs)))

(defn- batch-entries-of
  "User operation entries of every batch stream the caller may read, deleted batches included."
  [{:keys [command ds]}]
  (let [store (:store command)]
    (into []
          (comp (map (fn [r] [(:stream_id r) (java.time.LocalDate/parse (str (:period r)))]))
                (filter (fn [[batch-id _]] (authz/permitted? :batch/read-history {:batch-id (str batch-id)})))
                (mapcat (fn [[batch-id period]]
                          (log/batch-entries batch-id (events/stream-events store ds period batch-id)))))
          (sql/call (:stmts store) :batch-streams ds {}))))

(defn- entries-for
  "Entries of `kind` for `runs`, plus those of batches for the user operation log."
  [svc kind runs]
  (if (= :user-operation kind)
    (concat (entries-of svc runs) (batch-entries-of svc))
    (entries-of svc runs)))

;;; Filters and sorts

(defn- flag?
  [params k]
  (vars/flag (get params k)))

(defn- in?
  [params k f]
  (when-let [v (get params k)] (let [s (set (listed v))] (fn [e] (contains? s (str (f e)))))))

(defn- eq
  [params k f]
  (when-let [v (get params k)] (fn [e] (= (str v) (str (f e))))))

(defn- num-cmp
  [params k f cmp]
  (when-let [v (some-> (get params k) str parse-long)] (fn [e] (some-> (f e) (cmp v)))))

(defn- date-cmp
  [params k f cmp]
  (when-let [v (some-> (get params k) coerce/->instant)]
    (fn [e] (when-let [t (f e)] (cmp (compare t v) 0)))))

(defn- logs
  [params & ks]
  (for [k ks :when (flag? params k)] (fn [e] (get e (keyword k)))))

(defn- tenant
  [params]
  (when (get params "tenantIdIn") (constantly false)))

(defn- predicates
  [filters params]
  (into [] (remove nil?) (concat (filters params) [(tenant params)])))

(defn- job-filters
  [p]
  (concat
   [(eq p "logId" :id) (eq p "jobId" :jobId) (eq p "jobExceptionMessage" :jobExceptionMessage)
    (eq p "jobDefinitionType" :jobDefinitionType)
    (eq p "jobDefinitionConfiguration" :jobDefinitionConfiguration)
    (in? p "activityIdIn" :activityId) (in? p "failedActivityIdIn" :failedActivityId)
    (in? p "executionIdIn" :executionId) (eq p "processInstanceId" :processInstanceId)
    (eq p "processDefinitionId" :processDefinitionId) (eq p "processDefinitionKey" :processDefinitionKey)
    (num-cmp p "jobPriorityLowerThanOrEquals" :jobPriority <=)
    (num-cmp p "jobPriorityHigherThanOrEquals" :jobPriority >=)]
   (logs p "creationLog" "failureLog" "successLog" "deletionLog")))

(defn- external-filters
  [p]
  (concat
   [(eq p "logId" :id) (eq p "externalTaskId" :externalTaskId) (eq p "topicName" :topicName)
    (eq p "workerId" :workerId) (eq p "errorMessage" :errorMessage)
    (in? p "activityIdIn" :activityId) (in? p "activityInstanceIdIn" :activityInstanceId)
    (in? p "executionIdIn" :executionId) (eq p "processInstanceId" :processInstanceId)
    (eq p "processDefinitionId" :processDefinitionId) (eq p "processDefinitionKey" :processDefinitionKey)
    (num-cmp p "priorityLowerThanOrEquals" :priority <=)
    (num-cmp p "priorityHigherThanOrEquals" :priority >=)]
   (logs p "creationLog" "failureLog" "successLog" "deletionLog")))

(defn- identity-filters
  [p]
  [(eq p "type" :type) (eq p "userId" :userId) (eq p "groupId" :groupId) (eq p "taskId" :taskId)
   (eq p "processDefinitionId" :processDefinitionId) (eq p "processDefinitionKey" :processDefinitionKey)
   (eq p "operationType" :operationType) (eq p "assignerId" :assignerId)
   (date-cmp p "dateBefore" :at <=) (date-cmp p "dateAfter" :at >=)])

(defn- operation-filters
  [p]
  [(eq p "processDefinitionId" :processDefinitionId) (eq p "processDefinitionKey" :processDefinitionKey)
   (eq p "processInstanceId" :processInstanceId) (eq p "executionId" :executionId)
   (eq p "taskId" :taskId) (eq p "jobId" :jobId) (eq p "userId" :userId)
   (eq p "operationId" :operationId) (eq p "batchId" :batchId) (eq p "operationType" :operationType)
   (eq p "entityType" :entityType) (in? p "entityTypeIn" :entityType)
   (eq p "category" :category) (in? p "categoryIn" :category) (eq p "property" :property)
   (date-cmp p "afterTimestamp" :at >) (date-cmp p "beforeTimestamp" :at <)
   (when (or (get p "deploymentId") (get p "externalTaskId")
             (get p "jobDefinitionId"))
     (constantly false))])

(defn- detail-filters
  [p]
  [(eq p "processInstanceId" :processInstanceId) (in? p "processInstanceIdIn" :processInstanceId)
   (eq p "executionId" :executionId) (eq p "taskId" :taskId)
   (eq p "activityInstanceId" :activityInstanceId) (eq p "variableInstanceId" :variableInstanceId)
   (in? p "variableTypeIn" :variableType) (eq p "userOperationId" :userOperationId)
   (when-let [v (get p "variableNameLike")]
     (let [re (re-pattern (str "(?i)^" (-> (java.util.regex.Pattern/quote (str v))
                                           (str/replace "%" "\\E.*\\Q")) "$"))]
       (fn [e] (boolean (re-matches re (str (:variableName e)))))))
   (when (flag? p "excludeTaskDetails") (fn [e] (nil? (:taskId e))))
   (when (flag? p "initial") :initial)
   (when (or (flag? p "formFields") (get p "caseInstanceId") (get p "caseExecutionId"))
     (constantly false))
   (date-cmp p "occurredBefore" :at <=) (date-cmp p "occurredAfter" :at >=)])

(defn- sort-key
  [m k]
  (get m k))

;;; Output

(defn- time-text
  [t]
  (some-> t coerce/format-date))

(defn- out
  [timestamp-key {:keys [at] :as e}]
  (-> (dissoc e :at :ord :log :details :definitionId)
      (assoc timestamp-key (time-text at))
      (update-vals #(if (instance? java.time.Instant %) (time-text %) %))))

(defn- detail-out
  [e]
  (let [{:keys [value]} e
        v (some-> value vars/encode-value)]
    (-> (out :time e)
        (dissoc :value)
        (assoc :variableType (:type v) :value (:value v) :valueInfo (:valueInfo v)
               :removalTime nil))))

(defn- fill
  "Exactly the keys Camunda sends, null where the entry lacks one."
  [ks e]
  (select-keys (merge (zipmap ks (repeat nil)) e) ks))

;;; Routes

(defn- params-of
  [req]
  (if (= :post (:request-method req))
    (update-keys (dto/body req) name)
    (:query-params req)))

(defn- sorting
  [req]
  (let [post? (= :post (:request-method req))
        p (params-of req)
        items (if post?
                (:sorting (dto/body req))
                (when (or (get p "sortBy") (get p "sortOrder"))
                  [{:sortBy (get p "sortBy") :sortOrder (get p "sortOrder")}]))]
    items))

(defn- compare-nil-first
  [a b]
  (cond (and (nil? a) (nil? b)) 0 (nil? a) -1 (nil? b) 1 :else (compare a b)))

(defn- sorted
  [entries sorts items]
  (let [keyed (mapv (fn [{:keys [sortBy sortOrder]}]
                      (when-not (and sortBy sortOrder)
                        (dto/bad-request "Only a single sorting parameter specified. sortBy and sortOrder required"))
                      (let [f (get sorts sortBy)]
                        (when-not f
                          (dto/bad-request (str "Cannot set query parameter 'sortBy' to value '" sortBy "'")))
                        (when-not (#{"asc" "desc"} sortOrder)
                          (dto/bad-request (str "Cannot set query parameter 'sortOrder' to value '" sortOrder "'")))
                        [f (= "desc" sortOrder)]))
                    items)
        base (sort-by (juxt :at :ord :id) entries)]
    (if (empty? keyed)
      base
      (sort (fn [a b]
              (or (first (remove zero? (map (fn [[f desc?]]
                                              (let [c (compare-nil-first (f a) (f b))] (if desc? (- c) c)))
                                            keyed)))
                  0))
            base))))

(defn- paged
  [entries req]
  (let [n (fn [k]
            (when-let [v (dto/query req k)]
              (or (when (re-matches #"-?\d{1,9}" v) (parse-long v))
                  (dto/fail 404 "QueryParamException" "HTTP 404 Not Found"))))
        from (max 0 (or (n "firstResult") 0))
        size (n "maxResults")]
    (if (and size (neg? size))
      []
      (cond->> (drop from entries) size (take size)))))

(defn- matching
  [svc kind filters req]
  (let [p (params-of req)
        preds (predicates filters p)]
    (->> (entries-for svc kind (visible-runs svc p))
         (filter #(= kind (:log %)))
         (filter (fn [e] (every? #(% e) preds))))))

(defn- resource
  [svc path {:keys [kind filters sorts make by-id extra data?]}]
  (let [list-handler (fn [req]
                       (dto/ok (->> (sorted (matching svc kind filters req) sorts (sorting req))
                                    (#(paged % req))
                                    (mapv make))))
        count-handler (fn [req] (dto/ok {:count (count (matching svc kind filters req))}))
        by-id-handler (fn [req]
                        (let [wanted (dto/path req :id)
                              e (first (filter #(= wanted (:id %))
                                               (entries-for svc kind (visible-runs svc {}))))]
                          (if (and e (= kind (:log e)))
                            (dto/ok (make e))
                            (dto/fail 404 "InvalidRequestException"
                                      (if (= "detail" by-id)
                                        (str "Historic detail with Id '" wanted "' does not exist.")
                                        (str "Historic " by-id " with id " wanted " does not exist"))))))
        text-handler (fn [req]
                       (let [wanted (dto/path req :id)
                             e (first (filter #(= wanted (:id %))
                                              (entries-for svc kind (visible-runs svc {}))))]
                         (if (and e (= kind (:log e)) (:details e))
                           {:status 200 :headers {"content-type" "text/plain"} :body (:details e)}
                           (dto/fail 406 "NotAcceptableException" "HTTP 406 Not Acceptable"))))
        data-handler (fn [req]
                       (let [wanted (dto/path req :id)
                             e (first (filter #(= wanted (:id %))
                                              (entries-for svc kind (visible-runs svc {}))))]
                         (if (and e (= kind (:log e)))
                           (variables/binary-value svc (:value e) wanted)
                           (dto/fail 404 "InvalidRequestException"
                                     (str "Historic detail with Id '" wanted "' does not exist.")))))]
    (cond-> [path
             ["" {:get {:handler list-handler} :post {:handler list-handler}}]
             ["/count" {:get {:handler count-handler} :post {:handler count-handler}}]]
      by-id (conj (cond-> ["/{id}" ["" {:get {:handler by-id-handler}}]]
                    extra (conj [extra {:get {:handler text-handler}}])
                    data? (conj ["/data" {:get {:handler data-handler}}]))))))

(def ^:private job-sorts
  {"timestamp" :at "occurrence" :at "jobId" :jobId "jobDefinitionId" :jobDefinitionId
   "jobDueDate" :jobDueDate "jobRetries" :jobRetries "jobPriority" :jobPriority
   "activityId" :activityId "executionId" :executionId "processInstanceId" :processInstanceId
   "processDefinitionId" :processDefinitionId "processDefinitionKey" :processDefinitionKey
   "deploymentId" :deploymentId "tenantId" :tenantId})

(def ^:private external-sorts
  {"timestamp" :at "externalTaskId" :externalTaskId "topicName" :topicName "workerId" :workerId
   "retries" :retries "priority" :priority "activityId" :activityId
   "activityInstanceId" :activityInstanceId "executionId" :executionId
   "processInstanceId" :processInstanceId "processDefinitionId" :processDefinitionId
   "processDefinitionKey" :processDefinitionKey "tenantId" :tenantId})

(def ^:private identity-sorts
  {"time" :at "type" :type "userId" :userId "groupId" :groupId "taskId" :taskId
   "processDefinitionId" :processDefinitionId "processDefinitionKey" :processDefinitionKey
   "operationType" :operationType "assignerId" :assignerId "tenantId" :tenantId})

(def ^:private detail-sorts
  {"processInstanceId" :processInstanceId "variableName" :variableName "variableType" :variableType
   "variableRevision" :revision "formPropertyId" :formPropertyId "time" :at "occurrence" :at
   "tenantId" :tenantId})

(def ^:private job-keys
  [:id :timestamp :removalTime :jobId :jobRetries :jobPriority :jobExceptionMessage :jobDueDate
   :jobDefinitionId :jobDefinitionType :jobDefinitionConfiguration :activityId :failedActivityId
   :executionId :processInstanceId :processDefinitionId :processDefinitionKey :deploymentId
   :tenantId :hostname :batchId :rootProcessInstanceId :creationLog :failureLog :successLog :deletionLog])

(def ^:private external-keys
  [:id :timestamp :removalTime :externalTaskId :topicName :workerId :priority :retries
   :errorMessage :activityId :activityInstanceId :executionId :processInstanceId
   :processDefinitionId :processDefinitionKey :tenantId :rootProcessInstanceId
   :creationLog :failureLog :successLog :deletionLog])

(def ^:private identity-keys
  [:id :time :type :userId :groupId :taskId :processDefinitionId :processDefinitionKey
   :operationType :assignerId :tenantId :rootProcessInstanceId :removalTime])

(def ^:private operation-keys
  [:id :processDefinitionId :processDefinitionKey :processInstanceId :executionId :caseDefinitionId
   :caseInstanceId :caseExecutionId :taskId :externalTaskId :jobId :jobDefinitionId :batchId
   :userId :timestamp :operationId :operationType :entityType :property :orgValue :newValue
   :removalTime :rootProcessInstanceId :category :annotation :deploymentId])

(def ^:private detail-keys
  [:type :id :processDefinitionKey :processDefinitionId :processInstanceId :activityInstanceId
   :executionId :caseDefinitionKey :caseDefinitionId :caseInstanceId :caseExecutionId :taskId
   :tenantId :userOperationId :time :removalTime :rootProcessInstanceId :variableName
   :variableInstanceId :variableType :value :valueInfo :initial :revision
   :errorMessage])

(defn- annotation-handler
  "PUT set-annotation or clear-annotation of a user operation (all its entries)."
  [{:keys [history]} clear?]
  (fn [req]
    (let [op-id (dto/path-uuid req :operationId)]
      (try
        (hist/annotate-operation! history op-id (when-not clear? (:annotation (dto/body req)))
                                  {:actor (dto/actor req)})
        (catch clojure.lang.ExceptionInfo e
          (if (= :history/not-found (:type (ex-data e)))
            (dto/fail 400 "BadUserRequestException" "operation is null" 0)
            (throw e))))
      dto/no-content)))

(defn routes
  "Route data of the event-based history resources."
  [svc]
  [(resource svc "/job-log"
             {:kind :job :filters job-filters :sorts job-sorts :by-id "job log" :extra "/stacktrace"
              :make (comp #(fill job-keys %) #(out :timestamp %))})
   (resource svc "/external-task-log"
             {:kind :external-task :filters external-filters :sorts external-sorts
              :by-id "external task log" :extra "/error-details"
              :make (comp #(fill external-keys %) #(out :timestamp %))})
   (resource svc "/identity-link-log"
             {:kind :identity-link :filters identity-filters :sorts identity-sorts
              :make (comp #(fill identity-keys %) #(out :time %))})
   (resource svc "/user-operation"
             {:kind :user-operation :filters operation-filters :sorts {"timestamp" :at}
              :make (comp #(fill operation-keys %) #(out :timestamp %))})
   ["/user-operation/{operationId}"
    ["/set-annotation" {:put {:handler (annotation-handler svc false)}}]
    ["/clear-annotation" {:put {:handler (annotation-handler svc true)}}]]
   (resource svc "/detail"
             {:kind :detail :filters detail-filters :sorts detail-sorts :by-id "detail" :data? true
              :make (comp #(fill detail-keys %) detail-out)})])
