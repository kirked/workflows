;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.deploy
  "Deployments (DESIGN 4, 6.7, STORAGE 5): one deploy or delete is one transaction.
   Resources are stored in wf.files (not derived, so written here), then :deployment/created and
   one :definition/created per BPMN process or DMN decision are chained onto their streams and
   projected. Versions count up per kind, key and tenant (always nil).

   The message and signal start events of the latest version of a process key, and no other, have
   subscription rows: :definition/subscribed and :definition/unsubscribed on the definition streams.
   Its timer start events likewise have jobs (:job/created), dropped by the same :unsubscribed.

   Config (`service`):
     :ds :kind        DataSource and :h2 or :postgres
     :command         command service (wf.service.command) used to cancel runs on cascade delete
     :project!        (fn [tx {:events [...]}]); default wf.projection/project!
     :notify!         (fn [{:events [...]}]) after commit
     :clock :ids      default Instant/now and wf.id/uuid7
     :history-mode    :hide (default), :erase or :purge; what a cascading delete does to history
     :handlers        handler registry; when given, BPMN is checked against it

   Failures are ex-info with :type
     :deploy/invalid        :resources {name {:errors [finding] :warnings [finding]}} :kinds {name :bpmn|:dmn}
     :deploy/bad-request    malformed input
     :deploy/not-found      :deployment-id or :resource-id
     :deploy/has-instances  open runs and no cascade; :definition-id :count
     :deploy/duplicate-start  :message
   A message start name belongs to one process key; signal start names may be shared, but not
   repeated within one process (both as Camunda)."
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [wf.job-definition :as jobdef]
            [wf.audit.chain :as chain]
            [wf.authz.context :as authz]
            [wf.service.identity :as identity]
            [wf.bpmn.multi-instance :as mi]
            [wf.bpmn.parse :as bpmn]
            [wf.bpmn.validate :as validate]
            [wf.dmn.parse :as dmn]
            [wf.engine.expr :as expr]
            [wf.engine.timer :as timer]
            [wf.id :as id]
            [wf.lang :as lang]
            [wf.projection :as proj]
            [wf.schema.event :as ev]
            [wf.service.command :as cmd]
            [wf.store.dialect :as dialect]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.removal :as removal]
            [wf.store.sql :as sql]
            [wf.xml :as xml])
  (:import (java.sql SQLException)
           (java.time Instant LocalDate ZoneOffset)
           (java.time.temporal ChronoUnit)
           (java.util Arrays)))

(def base-period
  "Period of deployment and definition streams and of deployed files; never archived."
  (LocalDate/of 1970 1 1))

(def ^:private statements
  (memoize (fn [_kind]
             (into {} (map (fn [[n v]] [n (:fn v)])) (sql/file-statements "sql/common" "deploy")))))

(defn service
  "Service map; see the namespace doc."
  [{:keys [kind] :as cfg}]
  (dialect/check-kind! kind)
  (merge {:project! proj/project!
          :notify! (fn [_])
          :clock #(Instant/now)
          :ids id/uuid7
          :history-mode :hide}
         cfg
         {:store (events/store kind) :stmts (statements kind)}))

(defn- q
  [{:keys [stmts]} tx name params]
  (let [f (or (get stmts name) (throw (ex-info "Unknown statement" {:name name})))]
    (f tx params)))

(defn- failure
  [type msg data]
  (ex-info msg (assoc data :type type)))

(defn- ->instant
  ^Instant [t]
  (cond (nil? t) nil
        (instance? Instant t) t
        (instance? java.sql.Timestamp t) (.toInstant ^java.sql.Timestamp t)
        (instance? java.time.OffsetDateTime t) (.toInstant ^java.time.OffsetDateTime t)
        :else (throw (ex-info "unexpected timestamp class" {:class (class t)}))))

(defn- kebab
  [r]
  (into {} (map (fn [[k v]] [(keyword (str/replace (name k) "_" "-")) v])) r))

(defn- micros
  ^Instant [^Instant t]
  (.truncatedTo t ChronoUnit/MICROS))

(defn- hex
  [^bytes bs]
  (format "%064x" (BigInteger. 1 bs)))

;;; Resources

(defn resource-kind
  "Camunda's resource name conventions: :bpmn, :dmn, :cmmn or nil for opaque files."
  [name]
  (let [n (str/lower-case (str name))]
    (cond (or (str/ends-with? n ".bpmn") (str/ends-with? n ".bpmn20.xml")) :bpmn
          (or (str/ends-with? n ".dmn") (str/ends-with? n ".dmn11.xml")) :dmn
          (re-find #"\.cmmn(10|11)?(\.xml)?$" n) :cmmn)))

(defn- target-namespace
  [bytes]
  (get-in (xml/parse bytes) [:attrs ["" "targetNamespace"]]))

(defn- plan-bpmn
  "{:errors :warnings :defs} for a BPMN resource; defs are what to create."
  [bytes languages handlers]
  (let [{:keys [errors warnings models]} (validate/validate-source bytes languages)
        errors (cond-> errors
                 handlers (into (mapcat #(when (:model/executable? %)
                                           (validate/handler-findings % handlers)))
                                models))]
    {:errors errors :warnings warnings
     :defs (when (empty? errors)
             (let [ns (target-namespace bytes)]
               (for [m models :when (:model/executable? m)]
                 {:kind :process :key (:model/key m) :name (:model/name m) :category ns
                  :version-tag (:model/version-tag m) :ttl (:model/history-ttl m)
                  :jobs (jobdef/of-model m)})))}))

(defn- dmn-finding
  [severity {:keys [kind id loc] :as m}]
  {:severity severity :code (keyword "dmn" (name kind)) :id id :loc loc
   :message (str "DMN " (str/replace (name kind) "-" " ")
                 (when id (str " at " id))
                 (when-let [d (not-empty (dissoc m :kind :id :loc))] (str ": " (pr-str d))))})

(defn- dmn-language-findings
  [m languages]
  (for [{:keys [id table literal]} (vals (:decisions m))
        [context cells] [[:dmn-input (concat (map :expr (:inputs table))
                                             (mapcat :inputs (:rules table)))]
                         [:dmn-output (mapcat :outputs (:rules table))]
                         [:dmn-literal [literal]]]
        language (distinct (keep #(when (:text %) (:lang %)) cells))
        :when (lang/lookup languages language)
        :let [why (lang/denial languages language context)]
        :when why]
    {:severity :error :code :language/not-allowed :id id :loc nil
     :message (str why " in decision " id)}))

(defn- plan-dmn
  [bytes languages]
  (try
    (let [m (dmn/parse bytes)
          errors (into (mapv #(dmn-finding :error %) (:errors m))
                       (concat (map #(dmn-finding :error %) (:unsupported m))
                               (dmn-language-findings m languages)))
          decisions (map (:decisions m) (:decision-order m))
          drd? (and (> (count decisions) 1) (:id m))]
      {:errors errors :warnings []
       :defs (when (empty? errors)
               (concat
                (when drd? [{:kind :requirements :key (:id m) :name (:name m) :category (:namespace m)}])
                (for [d decisions]
                  {:kind :decision :key (:id d) :name (:name d) :category (:namespace m)
                   :version-tag (:version-tag d) :ttl (:history-ttl d) :in-drd? (boolean drd?)})))})
    (catch Throwable t
      {:errors [{:severity :error :code :xml/rejected :id nil :loc (:loc (ex-data t))
                 :message (str "input rejected: " (ex-message t))}]
       :warnings []})))

(defn- plan
  [languages handlers {:keys [name bytes]}]
  (case (resource-kind name)
    :bpmn (assoc (plan-bpmn bytes languages handlers) :kind :bpmn)
    :dmn (assoc (plan-dmn bytes languages) :kind :dmn)
    :cmmn {:kind :cmmn :warnings []
           :errors [{:severity :error :code :unsupported/cmmn :id nil :loc nil
                     :message "CMMN resources are not supported"}]}
    {:kind nil :errors [] :warnings [] :defs []}))

(defn- check-plans!
  [resources plans]
  (let [bad (filter (fn [[_ p]] (seq (:errors p))) (map vector resources plans))]
    (when (seq bad)
      (throw (failure :deploy/invalid "Could not parse deployment resources"
                      {:resources (into (array-map)
                                        (map (fn [[r p]] [(:name r) (select-keys p [:errors :warnings])]))
                                        (map vector resources plans))
                       :kinds (into {} (map (fn [[r p]] [(:name r) (:kind p)])) bad)})))))

;;; Events

(defn- append!
  "Chains `decided` events onto a stream and inserts them; returns the stored events."
  [{:keys [store]} tx {:keys [kind id period root-id new?]} decided {:keys [now actor op-id]}]
  (let [prior (if new? [] (events/stream-events store tx period id))]
    (loop [[d & more] decided
           prev (peek prior)
           out []]
      (if-not d
        out
        (let [e (chain/chain-event
                 (:hash prev)
                 (assoc d :stream/kind kind :stream/id id :seq (inc (or (:seq prev) 0))
                        :op-id op-id :actor actor :at now :recorded-at now :tenant-id nil
                        :root-id root-id))
              e (events/insert-event! store tx period e)]
          (recur more e (conj out e)))))))

(defn- retryable?
  [^Throwable t]
  (loop [t t]
    (cond (nil? t) false
          (and (instance? SQLException t) (#{"40001" "40P01" "23505"} (.getSQLState ^SQLException t))) true
          :else (recur (.getCause t)))))

(defn- run-tx
  "Runs (f tx) in a transaction, retried twice on serialization failure or a concurrent version."
  [{:keys [ds kind store notify!]} f]
  (let [attempt (fn []
                  (events/call-with-commit-lock
                   store
                   (fn [] (jdbc/with-transaction [tx ds]
                            (events/txid! store tx)
                            (let [r (f tx)]
                              (notify/in-tx! kind tx (:events r))
                              r)))))
        result (loop [n 0]
                 (let [r (try {:ok (attempt)}
                              (catch Throwable t
                                (if (and (< n 2) (retryable? t)) {:retry true} (throw t))))]
                   (if (:retry r) (recur (inc n)) (:ok r))))]
    (notify/committed! kind (:events result))
    (when (seq (:events result))
      (try (notify! (select-keys result [:op-id :events]))
           (catch Throwable t (mu/log ::notify-failed :exception t))))
    result))

;;; Reading

(defn- deployment-row
  [svc tx deployment-id]
  (when-let [r (q svc tx :get-deployment {:deployment-id deployment-id})]
    (-> (kebab r) (update :created-at ->instant))))

(defn get-deployment
  "{:deployment-id :name :source :created-at :tenant-id} or nil."
  [{:keys [ds] :as svc} deployment-id]
  (deployment-row svc ds deployment-id))

(defn- file-row
  [r]
  (-> (kebab r) (dissoc :content)))

(defn resources
  "Resources of a deployment ({:file-id :name :media-type :size :sha256}) sorted by name; nil when
   the deployment does not exist."
  [{:keys [ds] :as svc} deployment-id]
  (when (deployment-row svc ds deployment-id)
    (mapv file-row (q svc ds :deployment-files {:deployment-id deployment-id :period base-period}))))

(defn resource
  "A resource with its :content bytes, or nil."
  [{:keys [ds] :as svc} deployment-id file-id]
  (some-> (q svc ds :get-file {:deployment-id deployment-id :file-id file-id :period base-period})
          kebab))

(defn definitions
  "Definitions of a deployment, hidden ones too, each with :resource (file name)."
  [{:keys [ds] :as svc} deployment-id]
  (mapv kebab (q svc ds :deployment-definitions {:deployment-id deployment-id :period base-period})))

(defn model-loader
  "(fn [tx definition-id]) giving the parsed BPMN model of a stored process definition, for the
   command service's :load-model."
  [kind]
  (let [svc {:stmts (statements kind)}]
    (fn [tx definition-id]
      (let [r (or (q svc tx :definition-source {:definition-id definition-id :period base-period})
                  (throw (failure :deploy/not-found "no such definition"
                                  {:definition-id definition-id})))
            key (:model_key r)]
        (or (some-> (first (filter #(= key (:model/key %)) (bpmn/parse (:content r)))) mi/expand)
            (throw (failure :deploy/not-found "definition not in its resource"
                            {:definition-id definition-id})))))))

;;; Start event subscriptions

(defn- literal
  [x]
  (case (first x)
    :el/lit (second x)
    (try (some-> (expr/evaluate x {:vars {}}) str) (catch Exception _ nil))))

(defn- start-subscriptions
  [{:keys [kind ids]} tx definition-id]
  (let [m ((model-loader kind) tx definition-id)]
    (vec (for [e (sort-by :loc (vals (:elements m)))
               :let [k (get-in e [:event :kind])]
               :when (and (= :start-event (:type e)) (= (:model/key m) (:scope e))
                          (#{:message :signal :conditional} k))
               :let [n (some-> (get-in e [:event :name]) literal)]
               :when (or n (= :conditional k))]
           (cond-> {:subscription-id (ids) :element-id (:id e) :kind k}
             n (assoc :name n))))))

(defn- start-timers
  "Data of the :job/created events for the timer start events."
  [{:keys [kind ids]} tx definition-id now]
  (let [m ((model-loader kind) tx definition-id)]
    (vec (for [e (sort-by :loc (vals (:elements m)))
               :when (and (= :start-event (:type e)) (= (:model/key m) (:scope e))
                          (= :timer (get-in e [:event :kind])))]
           (try
             (let [[k x] (some (fn [k] (when-let [x (get (:event e) k)] [k x])) [:duration :date :cycle])
                   {:keys [due repeat]} (timer/arm k (expr/evaluate x {:vars {} :now now}) now)]
               (cond-> {:job-id (ids) :process-step (:id e) :kind :timer :due due
                        :retries (timer/initial-retries
                                  (try (some-> (:retry-cycle e) (expr/evaluate {:vars {} :now now}) str)
                                       (catch clojure.lang.ExceptionInfo _ nil)))
                        :exclusive (:exclusive? e true)}
                 repeat (assoc :repeat repeat)))
             (catch clojure.lang.ExceptionInfo ex
               (throw (failure :deploy/bad-request
                               (str "invalid timer start event " (:id e) ": " (ex-message ex))
                               {:element-id (:id e)}))))))))

(defn- armed?
  "Has the definition's start events been set up and not withdrawn since?"
  [{:keys [store]} tx definition-id]
  (let [t (->> (events/stream-events store tx base-period definition-id)
               (map :type)
               (filter #{:definition/subscribed :definition/unsubscribed :job/created})
               last)]
    (and (some? t) (not= :definition/unsubscribed t))))

(defn- duplicate!
  [resource-or-key kind event-name]
  (let [what (clojure.core/name kind)]
    (throw (failure :deploy/duplicate-start
                    (str "ENGINE-09011 Cannot deploy process definition '" resource-or-key
                         "': there already is a " what " event subscription for the " what
                         " with name '" event-name "'.")
                    {}))))

(defn- check-start-names!
  "`changes` are the pending definition events; the obsolete subscriptions are still present."
  [{:keys [kind] :as svc} tx changes]
  (let [dropped (set (for [[d e] changes :when (= :definition/unsubscribed (:type e))] d))
        added (for [[d e] changes, s (get-in e [:data :subscriptions])] (assoc s :definition-id d))
        sq {:stmts (statements kind)}]
    (doseq [[[_ k n] dups] (group-by (juxt :definition-id :kind :name) (filter :name added))
            :when (next dups)]
      (duplicate! (:resource (q sq tx :definition-resource
                                {:definition-id (:definition-id (first dups)) :period base-period}))
                  k n))
    (let [messages (filter #(= :message (:kind %)) added)]
      ;; concurrent deploys could otherwise both pass the check
      (when (and (seq messages) (= :postgres kind))
        (jdbc/execute! tx ["SELECT pg_advisory_xact_lock(hashtext('wf.start-subscriptions'))"]))
      (reduce (fn [taken {n :name d :definition-id}]
                (if (or (taken n)
                        (some #(not (dropped (:definition_id %)))
                              (q sq tx :message-start-holders {:name n})))
                  (duplicate! (:resource (q sq tx :definition-resource
                                            {:definition-id d :period base-period}))
                              :message n)
                  (conj taken n)))
              #{} messages))))

(defn resubscribe!
  "Moves the start subscriptions and timers of each process key to its latest version that is not hidden,
   within `tx`, after deploying or deleting. Returns the stored events, already projected."
  [{:keys [kind project!] :as svc} tx model-keys ctx]
  (let [sq {:stmts (statements kind)}
        changes (for [k (sort (distinct model-keys))
                      :let [latest (:definition_id (q sq tx :latest-process-definition {:model-key k}))
                            held (set (map :definition_id (q sq tx :subscribed-definitions {:model-key k})))
                            arm? (and latest (not (held latest)) (not (armed? svc tx latest)))
                            subs (when arm? (seq (start-subscriptions svc tx latest)))
                            jobs (when arm? (start-timers svc tx latest (:now ctx)))]
                      change (concat (for [d (sort (disj held latest))]
                                       [d (ev/decided :definition/unsubscribed {})])
                                     (when subs
                                       [[latest (ev/decided :definition/subscribed
                                                            {:subscriptions (vec subs)})]])
                                     (let [o (when jobs (jobdef/overrides tx latest))]
                                       (for [j jobs
                                             :let [{:keys [suspended priority]}
                                                   (get o (jobdef/id latest (:process-step j) "timer"))
                                                   j (cond-> j
                                                       priority (assoc :priority priority)
                                                       suspended (assoc :suspended true))]]
                                         [latest (ev/decided :job/created j (:job-id j))])))]
                  change)
        changes (vec changes)
        _ (check-start-names! svc tx changes)
        stored (into [] (mapcat (fn [[id event]]
                                  (append! svc tx {:kind :definition :id id :period base-period}
                                           [event] ctx)))
                     changes)]
    (when (seq stored) (project! tx {:events stored}))
    stored))

;;; Deploy

(defn- by-name
  "Last occurrence of a resource name wins, at the position of the first."
  [rs]
  (vals (reduce (fn [m r] (assoc m (:name r) r)) (array-map) rs)))

(defn- with-digest
  [{:keys [bytes] :as r}]
  (assoc r :size (alength ^bytes bytes) :sha256 (hex (chain/sha256 bytes))))

(defn- hex-of
  [x]
  (if (string? x) x (hex x)))

(defn- filter-duplicates
  "[:duplicate deployment-row] or [:deploy resources]."
  [svc tx {:keys [name source enable-duplicate-filtering deploy-changed-only]} rs]
  (let [latest (when (and name (or enable-duplicate-filtering deploy-changed-only))
                 (some-> (q svc tx :latest-deployment {:name name}) kebab
                         (update :created-at ->instant)))]
    (if-not (and latest (= source (:source latest)))
      [:deploy rs]
      (let [old (update-vals (into {} (map (fn [r] [(:name r) (:sha256 r)]))
                                   (q svc tx :deployment-files
                                      {:deployment-id (:deployment-id latest) :period base-period}))
                             hex-of)
            changed (remove #(= (get old (:name %)) (:sha256 %)) rs)]
        (cond
          deploy-changed-only (if (seq changed) [:deploy (vec changed)] [:duplicate latest])
          (and (empty? changed) (= (count old) (count rs))) [:duplicate latest]
          :else [:deploy rs])))))

(defn- next-version
  [svc tx kind key]
  (inc (or (:version (q svc tx :max-version {:kind (name kind) :model-key key})) 0)))

(defn- definition-events
  "[{:id :event}] for the planned definitions of the resources. `preset` maps [kind key] to the id
   an import keeps."
  [{:keys [ids] :as svc} tx deployment-id suspended? rs plans preset]
  (let [specs (for [[r p] (map vector rs plans), d (:defs p)]
                (assoc d :file-id (:file-id r) :sha256 (:sha256 r)))
        specs (vals (reduce (fn [m d] (assoc m [(:kind d) (:key d)] d)) (array-map) specs))
        drds (into {} (map (fn [d] [(:file-id d) (ids)])) (filter #(= :requirements (:kind %)) specs))]
    (mapv (fn [{:keys [kind key] :as d}]
            (let [def-id (if (= :requirements kind)
                           (get drds (:file-id d))
                           (or (get preset [kind key]) (ids)))]
              {:id def-id
               :event (ev/decided
                       :definition/created
                       (cond-> {:kind kind :key key :version (next-version svc tx kind key)
                                :deployment-id deployment-id :file-id (:file-id d)
                                :sha256 (:sha256 d) :name (:name d) :category (:category d)
                                :version-tag (:version-tag d) :time-to-live (:ttl d)
                                :suspended suspended?}
                         (:in-drd? d) (assoc :parent-id (get drds (:file-id d)))
                         (seq (:jobs d)) (assoc :jobs (:jobs d))))}))
          (sort-by #(if (= :requirements (:kind %)) 0 1) specs))))

(defn- deploy-tx!
  "An import (`import!`) also gives :created-at, :deployment-id, :definition-ids ([kind key] to id)
   and :subscribe? false, which leaves the start events to `resubscribe!` at activation."
  [{:keys [clock ids project!] :as svc} tx {:keys [name source actor activation-time] :as req}]
  (let [now (micros (or (:created-at req) (clock)))
        rs (mapv with-digest (by-name (:resources req)))
        [what x] (filter-duplicates svc tx req rs)]
    (if (= :duplicate what)
      {:deployment x :definitions [] :duplicate? true}
      (let [rs x
            plans (mapv #(plan (:languages svc) (:handlers svc) %) rs)
            _ (check-plans! rs plans)
            op-id (ids)
            deployment-id (or (:deployment-id req) (ids))
            rs (mapv #(assoc % :file-id (ids)) rs)
            suspended? (boolean (and activation-time (.isAfter ^Instant activation-time now)))
            defs (definition-events svc tx deployment-id suspended? rs plans (:definition-ids req))
            ctx {:now now :actor actor :op-id op-id}]
        (doseq [r rs]
          (q svc tx :insert-file
             {:period base-period :file-id (:file-id r) :owner-id deployment-id :name (:name r)
              :media-type (:media-type r) :size (:size r)
              :sha256 (chain/sha256 (:bytes r)) :content (:bytes r)
              :created-at (.atOffset now ZoneOffset/UTC)}))
        (let [dep-events (append! svc tx {:kind :deployment :id deployment-id :period base-period :new? true}
                                  [(ev/decided :deployment/created
                                               (cond-> {:name name :source source
                                                        :resources (mapv #(select-keys % [:file-id :name :media-type :size :sha256]) rs)}
                                                 activation-time (assoc :activation-time activation-time)))]
                                  ctx)
              def-events (into [] (mapcat #(append! svc tx {:kind :definition :id (:id %) :period base-period :new? true}
                                                    [(:event %)] ctx))
                               defs)
              created (into dep-events def-events)
              _ (project! tx {:events created})
              stored (cond-> created
                       (:subscribe? req true)
                       (into (resubscribe! svc tx (keep #(when (= :process (get-in % [:event :data :kind]))
                                                           (get-in % [:event :data :key]))
                                                        defs)
                                           ctx)))]
          {:deployment (deployment-row svc tx deployment-id)
           :definitions (mapv kebab (q svc tx :deployment-definitions
                                       {:deployment-id deployment-id :period base-period}))
           :duplicate? false :op-id op-id :events stored})))))

(defn deploy!
  "Deploys resources. req:
     :name :source :actor
     :resources [{:name :bytes :media-type}]
     :enable-duplicate-filtering  reuse the latest deployment of the same name and source when its
                                  resources are identical
     :deploy-changed-only         deploy only resources that differ from that deployment (implies
                                  duplicate filtering)
     :activation-time             Instant; definitions are created suspended until then
   Returns {:deployment row :definitions [rows] :duplicate? bool}; a reused deployment has no
   definitions. Throws :deploy/invalid with Camunda-style per-resource findings."
  [{:keys [ds kind] :as svc} req]
  (authz/check! :deployment/create {})
  (when (empty? (:resources req))
    (throw (failure :deploy/bad-request "No deployment resources contained in the form upload." {})))
  (let [r (run-tx svc #(deploy-tx! svc % req))]
    (when (and (:actor req) (not (:duplicate? r)))
      ;; read only: Camunda also grants delete, which D9.2 does not give wf-deployer
      (identity/grant! (identity/service {:ds ds :kind kind})
                       [{:user-id (:actor req) :resource-type (identity/resource-types :deployment)
                         :resource-id (id/uuid->text (:deployment-id (:deployment r)))
                         :permissions #{:read}}]
                       {:actor (:actor req)}))
    r))

(defn import!
  "Deploys a Camunda deployment under its own ids and time (DESIGN 11.4); no permission check, as
   the importer is not a client. req as for `deploy!` plus the keys of `deploy-tx!`."
  [svc req]
  (run-tx svc #(deploy-tx! svc % (assoc req :subscribe? (:subscribe? req false)))))

(defn arm!
  "Arms the start events of the latest version of each process key (activation of an import)."
  [svc model-keys {:keys [now actor]}]
  (let [ids (:ids svc)]
    (run-tx svc (fn [tx]
                  (let [stored (resubscribe! svc tx model-keys
                                             {:now (micros (or now ((:clock svc)))) :actor actor
                                              :op-id (ids)})]
                    {:events stored})))))

;;; Delete

(defn- definition-text
  [d]
  (id/definition-text (:model-key d) (:version d) (:definition-id d)))

(defn- runs-of
  [svc tx deployment-id]
  (mapv (fn [r] (update (kebab r) :period #(if (instance? java.sql.Date %) (.toLocalDate ^java.sql.Date %) %)))
        (q svc tx :deployment-runs {:deployment-id deployment-id})))

(defn- has-instances!
  [defs open]
  (let [d (first (filter (set (map :definition-id open)) (map :definition-id defs)))
        d (first (filter #(= d (:definition-id %)) defs))]
    (throw (failure :deploy/has-instances "deployment has running instances"
                    {:definition-id (definition-text d) :count (count open)}))))

(defn- cancel-open!
  [{:keys [command]} runs actor]
  (when-not command
    (throw (failure :deploy/bad-request "no command service to cancel runs" {})))
  (doseq [r runs]
    (try (cmd/execute! command (:run-id r)
                       (cond-> {:type :run/cancel :reason "deployment deleted"}
                         actor (assoc :actor actor)))
         (catch clojure.lang.ExceptionInfo e
           (when-not (#{:command/run-ended :command/not-found} (:type (ex-data e)))
             (throw e))))))

(defn- delete-tx!
  [{:keys [clock ids project! history-mode] :as svc} tx deployment-id {:keys [cascade? actor]}]
  (let [dep (or (deployment-row svc tx deployment-id)
                (throw (failure :deploy/not-found "no such deployment" {:deployment-id deployment-id})))
        defs (definitions svc deployment-id)
        runs (runs-of svc tx deployment-id)
        open (filterv :open runs)]
    (when (seq open) (has-instances! defs open))
    (let [now (micros (clock))
          op-id (ids)
          ctx {:now now :actor actor :op-id op-id}
          run-events (when cascade?
                       (into [] (mapcat
                                 (fn [r]
                                   (append! svc tx {:kind :run :id (:run-id r) :period (:period r)
                                                    :root-id (:root-id r)}
                                            [(ev/decided :history/deleted
                                                         {:target-stream-id (:run-id r)
                                                          :mode (removal/event-mode history-mode [])
                                                          :seqs [] :reason "deployment deleted"})]
                                            ctx)))
                             runs))
          def-events (into [] (mapcat
                               (fn [d]
                                 (when-not (:hidden d)
                                   (append! svc tx {:kind :definition :id (:definition-id d) :period base-period}
                                            [(ev/decided :definition/hidden {:deployment-id deployment-id})]
                                            ctx))))
                           defs)
          dep-events (append! svc tx {:kind :deployment :id deployment-id :period base-period}
                              [(ev/decided :deployment/deleted {:cascade (boolean cascade?) :mode history-mode})]
                              ctx)
          stored (-> [] (into run-events) (into def-events) (into dep-events))]
      (project! tx {:events stored})
      (removal/enqueue! svc tx history-mode run-events)
      (let [moved (resubscribe! svc tx (keep #(when (= "process" (:kind %)) (:model-key %)) defs) ctx)]
        {:deployment dep :op-id op-id :events (into stored moved) :runs (count runs)}))))

(defn delete!
  "Deletes a deployment: its derived row goes and its definitions are hidden (their events are
   needed to replay runs). Without :cascade? any open run rejects it (:deploy/has-instances).
   With :cascade? open runs are cancelled through the command service (:command), then the
   history of every run of its definitions is deleted in `:history-mode`. Throws :deploy/not-found."
  [{:keys [ds] :as svc} deployment-id {:keys [cascade? actor] :as opts}]
  (authz/check! :deployment/delete {:deployment-id (id/uuid->text deployment-id)})
  (when-not (get-deployment svc deployment-id)
    (throw (failure :deploy/not-found "no such deployment" {:deployment-id deployment-id})))
  (when cascade?
    (dotimes [_ 3]
      (when-let [rs (seq (filter :open (runs-of svc ds deployment-id)))]
        (authz/internal (cancel-open! svc rs actor)))))
  (run-tx svc #(delete-tx! svc % deployment-id opts)))
