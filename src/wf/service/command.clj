;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.command
  "Command service (DESIGN 5.3): one call is one transaction.
     transaction id, root lock, load, decide/invoke loop, append (hash chained), project, commit,
     then notify.
   Call activities: the same transaction then starts the called runs, cancels those whose call
   activity went away, and tells callers that a called run ended or raised a BPMN error. One retry on SQL state 40001 (PostgreSQL raises it when the root's row moved to
     the closed partition while the command waited); the retry then finds the run ended.

   Contract with the projection: the service never writes derived tables. It needs the open row of
   the run in wf.runs (created by `project!` for :run/started) as the lock and to find the root and
   period. State and variables are rebuilt by folding the run's stream with evolve.

   Config (`service`):
     :ds :kind            DataSource and :h2 or :postgres
     :load-model          (fn [tx definition-id]) => model; required
     :handlers            handler registry (wf.handlers); supplies :beans and :invoke-handler
     :invoke-handler      (fn [invoke {:keys [run-id state now]}]) => result stored in ctx :invoked;
                          default throws {:type :command/no-invoke-handler}
     :project!            (fn [tx {:keys [run-id root-id op-id period events state-before state-after]}]);
                          state-before is nil for :run/start; default no-op
     :notify!             (fn [{:keys [run-id root-id op-id events]}]) after commit; failures are logged
     :connectors          wf.connectors instance; default one with no config
     :max-binary-bytes    limit on each file or bytes value; default 10 MiB
     :beans               {bean {method any}}, only the names reach decide's ctx
     :languages           language settings (the :languages config)
     :clock :ids          fns; default Instant/now and wf.id/uuid7
   Failures are ex-info with :type :command/not-found, :command/run-ended, :command/run-exists,
   :command/run-held (imported and not yet activated, D11.3), :variable/too-large.
   A file value given with :content is stored in wf.files under the run, in the same transaction;
   the events hold its :ref, :size and :sha256 (DESIGN 5.4).
   execute! returns the given run's events; those of its callers and called runs are in
   :called-events.
   execute! opts: :before (fn [tx]) once the root is locked; :before-commit (fn [tx result]) last;
   :invoked results obtained before the transaction (detached handlers)."
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [wf.audit.chain :as chain]
            [wf.authz.context :as authz]
            [wf.connectors :as connectors]
            [wf.engine.decide :as decide]
            [wf.engine.evolve :as evolve]
            [wf.handlers :as handlers]
            [wf.history.ttl :as ttl]
            [wf.id :as id]
            [wf.job-definition :as jobdef]
            [wf.schema.event :as ev]
            [wf.schema.state :as state]
            [wf.service.decision :as decision]
            [wf.service.files :as files]
            [wf.service.identity :as identity]
            [wf.service.standalone :as standalone]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.sql :as sql]
            [wf.telemetry :as telemetry])
  (:import (java.sql SQLException)
           (java.time Instant LocalDate ZoneOffset)
           (java.time.temporal ChronoUnit)))

(defn- default-invoke
  [invoke _]
  (throw (ex-info "no invoke handler configured" {:type :command/no-invoke-handler :invoke invoke})))

(defn service
  "Service map for `execute!`; see the namespace doc."
  [{:keys [kind] :as cfg}]
  (-> (merge {:invoke-handler default-invoke
              :project! (fn [_ _])
              :notify! (fn [_])
              :clock #(Instant/now)
              :ids id/uuid7}
             (when-let [r (:handlers cfg)]
               {:beans (:beans r) :invoke-handler (handlers/invoke-handler r)})
             cfg
             {:store (events/store kind)
              :identity (identity/service (select-keys cfg [:ds :kind :clock :ids]))})
      (update :invoke-handler
              #(connectors/invoke-handler (or (:connectors cfg) (connectors/connectors nil)) %))))

(def ^:private ended? #{:completed :canceled :failed})

(defn- failure
  [type msg data]
  (ex-info msg (assoc data :type type)))

(defn- retryable?
  [^Throwable t]
  (loop [t t]
    (cond (nil? t) false
          (and (instance? SQLException t) (= "40001" (.getSQLState ^SQLException t))) true
          :else (recur (.getCause t)))))

(defn- micros
  "Chain hashes cover microseconds, so keep exactly what the database stores."
  ^Instant [^Instant t]
  (.truncatedTo t ChronoUnit/MICROS))

(defn- period-of
  ^LocalDate [^Instant t]
  (.withDayOfMonth (LocalDate/ofInstant t ZoneOffset/UTC) 1))

(defn- locked-root
  [store tx root-id run-id]
  (or (events/lock-root! store tx root-id)
      (throw (failure :command/run-ended "run has ended" {:run-id run-id}))))

(defn- target
  "Finds the run, locks its root; {:run-id :root-id :period :new?}."
  [{:keys [store ids]} tx run-id command]
  (if (= :run/start (:type command))
    (let [given run-id
          run-id (or given (ids))
          parent (get-in command [:parent :run-id])]
      (when (and given (events/find-run store tx given)) ; a generated id cannot exist
        (throw (failure :command/run-exists "run exists" {:run-id run-id})))
      (if parent
        (let [p (or (events/find-run store tx parent)
                    (throw (failure :command/not-found "no such parent run" {:run-id parent})))
              root-id (:root-id p)]
          {:run-id run-id :root-id root-id :new? true
           :period (:period (locked-root store tx root-id parent))})
        {:run-id run-id :root-id run-id :new? true}))
    (let [r (or (events/find-run store tx run-id)
                (throw (failure :command/not-found "no such run" {:run-id run-id})))
          root-id (:root-id r)]
      (locked-root store tx root-id run-id)
      {:run-id run-id :root-id root-id :period (:period r)})))

(defn- decide-loop
  [{:keys [invoke-handler beans ids languages store]} tx model st vs command now next-seq overrides
   invoked caught-by-caller? target-model]
  (let [ctx {:target-model target-model :now now :new-id ids :scoped-vars vs :next-seq next-seq :languages languages
             :job-overrides overrides :caught-by-caller? caught-by-caller?
             :beans (update-vals beans #(zipmap (keys %) (keys %)))}]
    (decide/decide-invoking model st command ctx
                            (fn [invoke]
                              (if (= :decision (:kind invoke))
                                (decision/evaluate-ref store tx (:definition/id st) invoke
                                                       {:languages languages})
                                (invoke-handler invoke {:run-id (:run/id st) :state st :now now})))
                            invoked)))

(defn- append!
  "Chains the decided events onto the stream and inserts them."
  [{:keys [store]} tx {:keys [run-id root-id period]} prior decided {:keys [now actor op-id]}]
  (loop [[d & more] decided
         prev (peek prior)
         out []]
    (if-not d
      out
      (let [e (chain/chain-event
               (:hash prev)
               (assoc d :stream/kind :run :stream/id run-id :seq (inc (or (:seq prev) 0))
                      :op-id op-id :actor actor :at now :recorded-at now :tenant-id nil
                      :root-id root-id))
            e (events/insert-event! store tx period e)]
        (recur more e (conj out e))))))

(defn- with-removal-time
  "A root run that ends in this command gets the removal time of its tree: its end plus the time to
   live of its definition (DESIGN 6.7), recorded so that a rebuild does not depend on later changes."
  [{:keys [store]} tx run-id root-id definition-id now decided]
  (if-let [days (when (and (= run-id root-id) (some #(= :run/ended (:type %)) decided))
                  (:time_to_live (sql/call (:stmts store) :definition-ttl tx {:definition-id definition-id})))]
    (if-let [at (ttl/removal-time now days)]
      (with-meta (conj (vec decided) (ev/decided :history/removal-time-set {:removal-time at :strategy :end}))
        (meta decided))
      decided)
    decided))

(defn- load-run
  "The stored run, or nil."
  [{:keys [store]} tx run-id]
  (when-let [r (events/find-run store tx run-id)]
    (let [prior (events/stream-events store tx (:period r) run-id)]
      {:target (select-keys r [:run-id :root-id :period])
       :prior prior
       :state (reduce evolve/evolve nil prior)
       :vs (reduce evolve/evolve-variables {} prior)})))

(defn- caught-by-caller?
  "How a call activity up the chain catches the thrown code: nil, :interrupting or
   :non-interrupting."
  [{:keys [load-model] :as svc} tx {:keys [run-id step-id]} kind code]
  (when-let [{:keys [state]} (load-run svc tx run-id)]
    (or (decide/catches? (load-model tx (:definition/id state)) state step-id kind code)
        (when-let [p (:run/parent state)]
          (recur svc tx p kind code)))))

(defn- held?
  "An imported run is held from :run/imported until :run/import-activated."
  [prior]
  (loop [[e & more] (rseq (vec prior))]
    (cond (nil? e) false
          (= :run/import-activated (:type e)) false
          (= :run/imported (:type e)) true
          :else (recur more))))

(defn migration-failures
  "Why the engine would refuse to migrate the run by `instructions`, [] when it would not, nil
   when there is no such run. Nothing is appended."
  [{:keys [ds clock ids languages beans load-model] :as svc} run-id target-definition-id instructions]
  (jdbc/with-transaction [tx ds]
    (when-let [{:keys [state vs prior]} (load-run svc tx run-id)]
      (cond
        (held? prior) ["run is imported and not yet activated"]
        (ended? (:run/status state)) ["run has ended"]
        :else
        (try
          (decide/decide (load-model tx (:definition/id state)) state
                         {:type :run/migrate :target-definition-id target-definition-id
                          :instructions (vec instructions)
                          :skip-custom-listeners? true :skip-io-mappings? true}
                         {:target-model (load-model tx target-definition-id)
                          :now (micros (clock)) :new-id ids :scoped-vars vs
                          :next-seq (inc (:seq (peek prior))) :languages languages
                          :beans (update-vals beans #(zipmap (keys %) (keys %)))})
          []
          (catch clojure.lang.ExceptionInfo e [(ex-message e)]))))))

(defn- step!
  "One command on one run, its root already locked. run: {:target :prior :state :vs}."
  [{:keys [kind ids load-model project! identity] :as svc} tx now
   {t :target :keys [prior state vs]} command invoked]
  (let [{:keys [run-id root-id]} t
        new? (:new? t)
        st (if new? (state/initial run-id (:definition-id command)) state)]
    (when (ended? (:run/status st))
      (throw (failure :command/run-ended "run has ended" {:run-id run-id})))
    (when (held? prior)
      (throw (failure :command/run-held "run is imported and not yet activated" {:run-id run-id})))
    (let [model (load-model tx (:definition/id st))
          target (when (= :run/migrate (:type command))
                   (load-model tx (:target-definition-id command)))
          _ (authz/check! (if (and (= :variables/set (:type command)) (:task-id command))
                            :task-variables/set
                            (:type command))
                          {:run-id (some-> (when-not (= :run/start (:type command))
                                             run-id)
                                           id/uuid->text)
                           :definition-key (:model/key model)
                           :target-definition-key (:model/key target)
                           :task-id (some-> (:task-id command) id/uuid->text)})
          op-id (or (:op-id command) (ids))
          [command files] (files/extract svc command)
          parent (if new? (:parent command) (:run/parent st))
          decided (decide-loop svc tx model st vs command now (inc (count prior))
                               (jobdef/overrides tx (:definition/id st)) invoked
                               (when parent #(caught-by-caller? svc tx parent %1 %2))
                               target)
          decided (with-removal-time svc tx run-id root-id (:definition/id st) now decided)
          stored (append! svc tx t prior decided
                          {:now now :actor (:actor command) :op-id op-id})
          after (reduce evolve/evolve state stored)]
      (when (seq stored)
        (files/store! svc tx {:period (:period t) :owner-id run-id} files
                      (keep #(get-in % [:data :value :ref]) stored) now)
        (project! tx {:run-id run-id :root-id root-id :op-id op-id :period (:period t)
                      :events stored :state-before state :state-after after})
        (identity/task-grants! identity tx stored
                               {:now now :actor (:actor command) :op-id op-id})
        (standalone/close-orphans! svc tx run-id stored
                                   {:now now :actor (:actor command) :op-id op-id})
        (notify/in-tx! kind tx stored))
      (merge (meta decided)
             {:run-id run-id :root-id root-id :op-id op-id :events stored
              :state-before state :state after
              :vs (reduce evolve/evolve-variables vs stored)}))))

;;; call activities

(defn- call-waits
  "{called-run-id step-id} of the call activities waiting in a state."
  [state]
  (into {} (keep (fn [[id {w :waiting}]] (when (= :call-activity (:kind w)) [(:run-id w) id])))
        (:tokens state)))

(defn- follow-ups
  "Tasks for other runs after a step: cancel, start and signal in the order thrown, then report to
   the caller."
  [{:keys [run-id state-before state vs calls raised escalated events]}]
  (let [before (call-waits state-before)
        after (call-waits state)
        parent (:run/parent state)
        end (:data (first (filter #(= :run/ended (:type %)) events)))]
    (concat
     (for [child (sort-by str (keys before))
           :when (not (contains? after child))]
       [:cancel child])
     (for [c calls :when (or (:signal c) (contains? after (:run-id c)))]
       [(if (:signal c) :signal :start) run-id c])
     (when parent
       (let [c {:step-id (:step-id parent) :called-run-id run-id}
             variables (update-vals (get vs run-id {}) :value)
             report (fn [command] [:caller (:run-id parent) command])
             escalation #(report (assoc c :type :call/escalation :variables variables :code (:code %)))]
         (concat
          (map escalation escalated)
          (cond
            (= :escalation (:kind raised)) [(escalation raised)]
            raised [(report (assoc c :type :call/error :variables variables
                                   :code (:code raised) :message (:message raised)))]
            (= :completed (:status end)) [(report (assoc c :type :call/return :variables variables))]
            end [(report (assoc c :type :call/cancel :reason (:reason end)))])))))))

(defn- called-definition
  "Definition id for the call of a run of `caller` (a definition id)."
  [{:keys [store]} tx caller {model-key :key :keys [binding version version-tag]}]
  (let [q (fn [n params] (sql/call (:stmts store) n tx params))
        {:keys [deployment_id] :as from} (q :calling-definition {:definition-id caller})
        fail (fn [what]
               (throw (failure :call/no-definition
                               (str "Cannot instantiate process definition "
                                    (id/definition-text (:model_key from) (:version from) caller)
                                    ": " what)
                               {:key model-key})))
        rows (q (case binding
                  "latest" :called-latest
                  "version" :called-version
                  "versionTag" :called-version-tag
                  "deployment" :called-deployment
                  (fail (str "unknown binding " (pr-str binding))))
                {:kind "process"
                 :model-key model-key
                 :version (some-> version str/trim parse-long)
                 :version-tag version-tag
                 :deployment-id deployment_id})]
    (cond
      (empty? rows) (fail (str "no processes deployed with key = '" model-key "'"
                               (case binding
                                 "version" (str ", version = '" version "'")
                                 "versionTag" (str ", versionTag = '" version-tag "'")
                                 "deployment" (str ", deploymentId = '" deployment_id "'")
                                 "")))
      (next rows) (fail (str "there are " (count rows) " results for a process definition with key '"
                             model-key "', versionTag '" version-tag "'"))
      :else (:definition_id (first rows)))))

(defn- signal-tasks
  "A delivery for each other run waiting for the signal and a start for each signal start event."
  [{:keys [store]} tx thrower {:keys [signal variables]}]
  (let [q (fn [n] (sql/call (:stmts store) n tx {:name signal}))]
    (concat (for [{:keys [run_id]} (q :signal-runs)
                  :when (not= run_id thrower)]
              [:deliver run_id {:type :signal/deliver :name signal :variables variables}])
            (for [{:keys [definition_id process_step_id]} (q :signal-starts)]
              [:begin thrower (cond-> {:type :run/start :definition-id definition_id
                                       :start-element process_step_id}
                                (seq variables) (assoc :variables variables))]))))

(defn- follow!
  "The step of a follow-up task, or nil when it no longer applies."
  [{:keys [store ids] :as svc} tx now actor [op run-id x]]
  (let [go (fn [run command]
             (step! svc tx now run (cond-> command actor (assoc :actor actor)) nil))
        ;; a signal may reach another root, which is not locked yet
        _ (when (= :deliver op)
            (when-let [r (events/find-run store tx run-id)]
              (events/lock-root! store tx (:root-id r))))
        run (when-not (= :begin op) (load-run svc tx run-id))]
    (cond
      (= :begin op)
      (let [new-id (ids)]
        (go {:target {:run-id new-id :root-id new-id :period (period-of now) :new? true}
             :prior [] :vs {}}
            x))

      (and run (not (ended? (:run/status (:state run)))))
      (case op
        :cancel (go run {:type :run/cancel :reason "call activity canceled"})
        :deliver (when-not (= :suspended (:run/status (:state run))) (go run x))
        :caller (when (contains? (call-waits (:state run)) (:called-run-id x))
                  (go run x))
        :start (when-let [step-id (get (call-waits (:state run)) (:run-id x))]
                 (go {:target {:run-id (:run-id x) :root-id (:root-id (:target run))
                               :period (:period (:target run)) :new? true}
                      :prior [] :vs {}}
                     (cond-> {:type :run/start
                              :definition-id (called-definition svc tx (:definition/id (:state run)) x)
                              :parent {:run-id run-id :step-id step-id}}
                       (:business-key x) (assoc :business-key (:business-key x))
                       (seq (:variables x)) (assoc :variables (:variables x)))))))))

;; a process calling itself without a wait state would otherwise never commit
(def ^:private max-follow-ups 10000)

(defn- cascade
  "Runs the follow-up tasks depth first and adds them to the result."
  [svc tx now actor result tasks]
  (loop [[task & more] tasks, result result, n 0]
    (cond
      (nil? task) result
      (= n max-follow-ups) (throw (failure :call/too-deep "too many called processes in one command" {}))
      (= :signal (first task))
      (let [[_ thrower x] task]
        (recur (concat (signal-tasks svc tx thrower x) more) result (inc n)))
      :else
      (if-let [s (authz/internal (follow! svc tx now actor task))]
        (recur (concat (follow-ups s) more)
               (if (= (:run-id s) (:run-id result))
                 (-> result (update :events into (:events s)) (assoc :state (:state s) :vs (:vs s)))
                 (update result :called-events into (:events s)))
               (inc n))
        (recur more result n)))))

(defn- attempt
  [{:keys [ds store clock] :as svc} run-id command {:keys [before before-commit invoked]}]
  (jdbc/with-transaction [tx ds]
    (let [txid (events/txid! store tx)
          now (micros (clock))
          {:keys [run-id new?] :as t} (target svc tx run-id command)
          _ (when before (before tx))
          t (cond-> t new? (update :period #(or % (period-of now))))
          run (if new?
                {:target t :prior [] :vs {}}
                (assoc (load-run svc tx run-id) :target t))
          s (step! svc tx now run command invoked)
          result (cascade svc tx now (:actor command)
                          (assoc (select-keys s [:run-id :root-id :op-id :events :state :vs])
                                 :txid txid :called-events [])
                          (follow-ups s))]
      (when before-commit (before-commit tx result))
      result)))
(defn- observe-command!
  [command t0 outcome]
  (telemetry/record! "wf.command.duration" (/ (- (System/nanoTime) t0) 1e6)
                     {:command (some-> (:type command) str (subs 1)) :outcome outcome}))

(defn- observe-events!
  "Counts incidents raised and failed attempts that will be retried."
  [events]
  (doseq [{:keys [type data]} events]
    (case type
      :incident/raised (telemetry/record! "wf.incidents.raised" 1
                                          {:type (or (:incident-type data) (some-> (:kind data) name))})
      :job/failed (when (pos? (long (:retries data 0))) (telemetry/record! "wf.job.retries" 1))
      nil)))

(defn execute!
  "Runs one command on a run (run-id nil for :run/start allocates one) in one transaction.
   Returns {:run-id :root-id :op-id :txid :events [stored] :state :vs}."
  ([svc run-id command] (execute! svc run-id command nil))
  ([{:keys [kind store notify!] :as svc} run-id command opts]
   (let [t0 (System/nanoTime)
         result (try
                  (events/call-with-commit-lock
                   store
                   (fn []
                     (try (attempt svc run-id command opts)
                          (catch Throwable t
                            (if (retryable? t)
                              (attempt svc run-id command opts)
                              (throw t))))))
                  (catch Throwable t
                    (observe-command! command t0 :error)
                    (throw t)))]
     (observe-command! command t0 :ok)
     (let [all (into (vec (:events result)) (:called-events result))]
       (when (telemetry/enabled?) (observe-events! all))
       (notify/committed! kind all)
       (when (seq all)
         (try (doseq [[run-id events] (group-by :stream/id all)]
                (notify! {:run-id run-id :root-id (:root-id (first events)) :op-id (:op-id result)
                          :events events}))
              (catch Throwable t
                (mu/log ::notify-failed :exception t)))))
     result)))
