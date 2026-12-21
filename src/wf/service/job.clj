;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.job
  "Operations on jobs, job definitions and incidents. `svc` is {:command command-service};
   opts: :actor. Changes are events, on the run's stream, or on the definition's for start timers
   and job definitions.
   Failures are ex-info with :type :job/not-found, :job-definition/not-found,
   :job-definition/reset-with-jobs, :incident/not-found, :incident/not-resolvable (:incident-type)
   :job/not-deletable, :job/not-timer and those of wf.jobs/execute-now!."
  (:require [next.jdbc :as jdbc]
            [wf.authz.context :as authz]
            [wf.batch :as batch]
            [wf.codec :as codec]
            [wf.jobs :as jobs]
            [wf.schema.event :as ev]
            [wf.service.command :as cmd]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.sql :as sql]))

(defn- query
  [{:keys [ds store]} name params]
  (sql/call (:stmts store) name ds params))

(defn- checked
  "The job, if it exists and the caller may run `permission` on it."
  [{:keys [command]} permission job-id]
  (let [j (or (jobs/job command (:ds command) job-id)
              (throw (ex-info "no such job" {:type :job/not-found :job-id job-id})))]
    (authz/check! permission
                  (if-let [run-id (:run-id j)]
                    (authz/run-ids (:ds command) run-id)
                    (if (:batch-id j)
                      {:batch-id (str (:batch-id j))}
                      {:definition-key (:model_key (query command :job-definition
                                                        {:definition-id (:definition-id j)}))})))
    j))

(defn get-job
  [svc job-id]
  (checked svc :job/read job-id))

(defn- definition-tx!
  "One transaction appending (decide tx) to a definition's stream."
  [{:keys [ds kind store clock ids] :as command} definition-id actor decide]
  (let [stored (events/call-with-commit-lock
                store
                (fn
                  []
                  (jdbc/with-transaction [tx ds]
                    (events/txid! store tx)
                    (jobs/append-definition! command tx definition-id (decide tx)
                                             {:now (clock) :actor actor :op-id (ids)}))))]
    (notify/committed! kind stored)))

(defn- update-start-job!
  [{:keys [ids] :as command} {:keys [job-id definition-id process-step]} {:keys [retries] :as changes}
   actor]
  (definition-tx!
   command definition-id actor
   (fn
     [tx]
     (let [open (jobs/resolutions command tx job-id)]
       (cond-> [(ev/decided :job/updated (assoc changes :job-id job-id) job-id)]
         (and retries (zero? retries) (empty? open))
         (conj (ev/decided :incident/raised
                           {:incident-id (ids) :process-step process-step
                            :kind :failed-job :job-id job-id}
                           job-id))
         (and retries (pos? retries)) (into open))))))

(defn- update-batch-job!
  "Changes of a batch job are events of its batch stream."
  [{:keys [ds kind store clock ids] :as command} {:keys [job-id batch-id]} changes actor]
  (let [stored (events/call-with-commit-lock
                store
                (fn []
                  (jdbc/with-transaction [tx ds]
                    (events/txid! store tx)
                    (let [b (batch/info tx batch-id)
                          retries (:retries changes)
                          open (jobs/resolutions command tx job-id)]
                      (batch/append!
                       command tx batch-id (:period b)
                       (cond-> [(ev/decided :job/updated (assoc changes :job-id job-id) job-id)]
                         (and retries (zero? retries) (empty? open))
                         (conj (ev/decided :incident/raised
                                           {:incident-id (ids) :kind :failed-job :job-id job-id}
                                           job-id))
                         (and retries (pos? retries)) (into open))
                       {:now (clock) :actor actor :op-id (ids)})))))]
    (notify/committed! kind stored)))

(defn- change!
  [{:keys [command]
  :as svc} permission job-id changes {:keys [actor]}]
  (let [j (checked svc permission job-id)]
    (authz/internal
     (if-let [run-id (:run-id j)]
       (cmd/execute! command run-id (cond-> (assoc changes :type :job/update :job-id job-id)
                                      actor (assoc :actor actor)))
       (if (:batch-id j)
         (update-batch-job! command j changes actor)
         (update-start-job! command j changes actor))))
    nil))

(defn set-retries!
  "0 raises an incident; more resolves it."
  [svc job-id retries opts]
  (change! svc :job/set-retries job-id {:retries retries} opts))

(defn set-due-date!
  [svc job-id due opts]
  (change! svc :job/execute job-id {:due due} opts))

(defn set-priority!
  [svc job-id priority opts]
  (change! svc :job/execute job-id {:priority priority} opts))

(defn set-suspended!
  [svc job-id suspended? opts]
  (change! svc :job/suspend job-id {:suspended (boolean suspended?)} opts))

(defn delete-job!
  "Removes a job of a run or start timer; the token that waited for it stays. Batch jobs are
   not deletable (:job/not-deletable)."
  [{:keys [command] :as svc} job-id {:keys [actor]}]
  (let [j (checked svc :job/delete job-id)]
    (when (:batch-id j) (throw (ex-info "batch jobs are deleted with their batch" {:type :job/not-deletable})))
    (authz/internal
     (if-let [run-id (:run-id j)]
       (cmd/execute! command run-id (cond-> {:type :job/delete :job-id job-id} actor (assoc :actor actor)))
       (definition-tx! command (:definition-id j) actor
                       (fn [tx]
                         (into [(ev/decided :job/completed {:job-id job-id :deleted true} job-id)]
                               (jobs/resolutions command tx job-id))))))
    nil))

(defn recalculate-due-date!
  "A new due date of a timer job, from its creation or, unless `creation-based?`, from now.
   Failure: :job/not-timer (:kind), also for a start timer, which has no run."
  [{:keys [command] :as svc} job-id {:keys [actor creation-based?]}]
  (let [j (checked svc :job/execute job-id)]
    (when-not (= "timer" (:kind j))
      (throw (ex-info "not a timer job" {:type :job/not-timer :kind (:kind j)})))
    (when-not (:run-id j)
      (throw (ex-info "start timers are not recalculated" {:type :job/not-timer :kind (:kind j)})))
    (authz/internal
     (cmd/execute! command (:run-id j)
                   (cond-> {:type :job/recalculate :job-id job-id
                            :base (if creation-based? (:created-at j) ((:clock command)))}
                     actor (assoc :actor actor))))
    nil))

(defn execute-now!
  [{:keys [command]
  :as svc} job-id]
  (checked svc :job/execute job-id)
  (jobs/execute-now! command job-id)
  nil)

(defn stacktrace
  "Of the job's last failure, or nil."
  [{:keys [command] :as svc} job-id]
  (checked svc :job/read job-id)
  (when-let [r (query command :job-last-failure {:job-id job-id})]
    (:details (codec/decode-data :job/failed (long (:version r)) (:data r) :json))))


;;; Sets of jobs

(defn- ids-of
  [svc statement params]
  (mapv :job_id (query (:command svc) statement params)))

(defn set-jobs-suspended!
  "Of one instance, job definition or set of process definitions; :run-id,
   :job-definition-id or :definition-ids."
  [svc {:keys [run-id job-definition-id definition-ids]} suspended? opts]
  (doseq [id (cond
               run-id (ids-of svc :jobs-of-run {:run-id run-id})
               job-definition-id (concat (ids-of svc :run-jobs-of-job-definition
                                                 {:job-definition-id job-definition-id})
                                         ;; start timer jobs have no run
                                         (keep (fn [d] (:job_id d))
                                               (query (:command svc) :start-jobs-of-job-definition
                                                      {:job-definition-id job-definition-id})))
               :else (mapcat #(ids-of svc :jobs-of-definition {:definition-id %}) definition-ids))]
    (set-suspended! svc id suspended? opts)))

;;; Job definitions

(defn- job-definition
  [{:keys [command]} job-definition-id]
  (or (query command :job-definition-by-id {:job-definition-id job-definition-id})
      (throw (ex-info "no such job definition"
                      {:type :job-definition/not-found :job-definition-id job-definition-id}))))

(defn job-definition-ids
  "Of one process definition."
  [{:keys [command]} definition-id]
  (mapv :job_definition_id (query command :job-definitions-of-definition
                                  {:definition-id definition-id})))

(defn- update-job-definition!
  [{:keys [command]} {:keys [job_definition_id definition_id]} changes actor]
  (definition-tx! command definition_id actor
                  (fn [_] [(ev/decided :job-definition/updated
                                       (assoc changes :job-definition-id job_definition_id))])))

(defn set-job-definition-suspended!
  "Jobs created afterwards follow; existing ones only with :include-jobs?."
  [svc id suspended? {:keys [include-jobs? actor] :as opts}]
  (let [{k :model_key :as d} (job-definition svc id)
        suspended? (boolean suspended?)]
    (authz/check! :process-definition/suspend {:definition-key k})
    (when include-jobs?
      (authz/check! :job/suspend {:run-id "*" :definition-key k}))
    (update-job-definition! svc d (cond-> {:suspended suspended?}
                                    include-jobs? (assoc :include-jobs true))
                            actor)
    (when include-jobs?
      (authz/internal
       (doseq [j (ids-of svc :run-jobs-of-job-definition {:job-definition-id id})]
         (set-suspended! svc j suspended? opts))))))

(defn set-job-definition-priority!
  "nil clears the override. Like Camunda's REST API, a priority also applies to existing jobs."
  [svc id priority {:keys [include-jobs? actor] :as opts}]
  (let [{k :model_key :as d} (job-definition svc id)]
    (authz/check! :process-definition/update {:definition-key k})
    (when include-jobs?
      (when-not priority
        (throw (ex-info "cannot reset priority including jobs"
                        {:type :job-definition/reset-with-jobs :job-definition-id id})))
      (authz/check! :job/execute {:run-id "*" :definition-key k}))
    (update-job-definition! svc d {:priority priority} actor)
    (when priority
      (authz/internal
       (doseq [j (ids-of svc :run-jobs-of-job-definition {:job-definition-id id})]
         (set-priority! svc j priority opts))))))

(defn set-job-definition-retries!
  "Sets the retries of the failed jobs. An unknown id has none."
  [svc id retries opts]
  (doseq [j (ids-of svc :failed-jobs-of-job-definition {:job-definition-id id})]
    (set-retries! svc j retries opts)))

;;; Incidents

(defn- incident
  [{:keys [command]} permission incident-id]
  (let [{:keys [run_id model_key] :as i}
        (or (query command :open-incident-by-id {:incident-id incident-id})
            (throw (ex-info "no such incident"
                            {:type :incident/not-found :incident-id incident-id})))]
    (authz/check! permission (if run_id
                               (authz/run-ids (:ds command) run_id)
                               {:definition-key model_key}))
    i))

(defn- incident-change!
  "`command-type` on the run, or `event-type` on the definition of a start timer."
  [{:keys [command]} {:keys [run_id definition_id job_id]} command-type event-type data actor]
  (authz/internal
   (if run_id
     (cmd/execute! command run_id (cond-> (assoc data :type command-type)
                                    actor (assoc :actor actor)))
     (definition-tx! command definition_id actor
                     (fn [_] [(ev/decided event-type data job_id)]))))
  nil)

(defn resolve-incident!
  "Failed jobs and external tasks are resolved by giving them retries instead."
  [svc incident-id {:keys [actor]}]
  (let [i (incident svc :incident/resolve incident-id)]
    (when (#{"failedJob" "failedExternalTask"} (:type i))
      (throw (ex-info "incident cannot be resolved"
                      {:type :incident/not-resolvable :incident-type (:type i)})))
    (incident-change! svc i :incident/resolve :incident/resolved
                      (cond-> {:incident-id incident-id} (not (:run_id i)) (assoc :reason :resolved))
                      actor)))

(defn annotate-incident!
  "A nil annotation clears it."
  [svc incident-id annotation {:keys [actor]}]
  (incident-change! svc (incident svc :incident/annotate incident-id)
                    :incident/annotate :incident/annotated
                    {:incident-id incident-id :annotation annotation} actor))
