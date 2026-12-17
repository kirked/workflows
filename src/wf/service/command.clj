(ns wf.service.command
  "Command service (DESIGN 5.3): one call is one transaction.
    transaction id, root lock, load, decide/invoke loop, append (hash chained), project, commit,
    then notify. One retry on SQL state 40001 (PostgreSQL raises it when the root's row moved to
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
  :variable/too-large.
  A file value given with :content is stored in wf.files under the run, in the same transaction;
  the events hold its :ref, :size and :sha256 (DESIGN 5.4).
  execute! opts: :before (fn [tx]) once the root is locked; :before-commit (fn [tx result]) last;
  :invoked results obtained before the transaction (detached handlers)."
  (:require [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [wf.audit.chain :as chain]
            [wf.authz.context :as authz]
            [wf.connectors :as connectors]
            [wf.engine.decide :as decide]
            [wf.engine.evolve :as evolve]
            [wf.handlers :as handlers]
            [wf.id :as id]
            [wf.job-definition :as jobdef]
            [wf.schema.state :as state]
            [wf.service.identity :as identity]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.sql :as sql])
  (:import (java.sql SQLException)
           (java.time Instant LocalDate ZoneOffset)
           (java.time.temporal ChronoUnit)
           (java.util HexFormat)))

(defn- default-invoke [invoke _]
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

(defn- failure [type msg data] (ex-info msg (assoc data :type type)))

(defn- retryable? [^Throwable t]
  (loop [t t]
    (cond (nil? t) false
          (and (instance? SQLException t) (= "40001" (.getSQLState ^SQLException t))) true
          :else (recur (.getCause t)))))

(defn- micros
  "Chain hashes cover microseconds, so keep exactly what the database stores."
  ^Instant [^Instant t]
  (.truncatedTo t ChronoUnit/MICROS))

(defn- period-of ^LocalDate [^Instant t]
  (.withDayOfMonth (LocalDate/ofInstant t ZoneOffset/UTC) 1))

(defn- locked-root [store tx root-id run-id]
  (or (events/lock-root! store tx root-id)
      (throw (failure :command/run-ended "run has ended" {:run-id run-id}))))

(defn- target
  "Finds the run, locks its root; {:run-id :root-id :period :new?}."
  [{:keys [store ids]} tx run-id command]
  (if (= :run/start (:type command))
    (let [run-id (or run-id (ids))
          parent (get-in command [:parent :run-id])]
      (when (events/find-run store tx run-id)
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

(def ^:private default-max-binary-bytes (* 10 1024 1024))

(defn- check-size! [limit ^bytes content name]
  (when (> (alength content) (long limit))
    (let [msg (str "Value of variable '" name "' exceeds the limit of " limit " bytes")]
      (throw (ex-info msg {:type :variable/too-large :wf.http/status 413
                           :wf.http/type "InvalidRequestException"})))))

(defn- extract-files
  "The command with file contents replaced by refs, and the files to store."
  [{:keys [ids max-binary-bytes] :or {max-binary-bytes default-max-binary-bytes}} command]
  (let [files (volatile! [])
        refer (fn [name {:keys [type content value] :as t}]
                (case type
                  :bytes (do (check-size! max-binary-bytes value name) t)
                  :file (if-not content
                          t
                          (let [_ (check-size! max-binary-bytes content name)
                                file-id (ids)
                                digest (chain/sha256 content)]
                            (vswap! files conj (assoc t :file-id file-id :digest digest))
                            (-> (dissoc t :content)
                                (assoc :ref file-id
                                       :size (alength ^bytes content)
                                       :sha256 (.formatHex (HexFormat/of) digest)))))
                  t))
        walk (fn [vs] (into {} (map (fn [[n t]] [n (refer n t)])) vs))
        command (reduce (fn [c k] (cond-> c (get c k) (update k walk)))
                        command
                        [:variables :local-variables])]
    [command @files]))

(defn- store-files!
  "Stores the files that the events refer to."
  [{:keys [store]} tx {:keys [run-id period]} files stored now]
  (let [used (into #{} (keep #(get-in % [:data :value :ref])) stored)]
    (doseq [{:keys [file-id filename mime content digest]} files
            :when (used file-id)]
      (sql/call (:stmts store) :insert-file tx
                {:period period :file-id file-id :owner-id run-id :name filename
                 :media-type (or mime "application/octet-stream")
                 :size (alength ^bytes content) :sha256 digest :content content
                 :created-at (.atOffset ^Instant now ZoneOffset/UTC)}))))

(defn- decide-loop
  [{:keys [invoke-handler beans ids languages]} model st vs command now next-seq overrides invoked]
  (let [ctx {:now now :new-id ids :scoped-vars vs :next-seq next-seq :languages languages
             :job-overrides overrides
             :beans (update-vals beans #(zipmap (keys %) (keys %)))}]
    (decide/decide-invoking model st command ctx
                            #(invoke-handler % {:run-id (:run/id st) :state st :now now})
                            invoked)))

(defn- append!
  "Chains the decided events onto the stream and inserts them."
  [{:keys [store ids]} tx {:keys [run-id root-id period]} prior decided {:keys [now actor op-id]}]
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

(defn- attempt [{:keys [ds kind store clock ids load-model project! identity] :as svc} run-id command
                {:keys [before before-commit invoked]}]
  (jdbc/with-transaction [tx ds]
    (let [txid (events/txid! store tx)
          now (micros (clock))
          {:keys [run-id root-id new?] :as t} (target svc tx run-id command)
          _ (when before (before tx))
          t (cond-> t new? (update :period #(or % (period-of now))))
          prior (if new? [] (events/stream-events store tx (:period t) run-id))
          state-before (reduce evolve/evolve nil prior)
          vs (reduce evolve/evolve-variables {} prior)
          st (if new?
               (state/initial run-id (:definition-id command))
               state-before)]
      (when (ended? (:run/status st))
        (throw (failure :command/run-ended "run has ended" {:run-id run-id})))
      (let [model (load-model tx (:definition/id st))
            _ (authz/check! (:type command) {:run-id (some-> (when-not (= :run/start (:type command))
                                                               run-id)
                                                             id/uuid->text)
                                             :definition-key (:model/key model)
                                             :task-id (some-> (:task-id command) id/uuid->text)})
            op-id (ids)
            [command files] (extract-files svc command)
            decided (decide-loop svc model st vs command now (inc (count prior))
                                 (jobdef/overrides tx (:definition/id st)) invoked)
            stored (append! svc tx t prior decided
                            {:now now :actor (:actor command) :op-id op-id})
            after (reduce evolve/evolve state-before stored)
            result {:run-id run-id :root-id root-id :op-id op-id :txid txid
                    :events stored :state after}]
        (when (seq stored)
          (store-files! svc tx t files stored now)
          (project! tx {:run-id run-id :root-id root-id :op-id op-id :period (:period t)
                        :events stored :state-before state-before :state-after after})
          (identity/task-grants! identity tx stored
                                 {:now now :actor (:actor command) :op-id op-id})
          (notify/in-tx! kind tx stored))
        (when before-commit (before-commit tx result))
        result))))

(defn execute!
  "Runs one command on a run (run-id nil for :run/start allocates one) in one transaction.
  Returns {:run-id :root-id :op-id :txid :events [stored] :state}."
  ([svc run-id command] (execute! svc run-id command nil))
  ([{:keys [kind store notify!] :as svc} run-id command opts]
   (let [result (events/call-with-commit-lock
                 store
                 (fn []
                   (try (attempt svc run-id command opts)
                        (catch Throwable t
                          (if (retryable? t)
                            (attempt svc run-id command opts)
                            (throw t))))))]
     (notify/committed! kind (:events result))
     (when (seq (:events result))
      (try (notify! (select-keys result [:run-id :root-id :op-id :events]))
           (catch Throwable t
             (mu/log ::notify-failed :exception t))))
     result)))
