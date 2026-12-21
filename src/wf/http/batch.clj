;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.batch
  "/batch, /history/batch and every asynchronous endpoint that creates a batch (Camunda 7.24),
   over wf.service.batch. `routes` goes below an engine prefix, `history-routes` below /history.

   The creating endpoints validate as the synchronous ones do, store their request body as the
   batch's JSON configuration and the ids it names as its items; the work itself is `runner`,
   called by the job executor with one execution job's items. Items that no longer exist are
   skipped, as in Camunda.

   Not provided: tenants, `deleteReason` of a historic batch, per-type job priorities."
  (:require [charred.api :as c]
            [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.batch :as batch]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.history :as history]
            [wf.http.migration :as migration]
            [wf.http.modification :as modification]
            [wf.http.restart :as restart]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.coerce :as coerce]
            [wf.service.batch :as service]
            [wf.service.correlate :as correlate]
            [wf.service.definition :as definition]
            [wf.service.external :as external]
            [wf.service.history :as history-service]
            [wf.service.instance :as instance]
            [wf.service.job :as job]))

;;; DTOs

(defn- ->uuid
  [x]
  (if (uuid? x) x (id/text->uuid x)))

(defn- batch->dto
  [{:keys [id] :as r}]
  (let [u (->uuid id)]
    (-> (select-keys r [:id :type :totalJobs :jobsCreated :batchJobsPerSeed :invocationsPerBatchJob
                        :suspended :createUserId :startTime :executionStartTime])
        (assoc :seedJobDefinitionId (batch/job-definition-id u "seed")
               :monitorJobDefinitionId (batch/job-definition-id u "monitor")
               :batchJobDefinitionId (batch/job-definition-id u "batch")
               :tenantId nil))))

(defn- statistics->dto
  [r]
  (merge (batch->dto r) (select-keys r [:remainingJobs :completedJobs :failedJobs])))

(defn- history->dto
  [{:keys [id] :as r}]
  (let [u (->uuid id)]
    (-> (select-keys r [:id :type :totalJobs :batchJobsPerSeed :invocationsPerBatchJob
                        :createUserId :startTime :endTime :removalTime :executionStartTime])
        (assoc :seedJobDefinitionId (batch/job-definition-id u "seed")
               :monitorJobDefinitionId (batch/job-definition-id u "monitor")
               :batchJobDefinitionId (batch/job-definition-id u "batch")
               :tenantId nil))))

;;; Reads

(def ^:private sorts #{"batchId" "tenantId"})
(def ^:private history-sorts #{"batchId" "tenantId" "startTime" "endTime"})

(defn- path-id
  [req]
  (or (dto/path-uuid req :id) (java.util.UUID. 0 0)))

(defn- row
  [{:keys [ds engine]} entity id]
  (first (:items (q/fetch! ds engine (authz/scoped {:entity entity :filter {"batchId" id}
                                                    :style :compat})))))

(defn- no-batch
  [req prefix]
  (dto/fail 404 "InvalidRequestException" (str prefix (dto/path req :id) "' does not exist")))

(defn- get-handler
  [svc]
  (fn [req]
    (dto/ok (batch->dto (or (row svc :batch (path-id req))
                            (no-batch req "Batch with id '") )))))

(defn- list-handler
  [svc entity allowed ->dto]
  (fn [req] (dto/ok (mapv ->dto (dto/list-rows svc entity allowed req)))))

(defn- count-handler
  [svc entity allowed]
  (fn [req] (dto/ok (dto/count-rows svc entity allowed req))))

(defn- opts
  [req]
  {:actor (dto/actor req)})

(defn- missing
  "A batch that is not there (or not running) is a 400 whose text names the failed `what`."
  [e req what]
  (if (= :batch/not-found (:type (ex-data e)))
    (dto/bad-request (str "Unable to " what " batch with id '" (dto/path req :id) "'"))
    (throw e)))

(defn- suspend-handler
  [{:keys [batches]}]
  (fn [req]
    (try (service/suspend! batches (path-id req) (vars/flag (:suspended (dto/body req))) (opts req))
         (catch clojure.lang.ExceptionInfo e (missing e req "suspend")))
    dto/no-content))

(defn- delete-handler
  [{:keys [batches]}]
  (fn [req]
    (try (service/delete! batches (path-id req) (dto/flag req "cascade") (opts req))
         (catch clojure.lang.ExceptionInfo e (missing e req "delete")))
    dto/no-content))

(defn- delete-history-handler
  [{:keys [batches]}]
  (fn [req]
    (try (service/delete-history! batches (path-id req) (opts req))
         (catch clojure.lang.ExceptionInfo e (missing e req "delete historic")))
    dto/no-content))

(defn- get-history-handler
  [svc]
  (fn [req]
    (dto/ok (history->dto (or (row svc :history-batch (path-id req))
                              (no-batch req "Historic batch with id '"))))))

;;; Creation

(defn- config
  [x]
  (c/write-json-str x))
(defn- parse
  [s]
  (c/read-json (str s) :key-fn keyword))

(defn- create!
  "Creates the batch and answers it as Camunda does."
  [{:keys [batches] :as svc} type items cfg req & [{:keys [jobs-per-seed items-per-job]}]]
  (let [b (service/create! batches (cond-> {:type type :items (mapv str items) :config (config cfg)
                                            :actor (dto/actor req)}
                                     jobs-per-seed (assoc :jobs-per-seed jobs-per-seed)
                                     items-per-job (assoc :items-per-job items-per-job)))
        r (first (:items (q/fetch! (:ds svc) (:engine svc)
                                   {:entity :batch :filter {"batchId" (:batch-id b)} :style :compat})))]
    (dto/ok (batch->dto r))))

(defn- texts
  [ids]
  (map id/uuid->text ids))

(defn- selected-runs
  "Distinct run ids named by ids, query and historic query of a body; nil when none is given."
  [svc {:keys [processInstanceIds processInstanceQuery historicProcessInstanceQuery]}]
  (when (some nil? processInstanceIds)
    (dto/bad-request "Process instance ids cannot be null: Process instance ids contains null value"))
  (distinct (concat (keep id/text->uuid processInstanceIds)
                    (when (map? processInstanceQuery) (modification/query-ids svc processInstanceQuery))
                    (when (map? historicProcessInstanceQuery)
                      (history/process-instance-ids svc historicProcessInstanceQuery)))))

(defn- run-batch
  "A handler of the common shape: runs of the body become items of a batch of `type`; `empty`
   is the 400 message when none are named, `cfg` the configuration of the body."
  [svc type empty cfg]
  (fn [req]
    (let [b (dto/body req)
          ids (selected-runs svc b)]
      (when (empty? ids) (dto/bad-request empty))
      (create! svc type (texts ids) (cfg b) req))))

(defn- delete-config
  [b]
  (select-keys b [:deleteReason :skipCustomListeners :skipSubprocesses :skipIoMappings]))

(defn- retries-check
  [retries]
  (cond
    (nil? retries) (dto/bad-request "retries is null")
    (neg? retries) (dto/fail 500 "ProcessEngineException" "Retries count is not greater than or equal to 0" 0)))

(defn- jobs-of-runs
  [{:keys [ds engine]} run-ids]
  (mapcat (fn [run-id]
            (map :id (:items (q/fetch! ds engine {:entity :job :style :compat
                                                  :filter {"processInstanceId" run-id
                                                           "engineJobs" true}}))))
          run-ids))

(defn- run-retries
  [svc]
  (fn [req]
    (let [{:keys [processInstances retries] :as b} (dto/body req)
          runs (selected-runs svc (assoc b :processInstanceIds processInstances))]
      (when (nil? retries) (retries-check retries))
      (when (empty? runs)
        (dto/fail 500 "ProcessEngineException"
                  (str "ENGINE-13051 You must specify at least one of or one of processInstanceIds, "
                       "processInstanceQuery, or historicProcessInstanceQuery.")
                  0))
      (retries-check retries)
      (let [ids (distinct (jobs-of-runs svc runs))]
        (when (empty? ids) (dto/bad-request "jobIds is empty"))
        (create! svc "set-job-retries" ids (select-keys b [:retries :dueDate]) req)))))

(defn- job-retries
  [{:keys [ds engine] :as svc}]
  (fn [req]
    (let [{:keys [jobIds jobQuery retries] :as b} (dto/body req)]
      (when-not (or (seq jobIds) (map? jobQuery))
        (dto/fail 500 "ProcessEngineException" "ENGINE-13050 You must specify at least one of jobIds or jobQuery." 0))
      (retries-check retries)
      (let [queried (when (map? jobQuery)
                      (map :id (:items (q/fetch! ds engine
                                                 {:entity :job :style :compat
                                                  :filter (-> (update-keys jobQuery name)
                                                              (assoc "engineJobs" true))}))))
            ids (distinct (concat jobIds queried))]
        (when (empty? ids) (dto/bad-request "jobIds is empty"))
        (create! svc "set-job-retries" ids (select-keys b [:retries :dueDate]) req)))))

(defn- external-retries
  [{:keys [ds engine] :as svc}]
  (fn [req]
    (let [{:keys [retries externalTaskIds externalTaskQuery] :as b} (dto/body req)
          runs (selected-runs svc b)
          ids (distinct (concat externalTaskIds
                                (when (map? externalTaskQuery)
                                  (map :id (:items (q/fetch! ds engine
                                                             {:entity :external-task :style :compat
                                                              :filter (update-keys externalTaskQuery name)}))))
                                (mapcat (fn [run-id]
                                          (map :id (:items (q/fetch! ds engine
                                                                     {:entity :external-task :style :compat
                                                                      :filter {"processInstanceId" run-id}}))))
                                        runs)))]
      (when-not retries (dto/bad-request "The number of retries cannot be null."))
      (when (empty? ids) (dto/bad-request "externalTaskIds is empty"))
      (when (neg? retries)
        (dto/fail 400 "BadUserRequestException"
                  "The number of retries cannot be negative: retries is not greater than or equal to 0" nil))
      (create! svc "set-external-task-retries" ids {:retries retries} req))))

(defn- suspension
  [svc]
  (fn [req]
    (let [b (dto/body req)
          ids (selected-runs svc b)]
      (when (empty? ids)
        (dto/bad-request (str "Either processInstanceIds, processInstanceQuery or "
                              "historicProcessInstanceQuery should be set to update the suspension state.")))
      (create! svc "instance-update-suspension-state" (texts ids)
               {:suspended (vars/flag (:suspended b))} req))))

(defn- variables-async
  [svc]
  (fn [req]
    (let [b (dto/body req)
          ids (selected-runs svc b)]
      (when-not (map? (:variables b)) (dto/bad-request "variables is null"))
      (when (empty? ids) (dto/bad-request "No process instances found."))
      (create! svc "set-variables" (texts ids) (select-keys b [:variables]) req))))

(defn- message-async
  [svc]
  (fn [req]
    (let [b (dto/body req)
          ids (selected-runs svc b)]
      (when (empty? ids) (dto/bad-request "No process instances found."))
      (create! svc "correlate-message" (texts ids) (select-keys b [:messageName :variables]) req))))

(defn- modification-async
  [svc one?]
  (fn [req]
    (let [{:keys [processDefinitionId processInstanceIds processInstanceQuery] :as b} (dto/body req)
          ins (modification/instructions b)]
      (if one?
        (let [run (dto/path req :id)]
          (when-not ins (dto/bad-request "Modification instructions cannot be empty"))
          (create! svc "instance-modification" [run] (dissoc b :processInstanceIds) req))
        (do
          (when-not (and processDefinitionId (not= "" processDefinitionId))
            (dto/bad-request "processDefinitionId is null"))
          (when-not (seq (:instructions b)) (dto/bad-request "Modification instructions cannot be empty is empty"))
          (when-not (definition/get-definition (:definitions svc) processDefinitionId)
            (dto/bad-request (str "no deployed process definition found with id '" processDefinitionId
                                  "': processDefinition is null")))
          (let [ids (distinct (concat (map id/text->uuid processInstanceIds)
                                      (when (seq processInstanceQuery)
                                        (modification/query-ids svc processInstanceQuery))))]
            (when-not (seq ids)
              (dto/bad-request "Process instance ids cannot be empty: Process instance ids is empty"))
            (create! svc "instance-modification" (texts ids) b req)))))))

(defn- migration-async
  [svc]
  (fn [req]
    (let [{:keys [migrationPlan processInstanceIds processInstanceQuery]} (dto/body req)
          _ (when-not migrationPlan (dto/fail 500 "NullPointerException" nil 0))
          checked (migration/validate-plan svc migrationPlan)]
      (when (seq (:reports checked))
        (dto/fail 400 "MigrationPlanValidationException" "The migration plan is not valid" 0))
      (let [ids (distinct (concat (keep id/text->uuid processInstanceIds)
                                  (when (seq processInstanceQuery)
                                    (modification/query-ids svc processInstanceQuery))))]
        (when-not (seq ids)
          (dto/fail 400 "BadUserRequestException"
                    "Process instance ids cannot empty: process instance ids is empty" 0))
        (create! svc "instance-migration" (texts ids) (dto/body req) req)))))

(defn- restart-async
  [{:keys [definitions] :as svc}]
  (fn [req]
    (let [b (dto/body req)
          text (dto/path req :id)
          _ (restart/instructions b)
          ids (restart/run-ids svc b)]
      (when-not (definition/get-definition definitions text)
        (dto/bad-request (str "no deployed process definition found with id '" text
                              "': processDefinition is null")))
      (create! svc "instance-restart" (texts ids)
               (assoc (dissoc b :processInstanceIds :historicProcessInstanceQuery) :definitionId text)
               req))))

(defn- historic-delete
  [svc]
  (fn [req]
    (let [{:keys [historicProcessInstanceIds historicProcessInstanceQuery deleteReason]} (dto/body req)
          ids (distinct (concat (keep id/text->uuid historicProcessInstanceIds)
                                (when (map? historicProcessInstanceQuery)
                                  (history/process-instance-ids svc historicProcessInstanceQuery))))]
      (when (empty? ids) (dto/bad-request "historicProcessInstanceIds is empty"))
      (create! svc "historic-instance-deletion" (texts ids) {:deleteReason deleteReason} req))))

(defn- decision-ids
  [{:keys [ds engine] :as svc} {:keys [historicDecisionInstanceIds historicDecisionInstanceQuery]}]
  (distinct (concat historicDecisionInstanceIds
                    (when (map? historicDecisionInstanceQuery)
                      (map :id (dto/fetch svc (authz/scoped {:entity :history-decision-instance
                                                             :filter (update-keys historicDecisionInstanceQuery name)})))))))

(defn- decision-delete
  [svc]
  (fn [req]
    (let [b (dto/body req)
          ids (decision-ids svc b)]
      (when (empty? ids) (dto/bad-request "historicDecisionInstanceIds is empty"))
      (create! svc "historic-decision-instance-deletion" ids (select-keys b [:deleteReason]) req))))

;;; Removal times

(defn- removal-mode
  "The removal time a body asks for: an instant, :cleared or :calculated (the default)."
  [{:keys [absoluteRemovalTime clearedRemovalTime]}]
  (cond
    absoluteRemovalTime (or (coerce/->instant absoluteRemovalTime)
                            (dto/bad-request (str "Cannot convert value \"" absoluteRemovalTime "\" to java type java.util.Date")))
    clearedRemovalTime :cleared
    :else :calculated))

(defn- removal-config
  [b]
  (select-keys b [:absoluteRemovalTime :calculatedRemovalTime :clearedRemovalTime :hierarchical]))

(defn- removal-batch
  "Handler of a set-removal-time endpoint: `ids-of` names the existing items of a body (nil when
   it names none at all), `type` the batch; `none` is Camunda's 400 text when none exist."
  [svc type ids-of none]
  (fn [req]
    (let [b (dto/body req)
          ids (ids-of svc b)]
      (when (nil? ids) (dto/fail 400 "BadUserRequestException" "Neither query nor ids provided."))
      (removal-mode b)
      (when (empty? ids) (dto/fail 400 "BadUserRequestException" none))
      (create! svc type (if (string? (first ids)) ids (texts ids)) (removal-config b) req))))

(defn- process-removal-ids
  [svc {:keys [historicProcessInstanceIds historicProcessInstanceQuery]}]
  (when (or (some? historicProcessInstanceIds) (map? historicProcessInstanceQuery))
    (let [named (keep id/text->uuid historicProcessInstanceIds)]
      (distinct (concat (when (seq named) (history/process-instance-ids svc {:processInstanceIds named}))
                        (when (map? historicProcessInstanceQuery)
                          (history/process-instance-ids svc historicProcessInstanceQuery)))))))

(defn- decision-removal-ids
  [svc {:keys [historicDecisionInstanceIds historicDecisionInstanceQuery]}]
  (when (or (some? historicDecisionInstanceIds) (map? historicDecisionInstanceQuery))
    (let [named (filter id/text->uuid historicDecisionInstanceIds)]
      (distinct (concat (when (seq named)
                          (map :id (dto/fetch svc (authz/scoped {:entity :history-decision-instance
                                                                 :filter {"decisionInstanceIdIn" (vec named)}}))))
                        (when (map? historicDecisionInstanceQuery)
                          (decision-ids svc {:historicDecisionInstanceQuery historicDecisionInstanceQuery})))))))

(defn- batch-removal-ids
  [svc {:keys [historicBatchIds historicBatchQuery]}]
  (when (or (some? historicBatchIds) (map? historicBatchQuery))
    (distinct (concat (keep (fn [i] (when (id/text->uuid i) (:id (row svc :history-batch i))))
                            historicBatchIds)
                      (when (map? historicBatchQuery)
                        (map :id (dto/fetch svc (authz/scoped {:entity :history-batch
                                                               :filter (update-keys historicBatchQuery name)}))))))))

;;; Running

(defn- tolerant
  "Runs (f) and ignores an item that is gone."
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (when-not (contains? #{:instance/not-found :command/run-ended :command/not-found
                                :job/not-found :history/not-found}
                              (:type (ex-data e)))
           (throw e)))))

(defmulti run-items
  "Does the work of one execution job: (run-items type svc cfg items)."
  (fn [type _svc _cfg _items] type))

(defmethod run-items "instance-deletion"
  [_ {:keys [instances]} cfg items]
  (doseq [i items]
    (tolerant #(instance/cancel! instances (id/text->uuid i) {:reason (:deleteReason cfg)}))))

(defmethod run-items "instance-update-suspension-state"
  [_ {:keys [instances]} cfg items]
  (doseq [i items]
    (instance/suspend! instances (id/text->uuid i) (boolean (:suspended cfg)) nil)))

(defmethod run-items "instance-modification"
  [_ svc cfg items]
  (let [ins (modification/instructions cfg)]
    (doseq [i items]
      (modification/modify svc (id/text->uuid i) ins cfg nil i true))))

(defmethod run-items "instance-migration"
  [_ svc cfg items]
  (let [{:keys [migrationPlan]} cfg
        checked (migration/validate-plan svc migrationPlan)]
    (doseq [i items]
      (migration/migrate svc [i (id/text->uuid i)] checked cfg (:variables migrationPlan) nil))))

(defmethod run-items "instance-restart"
  [_ svc cfg items]
  (restart/restart svc (:definitionId cfg) (assoc cfg :processInstanceIds items) nil))

(defmethod run-items "set-job-retries"
  [_ {:keys [jobs]} cfg items]
  (doseq [i items]
    (tolerant #(job/set-retries! jobs (id/text->uuid i) (:retries cfg) {}))))

(defmethod run-items "set-external-task-retries"
  [_ {:keys [external]} cfg items]
  (external/set-retries! external (mapv id/text->uuid items) (:retries cfg) {}))

(defmethod run-items "set-variables"
  [_ {:keys [instances]} cfg items]
  (let [vs (vars/decode (:variables cfg))]
    (doseq [i items :let [u (id/text->uuid i)]]
      (tolerant #(instance/modify-variables! instances {:run-id u :scope-id u} {:set vs})))))

(defmethod run-items "correlate-message"
  [_ {:keys [correlate]} cfg items]
  (doseq [i items]
    (correlate/correlate! correlate {:name (:messageName cfg) :run-id (id/text->uuid i) :run-id-text i
                                     :variables (vars/decode (:variables cfg)) :all? true})))

(defmethod run-items "historic-instance-deletion"
  [_ {:keys [history]} _ items]
  (doseq [i items]
    (tolerant #(history-service/delete-run! history (id/text->uuid i) {}))))

(defmethod run-items "historic-decision-instance-deletion"
  [_ {:keys [history]} _ items]
  (doseq [i items]
    (tolerant #(history-service/delete-decision! history (id/text->uuid i) {}))))

(defn- removal-items
  [{:keys [history]} kind cfg items]
  (history-service/set-removal-time!
   history (mapv (fn [i] [kind (id/text->uuid i)]) items)
   {:how (removal-mode cfg) :hierarchical? (:hierarchical cfg)}))

(defmethod run-items "process-set-removal-time" [_ svc cfg items] (removal-items svc :run cfg items))
(defmethod run-items "decision-set-removal-time" [_ svc cfg items] (removal-items svc :decision cfg items))
(defmethod run-items "batch-set-removal-time" [_ svc cfg items] (removal-items svc :batch cfg items))

(defn- services
  "The services the item runners use, over `ds` (a transaction) and its command service."
  [{:keys [ds kind command] :as cfg}]
  (let [base (select-keys cfg [:ds :kind :command :history-mode :history-ttl])]
    {:ds ds :engine (q/engine kind)
     :instances (instance/service base)
     :definitions (definition/service base)
     :history (history-service/service base)
     :jobs {:command command}
     :external (external/service command (external/poller))
     :correlate (correlate/service (select-keys base [:ds :kind :command]))}))

(defn runner
  "The command service's :batch-runner: (fn [command tx batch items]). `cfg` is
   {:kind :history-mode :history-ttl}."
  [cfg]
  (fn [command tx {:keys [type config]} items]
    (let [cmd (assoc command :ds tx)]
      (run-items type (services (assoc cfg :ds tx :command cmd)) (parse config) items))))

;;; Routes

(defn routes
  "Route data below `prefix`; `svc` needs :ds :kind :command."
  [{:keys [ds kind command] :as base}]
  (let [svc (assoc (select-keys base [:ds :kind :command])
                   :engine (q/engine kind)
                   :batches {:command command}
                   :instances (instance/service (select-keys base [:ds :kind :command]))
                   :definitions (definition/service (select-keys base [:ds :kind :command]))
                   :history (history-service/service (select-keys base [:ds :kind :command :history-mode :history-ttl])))
        lists (fn [entity allowed ->dto]
                {:get {:handler (list-handler svc entity allowed ->dto)}
                 :post {:handler (list-handler svc entity allowed ->dto)}})
        counts (fn [entity allowed]
                 {:get {:handler (count-handler svc entity allowed)}
                  :post {:handler (count-handler svc entity allowed)}})]
    [["/batch" (lists :batch sorts batch->dto)]
     ["/batch/count" (counts :batch sorts)]
     ["/batch/statistics" (lists :batch sorts statistics->dto)]
     ["/batch/statistics/count" (counts :batch sorts)]
     ["/batch/{id}" {:get {:handler (get-handler svc)} :delete {:handler (delete-handler svc)}}]
     ["/batch/{id}/suspended" {:put {:handler (suspend-handler svc)}}]
     ["/process-instance/delete" {:post {:handler (run-batch svc "instance-deletion"
                                                              "processInstanceIds is empty" delete-config)}}]
     ["/process-instance/delete-historic-query-based"
      {:post {:handler (run-batch svc "instance-deletion" "processInstanceIds is empty" delete-config)}}]
     ["/process-instance/suspended-async" {:post {:handler (suspension svc)}}]
     ["/process-instance/job-retries" {:post {:handler (run-retries svc)}}]
     ["/process-instance/job-retries-historic-query-based" {:post {:handler (run-retries svc)}}]
     ["/process-instance/variables-async" {:post {:handler (variables-async svc)}}]
     ["/process-instance/message-async" {:post {:handler (message-async svc)}}]
     ["/process-instance/{id}/modification-async" {:post {:handler (modification-async svc true)}}]
     ["/modification/executeAsync" {:post {:handler (modification-async svc false)}}]
     ["/migration/executeAsync" {:post {:handler (migration-async svc)}}]
     ["/process-definition/{id}/restart-async" {:post {:handler (restart-async svc)}}]
     ["/job/retries" {:post {:handler (job-retries svc)}}]
     ["/external-task/retries-async" {:post {:handler (external-retries svc)}}]]))

(defn history-routes
  "Route data below /history."
  [{:keys [kind command] :as base}]
  (let [svc (assoc (select-keys base [:ds :kind :command])
                   :engine (q/engine kind)
                   :batches {:command command}
                   :history (history-service/service (select-keys base [:ds :kind :command :history-mode :history-ttl])))]
    [["/batch" {:get {:handler (list-handler svc :history-batch history-sorts history->dto)}
                :post {:handler (list-handler svc :history-batch history-sorts history->dto)}}]
     ["/batch/count" {:get {:handler (count-handler svc :history-batch history-sorts)}
                      :post {:handler (count-handler svc :history-batch history-sorts)}}]
     ["/process-instance/delete" {:post {:handler (historic-delete svc)}}]
     ["/decision-instance/delete" {:post {:handler (decision-delete svc)}}]
     ["/process-instance/set-removal-time"
      {:post {:handler (removal-batch svc "process-set-removal-time" process-removal-ids
                                     "historicProcessInstances is empty")}}]
     ["/decision-instance/set-removal-time"
      {:post {:handler (removal-batch svc "decision-set-removal-time" decision-removal-ids
                                     "historicDecisionInstances is empty")}}]
     ["/batch/set-removal-time"
      {:post {:handler (removal-batch svc "batch-set-removal-time" batch-removal-ids
                                     "historicBatches is empty")}}]
     ["/batch/{id}" {:get {:handler (get-history-handler svc)}
                     :delete {:handler (delete-history-handler svc)}}]]))
