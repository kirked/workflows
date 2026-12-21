;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.history.log
  "Camunda's event-based history built from one run's events (DESIGN 8.1): job log, external task
   log, identity link log, user operation log and variable details. Nothing is stored for them; the
   events are the source, so the entries are rebuilt on each query.

   Entries use Camunda's field names. :definition-id is added for the caller to turn into
   processDefinitionId and processDefinitionKey. Each entry has :at (java.time.Instant) for sorting."
  (:require [charred.api :as c]
            [wf.id :as id]
            [wf.projection.row :as row]
            [wf.query.coerce :as coerce]))

(def ^:private default-retries 3)

(defn- text
  [x]
  (some-> x id/uuid->text))

(defn- entry-id
  [e slot]
  (id/uuid->text (row/derived-id "log" (:event-id e) slot)))

(defn- base
  [{:keys [run-id root-id definition-id]} e]
  {:at (:at e)
   :definitionId definition-id
   :processInstanceId (text run-id)
   :rootProcessInstanceId (text root-id)
   :executionId (text run-id)})

(defn- activity-instance
  [process-step step-id]
  (when (and process-step step-id) (id/activity-text process-step step-id)))

(defn- puts
  [m & kvs]
  (reduce (fn [m [k v]] (cond-> m (some? v) (assoc k v))) m (partition 2 kvs)))

;;; Job and external task logs

(def ^:private job-types {:async "async-continuation" :timer "timer-intermediate-transition"})

(defn- job-entry
  [ctx e job slot {:keys [message details retries kind]}]
  (let [ext? (= :external-task (:kind job))
        step (:process-step job)]
    (puts (merge (base ctx e)
                 {:id (entry-id e slot) :ord [(:event-id e) slot]
                  :log (if ext? :external-task :job)
                  :activityId step
                  :priority (:priority job 0)
                  :creationLog (= kind :creation) :failureLog (= kind :failure)
                  :successLog (= kind :success) :deletionLog (= kind :deletion)})
          (if ext? :externalTaskId :jobId) (text (:job-id job))
          :activityInstanceId (activity-instance step (:step-id job))
          :topicName (:topic job)
          :workerId (when ext? (:worker-id job))
          :retries (when ext? retries)
          :jobRetries (when-not ext? retries)
          :jobPriority (when-not ext? (:priority job 0))
          :details details
          :errorMessage (when ext? message)
          :jobExceptionMessage (when-not ext? message)
          :failedActivityId (when (and (not ext?) (not= kind :creation)) step)
          :jobDueDate (when-not ext? (:due job))
          :jobDefinitionType (when-not ext? (get job-types (:kind job)))
          :jobDefinitionConfiguration (when (and (not ext?) (= :async (:kind job)))
                                        (str "async-" (name (or (:phase job) :before)))))))

;;; Identity link log

(defn- link-entry
  [ctx e slot task op {:keys [type user-id group-id]}]
  (puts (merge (base ctx e)
               {:id (entry-id e slot) :ord [(:event-id e) slot] :log :identity-link
                :type type :operationType op :assignerId (:actor e)
                :taskId (text (:task-id task))})
        :userId user-id :groupId group-id))

;;; User operation log

(defn- operation
  [ctx e slot {:keys [type entity category property org new task-id job-id]}]
  (puts (merge (base ctx e)
               {:id (entry-id e slot) :ord [(:event-id e) slot] :log :user-operation
                :operationId (text (:op-id e)) :userId (:actor e)
                :operationType type :entityType entity :category category})
        :property property :orgValue org :newValue new
        :taskId (text task-id) :jobId (text job-id)))

(defn- group-types
  "{op-id #{event types}} over a run's events."
  [events]
  (reduce (fn [m {:keys [op-id type]}] (update m op-id (fnil conj #{}) type)) {} events))

(def ^:private variable-only #{:variable/set :variable/removed :task/updated})

(defn- task-operation
  [_e action old new]
  (case action
    :claim {:type "Claim" :property "assignee" :org old :new new}
    :unclaim {:type "Claim" :property "assignee" :org old :new new}
    :delegate {:type "Delegate" :property "delegation" :org nil :new "PENDING"}
    :resolve {:type "Resolve" :property "delegation" :org "PENDING" :new "RESOLVED"}
    {:type "Assign" :property "assignee" :org old :new new}))

;;; Variable details

(defn- var-value
  [{:keys [value]}]
  value)

;;; Reduction

(defn- on-event
  "One event: [state' entries]."
  [ctx groups state {:keys [type data] :as e}]
  (let [group (get groups (:op-id e))
        step-id (:step-id data)]
    (case type
      :step/started
      [(-> state
           (assoc-in [:steps (:step-id data)] (:process-step data))
           (update :open (fnil conj #{}) (:step-id data))
           (assoc :stepped true))
       []]

      (:step/completed :step/cancelled)
      (let [sid (:step-id data)
            task (get-in state [:step-tasks sid])
            job-id (get-in state [:step-jobs sid])
            job (get-in state [:jobs job-id])
            deleted? (and job (= type :step/cancelled) (not (:done job)))]
        [(-> state (update :open (fnil disj #{}) sid) (cond-> job (assoc-in [:jobs job-id :done] true)))
         (cond-> []
           deleted?
           (conj (job-entry ctx e job 0 {:kind :deletion :retries (:retries job)}))
           (and task (= type :step/completed) (not (contains? group :job/completed))
                (not (contains? group :job/failed)))
           (conj (operation ctx e 1 {:type "Complete" :entity "Task" :category "TaskWorker"
                                     :property "delete" :org "false" :new "true"
                                     :task-id (:task-id task)})))])

      :job/created
      (let [job (merge {:retries (:retries data default-retries) :priority (:priority data 0)
                        :process-step (get-in state [:steps (:step-id data)])}
                       (cond-> (select-keys data [:job-id :step-id :process-step :kind :phase :topic :due])
                         (nil? (:process-step data)) (dissoc :process-step)))
            job (cond-> job (= :external-task (:kind job)) (assoc :retries nil))]
        [(cond-> (assoc-in state [:jobs (:job-id data)] job)
           (:step-id data) (assoc-in [:step-jobs (:step-id data)] (:job-id data)))
         (if (= :timer (:kind job))
           []
           [(job-entry ctx e job 0 {:kind :creation :retries (:retries job)})])])

      :job/failed
      (let [job (get-in state [:jobs (:job-id data)])]
        [(-> state
             (assoc-in [:jobs (:job-id data) :retries] (:retries data))
             (cond-> (:worker-id data) (assoc-in [:jobs (:job-id data) :worker-id] (:worker-id data))))
         (when job
           [(job-entry ctx e (cond-> job (:worker-id data) (assoc :worker-id (:worker-id data)))
                       0 {:kind :failure :message (:message data) :details (:details data)
                          :retries (:retries job)})])])

      :job/completed
      (let [job (get-in state [:jobs (:job-id data)])]
        [(cond-> (assoc-in state [:jobs (:job-id data) :done] true)
           (and job (not= :external-task (:kind job))) (update :internal-ops (fnil conj #{}) (:op-id e)))
         (when (and job (not= :timer (:kind job)))
           [(job-entry ctx e job 0 {:kind (if (:deleted data) :deletion :success)
                                    :retries (:retries job)})])])

      :job/updated
      (let [job (get-in state [:jobs (:job-id data)])]
        [(cond-> state
           (:retries data) (assoc-in [:jobs (:job-id data) :retries] (:retries data))
           (:priority data) (assoc-in [:jobs (:job-id data) :priority] (:priority data)))
         (when (and job (:retries data) (= #{:job/updated} (disj group :incident/resolved)))
           [(operation ctx e 0 {:type "SetJobRetries" :entity "Job" :category "Operator"
                                :property "retries" :org (str (:retries job)) :new (str (:retries data))
                                :job-id (:job-id data)})])])

      :task/created
      (let [t {:task-id (:task-id data) :assignee (:assignee data) :owner (:owner data)}
            links (cond-> []
                    (:assignee data)
                    (conj (link-entry ctx e 0 t "add" {:type "assignee" :user-id (:assignee data)}))
                    (:owner data)
                    (conj (link-entry ctx e 1 t "add" {:type "owner" :user-id (:owner data)})))
            links (into links
                        (map-indexed (fn [i g] (link-entry ctx e (+ 2 i) t "add"
                                                           {:type "candidate" :group-id g})))
                        (:candidate-groups data))
            links (into links
                        (map-indexed (fn [i u] (link-entry ctx e (+ 20 i) t "add"
                                                           {:type "candidate" :user-id u})))
                        (:candidate-users data))]
        [(cond-> (assoc-in state [:tasks (:task-id data)] t)
           step-id (assoc-in [:step-tasks step-id] t))
         links])

      :task/assigned
      (let [t (get-in state [:tasks (:task-id data)])
            old (:assignee t)
            new (:assignee data)
            changed? (not= old new)]
        [(assoc-in state [:tasks (:task-id data) :assignee] new)
         (cond-> []
           (and t changed? old) (conj (link-entry ctx e 0 t "delete" {:type "assignee" :user-id old}))
           (and t changed? new) (conj (link-entry ctx e 1 t "add" {:type "assignee" :user-id new}))
           (and t changed?)
           (conj (operation ctx e 2 (assoc (task-operation e (:action data) old new)
                                           :entity "Task" :category "TaskWorker"
                                           :task-id (:task-id data)))))])

      :task/updated
      (let [t (get-in state [:tasks (:task-id data)])
            old (:owner t)
            new (:owner data)]
        [(assoc-in state [:tasks (:task-id data) :owner] new)
         (when (and t (not= old new))
           (cond-> []
             old (conj (link-entry ctx e 0 t "delete" {:type "owner" :user-id old}))
             new (conj (link-entry ctx e 1 t "add" {:type "owner" :user-id new}))))])

      (:task/identity-added :task/identity-removed)
      (let [t (get-in state [:tasks (:task-id data)])
            add? (= :task/identity-added type)
            who (or (:user-id data) (:group-id data))]
        [state
         (when t
           [(link-entry ctx e 0 t (if add? "add" "delete")
                        {:type (:role data) :user-id (:user-id data) :group-id (:group-id data)})
            (operation ctx e 1 {:type (str (if add? "Add" "Delete") (if (:group-id data) "Group" "User") "Link")
                                :entity "IdentityLink" :category "TaskWorker"
                                :property (:role data)
                                :org (when-not add? who) :new (when add? who)
                                :task-id (:task-id data)})])])

      :variable/set
      (let [k [(:scope data) (:name data)]
            prior (get-in state [:vars k])
            var-id (or (:id prior)
                       (id/uuid->text (row/derived-id "variable" (:stream/id e) (:scope data)
                                                      (:name data) (:seq e))))
            rev (if prior (inc (:rev prior)) 0)
            sid (or step-id
                    (when-let [open (:open state)]
                      (when (= 1 (count open))
                        (let [sid (first open)
                              job (get-in state [:jobs (get-in state [:step-jobs sid])])]
                          (when-not (and job (not (:done job)) (= :before (:phase job)))
                            sid)))))
            act (cond
                  (not (:stepped state)) (text (:run-id ctx))
                  (and sid (get-in state [:steps sid]))
                  (activity-instance (get-in state [:steps sid]) sid))
            task-id (:task-id data)
            var (var-value data)]
        [(assoc-in state [:vars k] {:id var-id :rev rev})
         (cond-> [(puts (merge (base ctx e)
                               {:id (entry-id e 0) :ord [(:event-id e) 0] :log :detail :type "variableUpdate"
                                :variableName (:name data) :variableInstanceId var-id
                                :value var :initial (not (:stepped state)) :revision rev
                                :time (:at e)})
                        :activityInstanceId act :taskId (text task-id)
                        :userOperationId (when-not (contains? (:internal-ops state) (:op-id e))
                                           (text (:op-id e))))]
           (and (seq group) (every? variable-only group) (= :variable/set type))
           (conj (operation ctx e 1 {:type "SetVariable" :entity "Variable"
                                     :category (if task-id "TaskWorker" "Operator")
                                     :task-id task-id})))])

      :variable/removed
      [state
       (when (and (seq group) (every? variable-only group))
         [(operation ctx e 1 {:type "RemoveVariable" :entity "Variable" :category "Operator"})])]

      :run/started
      [state
       (concat
        ;; the call as a whole, as Camunda: no instance, before the creations
        (when-let [n (:restart-count data)]
          (for [[slot property value] [[-2 "nrOfInstances" (str n)] [-1 "async" "false"]]]
            (-> (operation ctx e slot {:type "RestartProcessInstance" :entity "ProcessInstance"
                                       :category "Operator" :property property :new value})
                (dissoc :processInstanceId :executionId :rootProcessInstanceId))))
        (when-not (:parent data)
          [(operation ctx e 0 {:type "Create" :entity "ProcessInstance" :category "Operator"})]))]

      :run/modified
      [state
       (when-not (:silent? data)
         [(cond-> (operation ctx e 0 {:type "ModifyProcessInstance" :entity "ProcessInstance"
                                      :category "Operator"})
            (:annotation data) (assoc :annotation (:annotation data)))])]

      :run/ended
      [state
       ;; a modification that leaves nothing live is logged as that, not as a deletion
       (when (and (= :canceled (:status data)) (not (contains? group :run/modified)))
         [(operation ctx e 0 {:type "Delete" :entity "ProcessInstance" :category "Operator"})])]

      :run/suspension-set
      [state
       [(operation ctx e 0 {:type (if (:suspended data) "Suspend" "Activate")
                            :entity "ProcessInstance" :category "Operator"
                            :property "suspensionState" :new (if (:suspended data) "suspended" "active")})]]

      [state []])))

;;; Batch operations

(def ^:private creation-ops
  "Batch type to [operation type, entity type, property names] of its creation entries."
  {"instance-deletion" ["Delete" "ProcessInstance" [:nrOfInstances :async :deleteReason]]
   "instance-update-suspension-state" [nil "ProcessInstance" [:nrOfInstances :async]]
   "set-variables" ["SetVariables" "ProcessInstance" [:nrOfInstances :nrOfVariables :async]]
   "correlate-message" ["CorrelateMessage" "ProcessInstance"
                        [:messageName :nrOfInstances :nrOfVariables :async]]
   "instance-modification" ["ModifyProcessInstance" "ProcessInstance" [:nrOfInstances :async]]
   "set-job-retries" ["SetJobRetries" "Job" [:nrOfInstances :async :retries]]
   "set-external-task-retries" ["SetExternalTaskRetries" "ExternalTask" [:nrOfInstances :async :retries]]
   "historic-instance-deletion" ["DeleteHistory" "ProcessInstance" [:nrOfInstances :async :deleteReason]]
   "historic-decision-instance-deletion" ["DeleteHistory" "DecisionInstance"
                                          [:nrOfInstances :async :deleteReason]]
   "process-set-removal-time" ["SetRemovalTime" "ProcessInstance"
                               [:mode :removalTime :hierarchical :nrOfInstances :async :updateInChunks
                                :chunkSize]]
   "instance-migration" ["Migrate" "ProcessInstance" [:processDefinitionId :nrOfInstances :async]]})

(defn- creation-values
  [cfg n]
  {:nrOfInstances n :async true :deleteReason (:deleteReason cfg) :retries (:retries cfg)
   :nrOfVariables (count (:variables cfg)) :messageName (:messageName cfg)
   :mode (cond (:absoluteRemovalTime cfg) "ABSOLUTE_REMOVAL_TIME"
               (:clearedRemovalTime cfg) "CLEARED_REMOVAL_TIME"
               :else "CALCULATED_REMOVAL_TIME")
   :removalTime (some-> (:absoluteRemovalTime cfg) coerce/->instant .toEpochMilli) :hierarchical (boolean (:hierarchical cfg))
   :updateInChunks false :chunkSize nil})

(defn- batch-created
  [e]
  (let [{:keys [type config items]} (:data e)
        cfg (some-> config (c/read-json :key-fn keyword))
        [op entity props] (get creation-ops type)
        op (or op (if (:suspended cfg) "SuspendJob" "ActivateJob"))
        vals (creation-values cfg (count items))]
    (cond
      ;; the single-instance form logs one entry, with no property
      (and (= "instance-modification" type) (not (:processDefinitionId cfg)))
      [(operation {} e 0 {:type op :entity entity :category "Operator"})]

      (contains? creation-ops type)
      (into []
            (comp (map-indexed (fn [i k]
                                 (let [v (if (= :processDefinitionId k)
                                           (get-in cfg [:migrationPlan :targetProcessDefinitionId])
                                           (get vals k))]
                                   (when (or (some? v) (contains? #{:removalTime :chunkSize :deleteReason} k))
                                     (operation {} e i (cond-> {:type op :entity entity :category "Operator"
                                                                :property (name k)
                                                                :new (some-> v str)}
                                                         (= :processDefinitionId k)
                                                         (assoc :org (get-in cfg [:migrationPlan :sourceProcessDefinitionId]))))))))
                  (remove nil?))
            props))))

(defn batch-entries
  "User operation entries of a batch stream's decoded `events` (creation, suspension, deletion);
   each also has :batchId, except those of creation as in Camunda."
  [batch-id events]
  (let [e-op (fn [e] (assoc e :op-id (or (:op-id e) (:event-id e))))
        on (fn [e type property new]
             (-> (operation {} (e-op e) 0 {:type type :entity "Batch" :category "Operator"
                                           :property property :new new})
                 (assoc :batchId (text batch-id))))]
    (into []
          (mapcat (fn [e]
                    (case (:type e)
                      :batch/created (batch-created (e-op e))
                      :batch/suspension-set [(on e (if (get-in e [:data :suspended]) "SuspendBatch" "ActivateBatch")
                                                 "suspensionState"
                                                 (if (get-in e [:data :suspended]) "suspended" "active"))]
                      :batch/deleted [(if (get-in e [:data :history-only])
                                        (on e "DeleteHistory" nil nil)
                                        (on e "Delete" "cascadeToHistory" (str (boolean (get-in e [:data :cascade])))))]
                      nil)))
          events)))

(defn- annotate
  [entries events]
  (let [notes (into {} (comp (filter (comp #{:operation/annotated} :type))
                             (map (fn [e] [(id/uuid->text (get-in e [:data :target-op-id]))
                                           (get-in e [:data :annotation])])))
                    events)]
    (if (empty? notes)
      entries
      (mapv (fn [x]
              (if (= :user-operation (:log x))
                (cond-> x (contains? notes (:operationId x)) (assoc :annotation (get notes (:operationId x))))
                x))
            entries))))

(defn entries
  "Log entries of one run: `ctx` is {:run-id :root-id :definition-id}, `events` its decoded
   events in seq order. Each entry has :log, one of :job :external-task :identity-link
   :user-operation :detail."
  [ctx events]
  (let [groups (group-types events)]
    (->> events
         (reduce (fn [[state out] e]
                   (let [[state' xs] (on-event ctx groups state e)]
                     [state' (into out xs)]))
                 [{} []])
         second
         (#(annotate % events)))))
