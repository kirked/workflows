;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.jobs
  "Job executor (DESIGN 3.1, 8.3): claims due async and timer jobs under a timed lock, runs each
   as a command in one transaction, and records failures with the element's retry cycle.

   A job's result commits only while its lock is still ours and unexpired: the job row is locked
   inside the command's transaction and the expiry is checked again before commit. A node that
   dies leaves a lock that runs out; its open transaction rolls back.

   Start timer jobs have no run: their events go on the definition stream."
  (:require [charred.api :as c]
            [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [wf.audit.chain :as chain]
            [wf.authz.context :as authz]
            [wf.batch :as batch]
            [wf.engine.expr :as expr]
            [wf.engine.timer :as timer]
            [wf.job-definition :as jobdef]
            [wf.schema.event :as ev]
            [wf.service.command :as cmd]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.sql :as sql]
            [wf.store.transient :as transient]
            [wf.telemetry :as telemetry])
  (:import (java.io PrintWriter StringWriter)
           (java.net InetAddress)
           (java.sql Timestamp)
           (java.time Duration Instant LocalDate OffsetDateTime ZoneOffset)
           (java.time.temporal ChronoUnit)
           (java.util.concurrent ExecutorService Executors Semaphore TimeUnit)))

;; definition streams live in one fixed period
(def ^:private base-period (LocalDate/of 1970 1 1))

(def default-lock-ms 300000)
(def default-poll-ms 2000)

(defn- failure
  [type msg data]
  (ex-info msg (assoc data :type type)))

(defn- odt
  [^Instant t]
  (some-> t (.atOffset ZoneOffset/UTC)))

(defn ->instant
  [t]
  (cond (instance? Timestamp t) (.toInstant ^Timestamp t)
        (instance? OffsetDateTime t) (.toInstant ^OffsetDateTime t)
        :else t))

(defn- now
  ^Instant [{:keys [clock]}]
  (.truncatedTo ^Instant (clock) ChronoUnit/MICROS))

(defn- query
  [{:keys [store]} db name params]
  (sql/call (:stmts store) name db params))

(defn- in-tx
  "(f tx) in one transaction of the command service."
  [{:keys [ds store]} f]
  (events/call-with-commit-lock
   store
   (fn [] (jdbc/with-transaction [tx ds]
            (events/txid! store tx)
            (f tx)))))

(defn job
  "The job's row (kebab keys, Instants), or nil."
  ([svc db job-id] (job svc db job-id :job-by-id))
  ([svc db job-id statement]
   (when-let [r (query svc db statement {:job-id job-id})]
     {:job-id (:job_id r) :kind (:kind r) :definition-id (:definition_id r) :run-id (:run_id r)
      :root-id (:root_id r) :step-id (:step_id r) :process-step (:process_step_id r)
      :topic (:topic r) :priority (:priority r) :retries (:retries r)
      :due-at (->instant (:due_at r)) :exclusive? (:exclusive r) :suspended? (:suspended r)
      :lock-owner (:lock_owner r) :lock-until (->instant (:lock_until r))
      :error-message (:error_message r) :created-at (->instant (:created_at r))
      :batch-id (:batch_id r) :payload (:payload r)})))

(defn- repeat-of
  [j]
  (some-> (:payload j) c/read-json (get "repeat")))

(defn append-definition!
  "Chains decided events onto a definition stream and projects them, within `tx`."
  [{:keys [store kind project!]} tx definition-id decided {:keys [now actor op-id]}]
  (when (seq decided)
    (let [prior (events/stream-events store tx base-period definition-id)
          stored (loop [[d & more] decided
                        prev (peek prior)
                        out []]
                   (if-not d
                     out
                     (let [e (chain/chain-event
                              (:hash prev)
                              (assoc d :stream/kind :definition :stream/id definition-id
                                     :seq (inc (or (:seq prev) 0)) :op-id op-id :actor actor
                                     :at now :recorded-at now :tenant-id nil :root-id nil))
                           e (events/insert-event! store tx base-period e)]
                       (recur more e (conj out e)))))]
      (project! tx {:run-id nil :root-id nil :events stored})
      (notify/in-tx! kind tx stored)
      stored)))

(defn resolutions
  "Events resolving the open incidents of a job without a run."
  [svc tx job-id]
  (vec (for [r (query svc tx :job-incidents {:job-id job-id})]
         (ev/decided :incident/resolved {:incident-id (:incident_id r) :reason :resolved}
                     job-id))))

;;; Claiming

(defn- claim!
  "Locks up to n due jobs for `owner`; returns their ids."
  [{:keys [command owner lock-ms]} n]
  (in-tx
   command
   (fn [tx]
     (let [t (now command)
           until (.plusMillis t lock-ms)]
       (loop [[r & more] (query command tx :job-candidates {:now (odt t) :limit (* 4 n)})
              roots #{}
              out []]
         (if (or (nil? r) (= n (count out)))
           out
           (let [root (when (:exclusive r) (:root_id r))]
             (if (and root
                      (or (roots root)
                          (not (query command tx :job-claim-root {:root-id root}))
                          (query command tx :job-exclusive-busy {:root-id root :now (odt t)})))
               (recur more roots out)
               (do (query command tx :job-lock {:job-id (:job_id r) :owner owner :until (odt until)})
                   (when (telemetry/enabled?)
                     (telemetry/record! "wf.job.acquisition.lag"
                                        (max 0 (.toMillis (Duration/between (->instant (or (:due_at r) (:created_at r))) t)))
                                        {:kind (:kind r)}))
                   (recur more (cond-> roots root (conj root)) (conj out (:job_id r))))))))))))

(defn- unlock!
  [{:keys [command owner]} job-id]
  (in-tx command #(query command % :job-unlock {:job-id job-id :owner owner})))

;;; Running

(defn- own!
  "Locks the job row and checks it is still ours to run; returns it."
  [{:keys [command owner]} tx job-id {:keys [manual?]}]
  (let [j (job command tx job-id :job-for-update)
        t (now command)]
    (when-not (and j
                   (= owner (:lock-owner j))
                   (.isBefore t (:lock-until j))
                   (or manual?
                       (and (not (:suspended? j))
                            (or (nil? (:due-at j)) (not (.isAfter ^Instant (:due-at j) t))))))
      (throw (failure :job/lost "job is no longer ours" {:job-id job-id})))
    j))

(defn- check-expiry!
  [{:keys [command]} j]
  (when-not (.isBefore (now command) (:lock-until j))
    (throw (failure :job/lost "lock expired before commit" {:job-id (:job-id j)}))))

(defn- check-incidents!
  "A job whose step fails to evaluate rolls back and is retried, rather than leaving a token."
  [result]
  (when-let [e (first (filter #(and (= :incident/raised (:type %)) (= :expression (:kind (:data %))))
                              (concat (:events result) (:called-events result))))]
    (throw (ex-info (str (:message (:data e))) {:type :job/expression}))))

(defn- fire-run-job!
  [{:keys [command] :as ex} j opts]
  (let [owned (volatile! nil)
        run (fn [invoked]
              (cmd/execute! command (:run-id j)
                            {:type (if (= "timer" (:kind j)) :timer/fire :job/execute) :job-id (:job-id j)}
                            {:before (fn [tx] (vreset! owned (own! ex tx (:job-id j) opts)))
                             :invoked invoked
                             :before-commit (fn [_ result]
                                              (check-incidents! result)
                                              (check-expiry! ex @owned))}))]
    (try (run nil)
         (catch clojure.lang.ExceptionInfo e
           (let [{:keys [type invoked at] f :run} (ex-data e)]
             (if (= :command/detached type)
               ;; the transaction has rolled back; run the handler without one, then record
               (run (assoc-in invoked at (f)))
               (throw e)))))))

(defn- retry-cycle
  "The evaluated cycle of a start event, or nil."
  [{:keys [load-model]} tx {:keys [definition-id process-step]} t]
  (try (when-let [x (get-in (load-model tx definition-id) [:elements process-step :retry-cycle])]
         (str (expr/evaluate x {:vars {} :now t})))
       (catch clojure.lang.ExceptionInfo _ nil)))

(defn- fire-start-job!
  "Starts a run from a timer start event, consuming the job and arming the next cycle."
  [{:keys [command] :as ex} {:keys [job-id definition-id] :as j} opts]
  (let [owned (volatile! nil)]
    (cmd/execute!
     command nil
     {:type :run/start :definition-id definition-id :start-element (:process-step j)}
     {:before (fn [tx]
                (let [o (own! ex tx job-id opts)]
                  (when (and (not (:manual? opts))
                             (:suspended (query command tx :job-definition
                                                {:definition-id definition-id})))
                    (throw (failure :job/lost "definition is suspended" {:job-id job-id})))
                  (vreset! owned o)))
      :before-commit
      (fn [tx result]
        (check-incidents! result)
        (let [t (now command)
              repeat (repeat-of @owned)
              {:keys [due] :as next} (when repeat (timer/arm :cycle repeat t {:after? true}))
              id ((:ids command))
              jd (jobdef/id definition-id (:process-step j) "timer")
              o (get (jobdef/overrides tx definition-id) jd)]
          (append-definition!
           command tx definition-id
           (cond-> (conj (resolutions command tx job-id)
                         (ev/decided :job/completed {:job-id job-id} job-id))
             due (conj (ev/decided :job/created
                                   (cond-> {:job-id id :process-step (:process-step j) :kind :timer
                                            :due due :retries (timer/initial-retries (retry-cycle command tx j t))
                                            :priority (or (:priority o) (:priority j))
                                            :exclusive (:exclusive? j)}
                                     (:suspended o) (assoc :suspended true)
                                     (:repeat next) (assoc :repeat (:repeat next)))
                                   id)))
           {:now t :actor nil :op-id (:op-id result)}))
        (check-expiry! ex @owned))})))

(defn- fire-batch-job!
  "Runs a batch job: seeding, one execution job's items (all in this transaction, so they commit
   or roll back together), or monitoring. Needs :batch-runner in the command service."
  [{:keys [command] :as ex} {:keys [job-id batch-id]} opts]
  (in-tx
   command
   (fn [tx]
     (let [j (own! ex tx job-id opts)
           b (or (batch/info tx batch-id)
                 (throw (failure :job/lost "batch is gone" {:job-id job-id})))
           t (now command)
           role (batch/role (:payload j))
           append! (fn [decided]
                     (batch/append! command tx batch-id (:period b) decided
                                    {:now t :actor nil :op-id ((:ids command))}))]
       (case role
         "seed" (append! (batch/seed command tx b job-id))
         "monitor" (append! (batch/monitor command tx b job-id t))
         "execute"
         (let [run! (or (:batch-runner command)
                        (throw (failure :batch/no-runner "no batch runner" {:batch-id batch-id})))
               items (batch/job-items (:payload j))]
           (run! command tx b items)
           (append! [(batch/executed batch-id job-id (count items))])))
       (check-expiry! ex j)
       (query command tx :job-unlock {:job-id job-id :owner (:owner ex)})))))

(defn- stacktrace
  [^Throwable t]
  (let [w (StringWriter.)]
    (.printStackTrace t (PrintWriter. w true))
    (let [s (str w)]
      (subs s 0 (min 16000 (count s))))))

(defn- record-start-failure!
  [{:keys [command owner]} {:keys [job-id definition-id]} message details]
  (in-tx
   command
   (fn [tx]
     (let [j (job command tx job-id :job-for-update)
           t (now command)]
       (when (= owner (:lock-owner j))
         (let [{:keys [retries due]} (timer/retry-plan (retry-cycle command tx j t) (:retries j)
                                                       (nil? (:error-message j)) t)]
           (append-definition!
            command tx definition-id
            (cond-> [(ev/decided :job/failed
                                 (cond-> {:job-id job-id :retries retries :message message
                                          :details details}
                                   (and due (pos? retries)) (assoc :retry-at due))
                                 job-id)]
              (and (zero? retries) (empty? (query command tx :job-incidents {:job-id job-id})))
              (conj (ev/decided :incident/raised
                                {:incident-id ((:ids command)) :process-step (:process-step j)
                                 :kind :failed-job :job-id job-id :message message}
                                job-id)))
            {:now t :actor nil :op-id ((:ids command))})
           (query command tx :job-unlock {:job-id job-id :owner owner})))))))

(defn- record-batch-failure!
  [{:keys [command owner]} {:keys [job-id batch-id] :as j} message details]
  (in-tx
   command
   (fn [tx]
     (let [cur (job command tx job-id :job-for-update)
           b (batch/info tx batch-id)]
       (when (and b (= owner (:lock-owner cur)))
         (batch/append! command tx batch-id (:period b)
                        (batch/failure command j batch-id message details
                                       (boolean (seq (query command tx :job-incidents {:job-id job-id}))))
                        {:now (now command) :actor nil :op-id ((:ids command))})
         (query command tx :job-unlock {:job-id job-id :owner owner}))))))

(defn- record-failure!
  [{:keys [command owner] :as ex} {:keys [job-id run-id batch-id] :as j} ^Throwable t]
  (let [message (or (not-empty (ex-message t)) (.getName (class t)))
        details (stacktrace t)]
    (cond
      batch-id (record-batch-failure! ex j message details)
      (not run-id)
      (record-start-failure! ex j message details)
      :else
      (cmd/execute!
       command run-id
       {:type :job/fail :job-id job-id :message message :details details
        :retries (:retries j) :first? (nil? (:error-message j))}
       {:before (fn [tx]
                  (when-not (= owner (:lock-owner (job command tx job-id :job-for-update)))
                    (throw (failure :job/lost "job is no longer ours" {:job-id job-id}))))
        :before-commit (fn [tx _]
                         (query command tx :job-unlock {:job-id job-id :owner owner}))}))))

(def ^:private moot
  #{:job/lost :command/not-found :command/run-ended :engine/suspended})

(defn- run-job!
  "Runs a job locked by us. Returns :done, :skipped (nothing to do now) or :failed; with :manual?
   in opts a failure is rethrown once recorded, after :recorded has seen it."
  [{:keys [command running? dead?] :as ex} job-id opts]
  (try
    (if-let [j (job command (:ds command) job-id)]
      (try
        (cond
          (:batch-id j) (fire-batch-job! ex j opts)
          (:run-id j) (fire-run-job! ex j opts)
          :else (fire-start-job! ex j opts))
        :done
        (catch Throwable t
          (cond
            (some-> dead? deref) :skipped
            (or (moot (:type (ex-data t))) (transient/error? t) (not @running?))
            (do (mu/log ::job-skipped :job-id job-id :exception t)
                (unlock! ex job-id)
                (if (:manual? opts) (throw t) :skipped))
            :else
            (do (mu/log ::job-failed :job-id job-id :exception t)
                (record-failure! ex j t)
                (when-let [f (:recorded opts)]
                  (f t))
                (if (:manual? opts) (throw t) :failed)))))
      :skipped)
    (catch Throwable t
      (if (:manual? opts)
        (throw t)
        ;; the lock runs out and the job is claimed again
        (do (mu/log ::job-abandoned :job-id job-id :exception t)
            :skipped)))))

(defn- new-owner
  []
  (str (try (.getHostName (InetAddress/getLocalHost)) (catch Exception _ "node"))
       "/" (random-uuid)))

(defn execute-now!
  "Runs one job in the calling thread, due or not, suspended or not. Throws what the job threw
   (after recording the failure), or :job/locked while an executor holds it. recorded, when
   given, gets a recorded failure first and may throw instead."
  [command job-id & [recorded]]
  (let [ex {:command command :owner (new-owner) :running? (atom true)}]
    (in-tx command
           (fn [tx]
             (let [j (or (job command tx job-id :job-for-update)
                         (throw (failure :job/not-found "no such job" {:job-id job-id})))
                   t (now command)]
               (when-not (#{"async" "timer" "batch"} (:kind j))
                 (throw (failure :job/not-executable "not an engine job" {:job-id job-id})))
               (when (some-> ^Instant (:lock-until j) (.isAfter t))
                 (throw (failure :job/locked "job is being executed" {:job-id job-id})))
               (query command tx :job-lock {:job-id job-id :owner (:owner ex)
                                            :until (odt (.plusMillis t default-lock-ms))}))))
    (authz/internal (run-job! ex job-id {:manual? true :recorded recorded}))))

;;; The executor

(defn- signal!
  [^Semaphore wake]
  (when (zero? (.availablePermits wake))
    (.release wake)))

(defn- acquire-loop
  [{:keys [running? ^Semaphore wake ^Semaphore slots ^ExecutorService pool
           poll-ms] :as ex}]
  (while @running?
    (try
      (let [free (.availablePermits slots)
            ids (if (pos? free) (claim! ex free) [])]
        (doseq [id ids]
          (.acquire slots)
          (.execute pool
                    (bound-fn []
                      (let [outcome (volatile! nil)]
                        (try (vreset! outcome (authz/internal (run-job! ex id nil)))
                             (finally
                               (.release slots)
                               (when (not= :skipped @outcome) (signal! wake))))))))
        (when (or (zero? free) (< (count ids) free))
          (.tryAcquire wake (long poll-ms) TimeUnit/MILLISECONDS)
          (.drainPermits wake)))
      (catch InterruptedException _)
      (catch Throwable t
        (when @running?
          (mu/log ::claim-failed :exception t)
          (try (Thread/sleep (long poll-ms)) (catch InterruptedException _)))))))

(defn start!
  "Starts an executor over a command service. opts: :concurrency (jobs at once), :lock-ms,
   :poll-ms, :listen (the :db/* config, for notifications). Returns the executor."
  [command {:keys [concurrency lock-ms poll-ms listen]}]
  (let [ex {:command command
            :owner (new-owner)
            :lock-ms (or lock-ms default-lock-ms)
            :poll-ms (or poll-ms default-poll-ms)
            :running? (atom true)
            :dead? (atom false)
            :wake (Semaphore. 0)
            :slots (Semaphore. (max 1 (or concurrency 4)))
            :pool (Executors/newVirtualThreadPerTaskExecutor)}
        unlisten (if listen
                   (notify/listen! listen #(signal! (:wake ex)))
                   (fn []))
        loop-thread (doto (Thread. ^Runnable (bound-fn* #(acquire-loop ex)) "wf-job-acquisition")
                      (.start))]
    (assoc ex :thread loop-thread :unlisten unlisten)))

(defn- halt!
  [{:keys [running? wake unlisten ^Thread thread]}]
  (reset! running? false)
  (signal! wake)
  (unlisten)
  (.join thread 10000))

(defn stop!
  "Stops claiming, waits for running jobs (:timeout-ms, default 30 s), then releases our locks."
  ([ex] (stop! ex nil))
  ([{:keys [command owner ^ExecutorService pool] :as ex} {:keys [timeout-ms]}]
   (halt! ex)
   (.shutdown pool)
   (when-not (.awaitTermination pool (long (or timeout-ms 30000)) TimeUnit/MILLISECONDS)
     (.shutdownNow pool)
     (.awaitTermination pool 5 TimeUnit/SECONDS))
   (try (in-tx command #(query command % :job-release {:owner owner}))
        (catch Throwable t
          (mu/log ::release-failed :exception t)))
   nil))

(defn kill!
  "Abandons the executor as a crash would: locks stay until they expire. For tests."
  [{:keys [dead? ^ExecutorService pool] :as ex}]
  (reset! dead? true)
  (halt! ex)
  (.shutdownNow pool)
  nil)
