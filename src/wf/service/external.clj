;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.external
  "External tasks (DESIGN 8.2), for both HTTP APIs. `svc` is (service command poller); opts:
   :actor. Refusals are ex-info {:type :external/refused :status :error :code} carrying Camunda's
   status, exception name and message.

   A waiting fetch sleeps until a job notification, the next lock expiry or the poll interval; a
   claim locks each row with SKIP LOCKED and rechecks it, so claimers never wait on each other."
  (:require [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [wf.authz.context :as authz]
            [wf.codec :as codec]
            [wf.engine.expr :as expr]
            [wf.jobs :as jobs]
            [wf.service.command :as cmd]
            [wf.service.instance :as instance]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.sql :as sql])
  (:import (java.time Duration Instant ZoneOffset)
           (java.util.concurrent Semaphore TimeUnit)))

(def max-wait-ms 1800000)
(def default-poll-ms 2000)

(def ^:private slice-ms 250)

;;; Waiting requests

(defn poller
  "Wakes waiting fetches. :listen is the config of wf.store.notify/listen!; without it they only
   poll. Stop with `close!`."
  [& {:keys [listen poll-ms] :or {poll-ms default-poll-ms}}]
  (let [waiters (atom #{})
        wake! #(run! (fn [^Semaphore s] (.release s)) @waiters)]
    {:waiters waiters
     :closed (atom false)
     :poll-ms poll-ms
     :wake! wake!
     :stop (if listen (notify/listen! listen wake!) (fn []))}))

(defn close!
  "Answers every waiting request with no tasks, now and from then on."
  [{:keys [closed wake! stop]}]
  (reset! closed true)
  (wake!)
  (stop))

(defn service
  [command poller]
  {:command command :poller poller})

;;; Common

(defn- refuse
  ([status error message] (refuse status error message 0))
  ([status error message code]
   (throw (ex-info message {:type :external/refused :status status :error error :code code}))))

(defn- now
  ^Instant [{{:keys [clock]} :command}]
  (clock))

(defn- odt
  [^Instant t]
  (.atOffset t ZoneOffset/UTC))

(defn- query
  [{{:keys [store]} :command} db name params]
  (sql/call (:stmts store) name db params))

(defn- in-tx
  [{{:keys [ds store]} :command} f]
  (events/call-with-commit-lock
   store
   (fn [] (jdbc/with-transaction [tx ds]
            (events/txid! store tx)
            (f tx)))))

(defn- worker!
  [worker-id]
  (when-not worker-id (refuse 500 "NullValueException" "workerId is null")))

(defn- unknown
  [id]
  (str "External task with id " id " does not exist"))

(defn- task
  "The external task's job, or 404."
  ([svc db id] (task svc db id :job-by-id))
  ([{:keys [command] :as svc} db id statement]
   (let [j (when (uuid? id) (jobs/job command db id statement))]
     (if (= "external" (:kind j))
       j
       (refuse 404 "RestException" (unknown id))))))

(defn- ids-of
  [{{:keys [ds]} :command} j]
  (authz/run-ids ds (:run-id j)))

(defn- run-row
  [svc db run-id]
  (query svc db :external-state {:run-id run-id}))

(defn- suspended!
  [{{:keys [ds]} :command :as svc} j]
  (when (or (:suspended? j) (= "suspended" (:status (run-row svc ds (:run-id j)))))
    (refuse 400 "RestException" (str "ENGINE-03043 ExternalTask with id '" (:job-id j) "' is suspended."))))

(defn- wake!
  "For changes that store no event."
  [{{:keys [kind ds]} :command}]
  (let [change [{:type :job/updated}]]
    (notify/in-tx! kind ds change)
    (notify/committed! kind change)))

;;; Fetch and lock

(defn- variables
  "Typed values visible at the task's step, or only its own when local?; `wanted` nil means all."
  [svc db {:keys [run_id step_id]} local? wanted]
  (let [state (some-> (:state (run-row svc db run_id)) (codec/decode-state :json))
        own (when step_id (get-in state [:scopes step_id]))
        chain (if local?
                [step_id]
                (->> (iterate #(get-in state [:scopes % :parent])
                              (if own step_id (get-in state [:tokens step_id :scope] run_id)))
                     (take-while some?)))
        by-scope (group-by :scope_id (query svc db :external-variables {:run-id run_id}))
        wanted (some-> wanted set)]
    (into {}
          (comp (mapcat by-scope)
                (filter #(or (nil? wanted) (wanted (:name %))))
                (map (fn [r] [(:name r) (instance/row->value {:type (:type r)
                                                              :text-value (:text_value r)
                                                              :num-value (:num_value r)
                                                              :meta (:meta r)
                                                              :file-id (:file_id r)})])))
          (reverse (distinct (conj (vec chain) (when-not local? run_id)))))))

(defn- same?
  [a b]
  (if (and (number? a) (number? b)) (== a b) (= a b)))

(defn- matches?
  [svc db {:keys [business-key definition-id definition-ids definition-key definition-keys
                  version-tag tenant-ids process-variables]} r]
  (and (or (nil? business-key) (= business-key (:business_key r)))
       (or (nil? definition-id) (= definition-id (str (:definition_id r))))
       (or (nil? definition-ids) (some #{(str (:definition_id r))} definition-ids))
       (or (nil? definition-key) (= definition-key (:model_key r)))
       (or (nil? definition-keys) (some #{(:model_key r)} definition-keys))
       (or (nil? version-tag) (= version-tag (:version_tag r)))
       (empty? tenant-ids)
       (or (empty? process-variables)
           (let [vs (variables svc db (assoc r :step_id nil) false (keys process-variables))]
             (every? (fn [[n v]] (and (vs n) (same? v (expr/value->plain (vs n)))))
                     process-variables)))))

(defn- last-details
  [svc db job-id]
  (some (fn [r] (:details (codec/decode-data :job/failed (long (:version r)) (:data r) :json)))
        (query svc db :external-failures {:job-id job-id})))

(defn- claimed
  "What a worker gets for a locked row."
  [{:keys [command] :as svc} tx {:keys [variable-names local? extension-properties?]} worker-id until r]
  {:job-id (:job_id r)
   :topic (:topic r)
   :worker-id worker-id
   :lock-until until
   :run-id (:run_id r)
   :step-id (:step_id r)
   :process-step (:process_step_id r)
   :definition-id (:definition_id r)
   :definition-key (:model_key r)
   :definition-version (:version r)
   :version-tag (:version_tag r)
   :business-key (:business_key r)
   :priority (:priority r)
   :retries (:retries r)
   :error-message (:error_message r)
   ;; fail-job always sets failed_process_step_id, so a job without it has no failure event
   :error-details (when (or (:failed_process_step_id r) (nil? (:process_step_id r)))
                    (last-details svc tx (:job_id r)))
   :created-at (jobs/->instant (:created_at r))
   :variables (variables svc tx r local? variable-names)
   :extension-properties (if extension-properties?
                           (get-in ((:load-model command) tx (:definition_id r))
                                   [:elements (:process_step_id r) :properties]
                                   {})
                           {})})

(defn- claim!
  [svc {:keys [worker-id max-tasks use-priority? newest?]} topics]
  (when (and (pos? max-tasks) (seq topics))
    (in-tx
     svc
     (fn [tx]
       (let [t (now svc)
             size (max 100 (* 2 max-tasks))]
         (loop [offset 0 out []]
           (let [rows (query svc tx :external-candidates
                             {:topics (vec (keys topics)) :now (odt t) :limit size :offset offset
                              :use-priority (if use-priority? 1 0) :newest (if newest? 1 0)})
                 out' (reduce
                       (fn [acc r]
                         (let [topic (topics (:topic r))
                               ids {:run-id (str (:run_id r)) :definition-key (:model_key r)}]
                           (cond
                             (= max-tasks (count acc)) (reduced acc)
                             (and (authz/permitted? :external-task/fetch-and-lock ids)
                                  (matches? svc tx topic r)
                                  (query svc tx :external-claim {:job-id (:job_id r) :now (odt t)}))
                             (let [until (.plusMillis t (:lock-ms topic))]
                               (query svc tx :external-set-lock
                                      {:job-id (:job_id r) :owner worker-id :until (odt until)})
                               (conj acc (claimed svc tx topic worker-id until r)))
                             :else acc)))
                       out rows)]
             (if (or (= max-tasks (count out')) (< (count rows) size))
               out'
               ;; rows just locked no longer match, which shifts the offset
               (recur (+ offset (- size (- (count out') (count out)))) out')))))))))

(defn- set-lock!
  [svc tx id owner ^Instant until]
  (query svc tx :external-set-lock {:job-id id :owner owner :until (some-> until odt)}))

(defn- release!
  "Gives back claims whose requester left before they could be delivered."
  [svc worker-id tasks]
  (try (in-tx svc (fn [tx]
                    (doseq [{:keys [job-id]} tasks
                            :when (= worker-id (:lock-owner (task svc tx job-id :job-for-update)))]
                      (set-lock! svc tx job-id nil nil))))
       (wake! svc)
       (catch Exception e
         (mu/log ::release-failed :mulog/level :warn :worker-id worker-id :exception e))))

(defn- next-unlock-ms
  [{{:keys [ds]} :command :as svc} topics]
  (when (seq topics)
    (let [t (now svc)]
      (when-let [u (jobs/->instant
                    (:lock_until (query svc ds :external-next-unlock
                                        {:topics (vec (keys topics)) :now (odt t)})))]
        (inc (.toMillis (Duration/between t u)))))))

(defn- sleep!
  "Until woken, `ms` pass, the poller closes or the client leaves."
  [{:keys [closed]} ^Semaphore wake ms gone?]
  (let [end (+ (System/nanoTime) (.toNanos TimeUnit/MILLISECONDS ms))]
    (loop []
      (let [left (.toMillis TimeUnit/NANOSECONDS (- end (System/nanoTime)))]
        (when (and (pos? left) (not @closed) (not (gone?))
                   (not (.tryAcquire wake (min left slice-ms) TimeUnit/MILLISECONDS)))
          (recur))))))

(defn- check-request!
  [{:keys [worker-id max-tasks wait-ms topics]}]
  (worker! worker-id)
  (when (neg? max-tasks)
    (refuse 500 "ProcessEngineException" "maxResults is not greater than or equal to 0"))
  (when (and wait-ms (> wait-ms max-wait-ms))
    (refuse 400 "InvalidRequestException"
            (str "The asynchronous response timeout cannot be set to a value greater than "
                 max-wait-ms " milliseconds")
            nil))
  (doseq [{:keys [topic lock-ms]} topics]
    (when-not topic (refuse 500 "NullValueException" "topicName is null"))
    (when-not (and lock-ms (pos? lock-ms))
      (refuse 500 "ProcessEngineException" "lockTime is not greater than 0"))))

(defn fetch-and-lock
  "Locks up to :max-tasks tasks for :worker-id, waiting up to :wait-ms for the first.
   request: {:worker-id :max-tasks :use-priority? :newest? :wait-ms :topics [topic]}
   topic: {:topic :lock-ms :variable-names :local? :extension-properties? :business-key
           :definition-id :definition-ids :definition-key :definition-keys :version-tag
           :tenant-ids :process-variables {name plain}}
   :client-gone? (fn [] bool) stops a wait, keeps a claim from being made, and gives back a claim
   made as the client left."
  [{:keys [poller] :as svc} {:keys [wait-ms] :as request} {:keys [client-gone?]}]
  (let [request (update request :max-tasks #(or % 0))
        _ (check-request! request)
        {:keys [waiters closed poll-ms]} poller
        topics (into {} (map (juxt :topic identity)) (:topics request))
        gone? (or client-gone? (constantly false))
        deadline (+ (System/nanoTime) (.toNanos TimeUnit/MILLISECONDS (max 0 (or wait-ms 0))))
        wake (Semaphore. 0)]
    (swap! waiters conj wake)
    (try
      (loop []
        (.drainPermits wake)
        (if (or @closed (gone?))
          []
          (let [tasks (claim! svc request topics)
                left (.toMillis TimeUnit/NANOSECONDS (- deadline (System/nanoTime)))]
            (cond
              (and (seq tasks) (gone?))
              (do (release! svc (:worker-id request) tasks) [])

              (or (seq tasks) (not (pos? left)))
              (vec tasks)

              :else
              (do (sleep! poller wake (min left poll-ms (or (next-unlock-ms svc topics) poll-ms)) gone?)
                  (recur))))))
      (finally (swap! waiters disj wake)))))

;;; Finishing a task

(defn- owned!
  "Locks the job row and checks that `worker-id` holds it."
  [svc tx id worker-id refusal]
  (let [j (task svc tx id :job-for-update)]
    (when-not (= worker-id (:lock-owner j))
      (refuse 400 "RestException" (refusal j)))
    j))

(defn- held-by
  [j]
  (str " It is locked by worker '" (or (:lock-owner j) "null") "'."))

(defn- step-command!
  "Runs a :step/* command on the task for the worker that holds it."
  [{:keys [command] :as svc} id worker-id permission refusal step {:keys [actor]} before-commit]
  (worker! worker-id)
  (let [j (task svc (:ds command) id)]
    (suspended! svc j)
    (authz/check! permission (ids-of svc j))
    (try
      (authz/internal
       (cmd/execute! command (:run-id j)
                     (cond-> (assoc step :step-id (:step-id j))
                       actor (assoc :actor actor))
                     {:before (fn [tx] (owned! svc tx id worker-id refusal))
                      :before-commit (fn [tx _] (when before-commit (before-commit tx)))}))
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (cond
            (#{:command/run-ended :engine/no-such-step} (:type d))
            (refuse 404 "RestException" (unknown id))
            (::expr/error d) (refuse 500 "ProcessEngineException" (ex-message e))
            :else (throw e)))))
    nil))

(defn complete!
  "variables are written where they are visible, local-variables on the task's step."
  [svc id {:keys [worker-id variables local-variables]} opts]
  (step-command! svc id worker-id :external-task/complete
                 #(str "External Task " id " cannot be completed by worker '" worker-id "'." (held-by %))
                 {:type :step/complete :variables (or variables {})
                  :local-variables (or local-variables {})}
                 opts nil))

(defn bpmn-error!
  [svc id {:keys [worker-id error-code error-message variables]} opts]
  (worker! worker-id)
  (when-not error-code (refuse 500 "NullValueException" "errorCode is null"))
  (step-command! svc id worker-id :external-task/fail
                 #(str "Bpmn error of External Task " id " cannot be reported by worker '" worker-id "'."
                       (held-by %))
                 {:type :step/bpmn-error :error-code error-code :error-message error-message
                  :variables (or variables {})}
                 opts nil))

(defn fail!
  "The task stays with the worker until retry-timeout-ms has passed; no retries raises an incident."
  [svc id {:keys [worker-id error-message error-details retries retry-timeout-ms variables local-variables]}
   opts]
  (worker! worker-id)
  (let [retries (or retries 0)
        timeout (or retry-timeout-ms 0)]
    (when (neg? retries)
      (refuse 500 "ProcessEngineException" "retries is not greater than or equal to 0"))
    (when (neg? timeout)
      (refuse 500 "ProcessEngineException" "retryDuration is not greater than or equal to 0"))
    (step-command! svc id worker-id :external-task/fail
                   #(str "Failure of External Task " id " cannot be reported by worker '" worker-id "'."
                         (held-by %))
                   (cond-> {:type :step/fail :worker-id worker-id :retries retries
                            :retry-timeout-ms timeout :variables (or variables {})
                            :local-variables (or local-variables {})}
                     error-message (assoc :message error-message)
                     error-details (assoc :details error-details))
                   opts
                   (fn [tx]
                     (query svc tx :external-failed
                            {:job-id id :until (odt (.plusMillis (now svc) timeout))})))))

;;; Locks

(defn- allowed-task
  "The task, after checking `permission`."
  [{:keys [command] :as svc} id permission]
  (let [j (task svc (:ds command) id)]
    (authz/check! permission (ids-of svc j))
    j))

(defn lock!
  [svc id {:keys [worker-id lock-ms]}]
  (worker! worker-id)
  (when-not (and lock-ms (pos? lock-ms))
    (refuse 400 "RestException" "lockDuration is not greater than 0"))
  (suspended! svc (allowed-task svc id :external-task/lock))
  (in-tx svc
         (fn [tx]
           (let [j (task svc tx id :job-for-update)
                 t (now svc)]
             (when (and (:lock-until j) (.isAfter ^Instant (:lock-until j) t)
                        (not= worker-id (:lock-owner j)))
               (refuse 400 "RestException"
                       (str "External Task " id " cannot be locked by worker '" worker-id "'." (held-by j))))
             (set-lock! svc tx id worker-id (.plusMillis t lock-ms)))))
  nil)

(defn extend-lock!
  [svc id {:keys [worker-id lock-ms]}]
  (worker! worker-id)
  (when-not (and lock-ms (pos? lock-ms))
    (refuse 400 "RestException" "lockTime is not greater than 0"))
  (suspended! svc (allowed-task svc id :external-task/lock))
  (in-tx svc
         (fn [tx]
           (let [j (owned! svc tx id worker-id
                           ;; the doubled quote is Camunda's
                           #(str "The lock of the External Task " id " cannot be extended by worker '"
                                 worker-id "''." (held-by %)))
                 t (now svc)
                 ^Instant until (:lock-until j)]
             (when-not (and until (.isAfter until t))
               (refuse 400 "RestException"
                       (str "Cannot extend a lock that expired: lockExpirationTime is not greater than "
                            "or equal to " (.toEpochMilli t))))
             (set-lock! svc tx id worker-id (.plusMillis t lock-ms)))))
  nil)

(defn unlock!
  [svc id]
  (allowed-task svc id :external-task/lock)
  (in-tx svc (fn [tx]
               (task svc tx id :job-for-update)
               (set-lock! svc tx id nil nil)))
  (wake! svc)
  nil)

;;; Retries, priority, error details

(defn- update-job!
  [{:keys [command]} j changes {:keys [actor]}]
  (authz/internal
   (cmd/execute! command (:run-id j)
                 (cond-> (assoc changes :type :job/update :job-id (:job-id j))
                   actor (assoc :actor actor)))))

(defn set-retries!
  "All of `ids`, checked before any is changed; 0 raises an incident, more resolves it."
  [{:keys [command] :as svc} ids retries opts]
  (when-not retries
    (refuse 400 "InvalidRequestException" "The number of retries cannot be null." nil))
  (when (neg? retries)
    (refuse 400 "BadUserRequestException"
            "The number of retries cannot be negative: retries is not greater than or equal to 0" nil))
  (let [found (mapv #(task svc (:ds command) %) ids)]
    (doseq [j found] (authz/check! :external-task/update (ids-of svc j)))
    (doseq [j found] (update-job! svc j {:retries retries} opts))))

(defn set-priority!
  [svc id priority opts]
  (when-not priority
    (refuse 400 "InvalidRequestException" "The priority cannot be null." nil))
  (update-job! svc (allowed-task svc id :external-task/update) {:priority priority} opts)
  nil)

(defn error-details
  "Of the last failure that gave any, or nil."
  [{:keys [command] :as svc} id]
  (when-not (and (uuid? id) (= "external" (:kind (jobs/job command (:ds command) id))))
    (refuse 500 "NullValueException"
            (str "No external task found with id " id ": externalTask is null")))
  (allowed-task svc id :external-task/read)
  (last-details svc (:ds command) id))
