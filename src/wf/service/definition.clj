;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.definition
  "Definition operations behind the compatible API (DESIGN 8.1): lookup, resources,
   suspension and deletion. Reads of lists go through wf.query; this ns holds what changes state
   and the few lookups the command side needs.

   Suspension is a :definition/suspension-set event on the definition's own stream, which also
   covers its job definitions and start timer jobs; jobs created later start out suspended. With
   :include-instances? every open run of the affected definitions also gets :run/suspend or
   :run/activate through the command service. Starting a suspended definition is refused here.
   Deletion hides the definition (:definition/hidden); with :cascade? open runs are cancelled and
   the history of every run of the definition is deleted in the :history-mode, as for a deployment.

   Decision and decision requirements definitions are looked up by kind. A standalone decision
   evaluation is one :decision stream holding a :decision/evaluated per decision evaluated; a
   history time to live change is a :definition/time-to-live-set on the definition's stream.

   Config (`service`): :ds :kind :command (wf.service.command) and as wf.service.deploy:
   :project! :notify! :clock :ids.

   Failures are ex-info with :type
     :definition/not-found       :definition-id or :key
     :definition/suspended       start of a suspended definition
     :definition/has-instances   delete without cascade; :count
     :definition/bad-request     :message"
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [wf.audit.chain :as chain]
            [wf.authz.context :as authz]
            [wf.bpmn.parse :as bpmn]
            [wf.dmn.eval :as dmn-eval]
            [wf.history.ttl :as ttl]
            [wf.id :as id]
            [wf.projection :as proj]
            [wf.projection.row :as proj-row]
            [wf.schema.event :as ev]
            [wf.service.command :as cmd]
            [wf.service.decision :as decision]
            [wf.service.deploy :as deploy]
            [wf.store.dialect :as dialect]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.removal :as removal]
            [wf.store.sql :as sql])
  (:import (java.sql SQLException)
           (java.time Instant)
           (java.time.temporal ChronoUnit)))

(def ^:private statements
  (memoize (fn [_kind]
             (into {} (map (fn [[n v]] [n (:fn v)])) (sql/file-statements "sql/common" "definition")))))

(defn service
  "Service map; see the namespace doc."
  [{:keys [kind] :as cfg}]
  (dialect/check-kind! kind)
  (merge {:project! proj/project!
          :notify! (fn [_])
          :clock #(Instant/now)
          :ids id/uuid7}
         cfg
         {:store (events/store kind) :stmts (statements kind)}))

(defn- q
  [{:keys [stmts]} tx name params]
  ((or (get stmts name) (throw (ex-info "Unknown statement" {:name name}))) tx params))

(defn- failure
  [type msg data]
  (ex-info msg (assoc data :type type)))

(defn- kebab
  [r]
  (into {} (map (fn [[k v]] [(keyword (str/replace (name k) "_" "-")) v])) r))

(def ^:private base deploy/base-period)

(defn- row
  [r]
  (when r
    (let [r (kebab r)]
      (assoc r :text (id/definition-text (:model-key r) (:version r) (:definition-id r))))))

;;; Lookup

(defn get-definition
  "Process definition row ({:definition-id :model-key :version :suspended :deployment-id :file-id
   :resource :text}) from API id text (`key:version:uuid` or a bare id), or nil."
  [{:keys [ds] :as svc} id-text]
  (let [{:keys [id] :as p} (id/parse-definition id-text)
        r (row (q svc ds :get-definition {:definition-id id :period base}))]
    (when (and r (id/prefix-ok? p {:key (:model-key r) :version (:version r)}))
      r)))

(defn versions
  "Rows of every version of a key, latest first."
  [{:keys [ds] :as svc} key]
  (mapv row (q svc ds :definitions-by-key {:key key :period base})))

(defn latest
  "Row of the latest version of a key, or nil."
  [svc key]
  (first (versions svc key)))

(defn get-of
  "Row of a \"decision\" or \"requirements\" definition from API id text, or nil."
  [{:keys [ds] :as svc} kind id-text]
  (let [{:keys [id] :as p} (id/parse-definition id-text)
        r (when id
            (row (q svc ds :get-definition-of-kind {:definition-id id :kind kind :period base})))]
    (when (and r (id/prefix-ok? p {:key (:model-key r) :version (:version r)}))
      r)))

(defn versions-of
  "Rows of every version of a decision or requirements key, latest first."
  [{:keys [ds] :as svc} kind key]
  (mapv row (q svc ds :definitions-of-kind-by-key {:key key :kind kind :period base})))

(defn latest-of
  "Row of the latest version of a decision or requirements key, or nil."
  [svc kind key]
  (first (versions-of svc kind key)))

(defn xml
  "Bytes of the BPMN or DMN resource of a definition, or nil."
  [{:keys [ds] :as svc} {:keys [file-id]}]
  (:content (q svc ds :get-definition-file {:file-id file-id :period base})))

(defn layout
  "Elements of a process definition that the resource's BPMNDI draws: {:id :type :name :bounds
   :waypoints :label}; empty without layout."
  [svc {:keys [model-key] :as row}]
  (let [m (some #(when (= model-key (:model/key %)) %) (bpmn/parse (xml svc row)))
        {:keys [shapes edges]} (:model/layout m)
        element (fn [[id g] source type]
                  (cond-> (assoc g :id id :type type)
                    (:name (source id)) (assoc :name (:name (source id)))))]
    (->> (concat (map #(element % (:elements m) (get-in m [:elements (key %) :type])) shapes)
                 (map #(element % (:flows m) :sequence-flow) edges))
         (sort-by :id)
         vec)))

(defn elements
  "{:elements :flows} of a process definition, with or without layout, each sorted by id.
   Elements are every flow node {:id :type :name :scope :attached-to}, flows are the sequence
   flows {:id :name :source :target}."
  [svc {:keys [model-key] :as row}]
  (let [m (some #(when (= model-key (:model/key %)) %) (bpmn/parse (xml svc row)))]
    {:elements (->> (:elements m)
                    (map (fn [[id e]]
                           (cond-> (assoc (select-keys e [:type :name :attached-to]) :id id)
                             (and (:scope e) (not= model-key (:scope e))) (assoc :scope (:scope e)))))
                    (sort-by :id)
                    vec)
     :flows (->> (vals (:flows m))
                 (map (fn [{:keys [id from to] n :name}]
                        (cond-> {:id id :source from :target to}
                          n (assoc :name n))))
                 (sort-by :id)
                 vec)}))

(def ^:private diagram-suffixes ["png" "jpg" "gif" "svg"])

(defn- stem
  [resource]
  (str/replace resource #"\.(bpmn20\.xml|bpmn|dmn11\.xml|dmn)$" ""))

(defn diagram-name
  "Name of the diagram resource among `names` for a BPMN resource and process key, by Camunda's
   convention (`base.key.png`, then `base.png`), or nil."
  [resource key names]
  (let [names (set names)
        base (stem resource)]
    (first (for [candidate [(str base "." key) base], ext diagram-suffixes
                 :let [n (str candidate "." ext)] :when (names n)]
             n))))

(defn diagram-names
  "{definition-id name-or-nil} for rows of definitions (any with :deployment-id :resource
   :model-key)."
  [{:keys [ds] :as svc} rows]
  (let [files (into {} (map (fn [d] [(:deployment-id d)
                                     (mapv kebab (q svc ds :deployment-file-names
                                                    {:deployment-id (:deployment-id d) :period base}))]))
                    (distinct (map #(select-keys % [:deployment-id]) rows)))]
    (into {} (map (fn [d] [(:definition-id d)
                           (diagram-name (:resource d) (:model-key d) (map :name (get files (:deployment-id d))))]))
          rows)))

(defn diagram
  "{:name :media-type :content} of the definition's diagram, or nil."
  [{:keys [ds] :as svc} {:keys [deployment-id resource model-key]}]
  (let [files (mapv kebab (q svc ds :deployment-file-names {:deployment-id deployment-id :period base}))]
    (when-let [n (diagram-name resource model-key (map :name files))]
      (let [f (first (filter #(= n (:name %)) files))]
        (assoc (kebab (q svc ds :get-definition-file {:file-id (:file-id f) :period base})) :name n)))))

(defn activity-statistics
  "[{:id process-step-id :instances n}] for the open steps of the given definitions."
  [{:keys [ds] :as svc} definition-ids]
  (if (empty? definition-ids)
    []
    (mapv (fn [r] {:id (:process_step_id r) :instances (long (:instances r))})
          (q svc ds :activity-statistics {:definition-ids (vec definition-ids)}))))

(defn step-incident-counts
  "{process-step-id n} of the open incidents of the given definitions."
  [{:keys [ds] :as svc} definition-ids]
  (if (empty? definition-ids)
    {}
    (into {}
          (map (fn [r] [(:process_step_id r) (long (:n r))]))
          (q svc ds :step-incident-counts {:definition-ids (vec definition-ids)}))))

(defn process-statistics
  "{definition-id {:instances n :suspended n :failed-jobs n :incidents [{:type :count}]}} of the
   open runs, those suspended, failed jobs (with `failed-jobs?`) and incidents (`incidents`: :all
   or :root, narrowed to `type`)."
  [{:keys [ds] :as svc} definition-ids {:keys [failed-jobs? incidents type]}]
  (if (empty? definition-ids)
    {}
    (let [ids (vec definition-ids)
          by (fn [stmt] (q svc ds stmt {:definition-ids ids}))
          zero {:instances 0 :suspended 0 :failed-jobs 0 :incidents []}
          m (reduce (fn [m r] (assoc-in m [(:definition_id r) :instances] (long (:n r))))
                    (zipmap ids (repeat zero))
                    (by :instance-counts))
          m (reduce (fn [m r] (assoc-in m [(:definition_id r) :suspended] (long (:n r)))) m
                    (by :suspended-counts))
          m (if failed-jobs?
              (reduce (fn [m r] (assoc-in m [(:definition_id r) :failed-jobs] (long (:n r)))) m
                      (by :failed-job-counts))
              m)]
      (if incidents
        (reduce (fn [m r]
                  (cond-> m
                    (or (nil? type) (= type (:type r)))
                    (update-in [(:definition_id r) :incidents] conj {:type (:type r) :count (long (:n r))})))
                m
                (by (if (= :root incidents) :root-incident-counts :incident-counts)))
        m))))

;;; Transactions

(defn micros
  ^Instant [^Instant t]
  (.truncatedTo t ChronoUnit/MICROS))

(defn- retryable?
  [^Throwable t]
  (loop [t t]
    (cond (nil? t) false
          (and (instance? SQLException t) (#{"40001" "23505"} (.getSQLState ^SQLException t))) true
          :else (recur (.getCause t)))))

(defn run-tx
  "Runs (f tx) in a transaction, retried twice on a serialization failure or a concurrent version."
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

(defn append!
  "Chains `decided` onto an existing stream; returns the stored events."
  [{:keys [store]} tx {:keys [kind id period root-id]} decided {:keys [now actor op-id]}]
  (loop [[d & more] decided
         prev (peek (events/stream-events store tx period id))
         out []]
    (if-not d
      out
      (let [e (chain/chain-event
               (:hash prev)
               (assoc d :stream/kind kind :stream/id id :seq (inc (or (:seq prev) 0))
                      :op-id op-id :actor actor :at now :recorded-at now :tenant-id nil
                      :root-id root-id))
            e (events/insert-event! store tx period e)]
        (recur more e (conj out e))))))

(defn- event-tx!
  "One transaction appending `decided` per definition stream: [[definition-id [Decided]] ...]."
  [{:keys [clock ids project!] :as svc} actor per-definition]
  (run-tx svc
          (fn [tx]
            (let [now (micros (clock))
                  op-id (ids)
                  ctx {:now now :actor actor :op-id op-id}
                  stored (into [] (mapcat (fn [[def-id decided]]
                                            (append! svc tx {:kind :definition :id def-id :period base}
                                                     decided ctx)))
                               per-definition)]
              (when (seq stored) (project! tx {:events stored}))
              {:op-id op-id :events stored}))))

;;; Decisions

(defn evaluate!
  "Evaluates a decision definition row against {name value} and records it. Returns
   {:op-id :result rows :decision-ids}. Throws ex-info :type :dmn/error."
  [{:keys [clock ids project! command store] :as svc} {:keys [definition-id model-key]} variables
   {:keys [actor]}]
  (authz/check! :decision/evaluate {:definition-key model-key})
  (-> (run-tx svc
              (fn [tx]
                (let [r (decision/evaluate-definition store tx definition-id variables
                                                      {:languages (:languages command)})
                      now (micros (clock))
                      op-id (ids)
                      history (mapv (fn [[hid data]]
                                      (let [at (ttl/removal-time
                                                now (:time_to_live (sql/call (:stmts store) :definition-ttl tx
                                                                             {:definition-id (:definition-id data)})))]
                                        [hid (cond-> data at (assoc :removal-time at))]))
                                    (dmn-eval/history r ids nil))
                      stored (append! svc tx {:kind :decision :id (ids) :period (proj-row/month-start now)}
                                      (mapv (fn [[id data]] (ev/decided :decision/evaluated data id))
                                            history)
                                      {:now now :actor actor :op-id op-id})]
                  (project! tx {:events stored})
                  {:op-id op-id :events stored :result (:result r) :decision-ids (mapv first history)})))
      (dissoc :events)))

(defn set-time-to-live!
  "Sets the history time to live in days of a decision definition row."
  [svc {:keys [definition-id model-key]} days {:keys [actor]}]
  (authz/check! :decision-definition/update {:definition-key model-key})
  (event-tx! svc actor [[definition-id [(ev/decided :definition/time-to-live-set
                                                    {:time-to-live (str days)})]]])
  nil)

(defn set-process-time-to-live!
  "Sets the history time to live in days of a process definition row. It applies to runs that end
   later."
  [svc {:keys [definition-id model-key]} days {:keys [actor]}]
  (authz/check! :process-definition/update {:definition-key model-key})
  (event-tx! svc actor [[definition-id [(ev/decided :definition/time-to-live-set
                                                    {:time-to-live (str days)})]]])
  nil)

;;; Suspension

(defn- run-ids
  [svc defs]
  (into [] (mapcat #(map :run_id (q svc (:ds svc) :open-runs-of-definition {:definition-id (:definition-id %)})))
        defs))

(defn- each-run!
  [{:keys [command]} run-ids command-type actor]
  (doseq [r run-ids]
    (try (authz/internal
          (cmd/execute! command r (cond-> {:type command-type} actor (assoc :actor actor))))
         (catch clojure.lang.ExceptionInfo e
           (when-not (#{:command/run-ended :command/not-found} (:type (ex-data e)))
             (throw e))))))

(defn set-suspended!
  "Suspends or activates definitions (rows from get-definition or versions). Returns the number of
   definitions whose state changed. opts: :include-instances? :actor."
  [svc defs suspended? {:keys [include-instances? actor]}]
  (doseq [{:keys [model-key]} defs]
    (authz/check! :process-definition/suspend {:definition-key model-key})
    (when include-instances?
      (authz/check! (if suspended? :run/suspend :run/activate)
                    {:run-id "*" :definition-key model-key})))
  (let [changed (remove #(= suspended? (boolean (:suspended %))) defs)
        ;; job definitions may differ from their definition, one at a time
        stale (filter (fn [d] (or (not= suspended? (boolean (:suspended d)))
                                  (q svc (:ds svc) :job-definitions-differing
                                     {:definition-id (:definition-id d) :suspended suspended?})))
                      defs)]
    (when (seq stale)
      (event-tx! svc actor (mapv (fn [d] [(:definition-id d)
                                          [(ev/decided :definition/suspension-set {:suspended suspended?})]])
                                 stale)))
    (when include-instances?
      (each-run! svc (run-ids svc defs) (if suspended? :run/suspend :run/activate) actor))
    (count changed)))

;;; Deletion

(defn- runs-of
  [svc defs]
  (into [] (mapcat (fn [d]
                     (map (fn [r] (-> (kebab r)
                                      (update :period #(if (instance? java.sql.Date %) (.toLocalDate ^java.sql.Date %) %))))
                          (q svc (:ds svc) :definition-runs {:definition-id (:definition-id d)}))))
        defs))

(defn delete!
  "Deletes definitions (rows). Without :cascade? any open run rejects it (:definition/has-instances,
   naming the first definition). With :cascade? open runs are cancelled, then the history of every
   run of the definitions is deleted in the service's :history-mode."
  [svc defs {:keys [cascade? actor]}]
  (doseq [{:keys [model-key]} defs]
    (authz/check! :process-definition/delete {:definition-key model-key}))
  (let [open #(filterv :open (runs-of svc defs))]
    (if cascade?
      (dotimes [_ 3]
        (when-let [rs (seq (open))]
          (each-run! svc (map :run-id rs) :run/cancel actor)))
      (doseq [d defs
              :let [n (count (run-ids svc [d]))]
              :when (pos? n)]
        (throw (failure :definition/has-instances "definition has running instances"
                        {:definition-id (:text d) :count n}))))
    (let [ids (:ids svc)
          mode (:history-mode svc :hide)]
      (run-tx svc
              (fn [tx]
                (let [now (micros ((:clock svc)))
                      op-id (ids)
                      ctx {:now now :actor actor :op-id op-id}
                      run-events (when cascade?
                                   (into [] (mapcat
                                             (fn [r]
                                               (append! svc tx {:kind :run :id (:run-id r) :period (:period r)
                                                                :root-id (:root-id r)}
                                                        [(ev/decided :history/deleted
                                                                     {:target-stream-id (:run-id r)
                                                                      :mode (removal/event-mode mode [])
                                                                      :seqs [] :reason "definition deleted"})]
                                                        ctx)))
                                         (runs-of svc defs)))
                      def-events (into [] (mapcat
                                           (fn [d]
                                             (append! svc tx {:kind :definition :id (:definition-id d) :period base}
                                                      [(ev/decided :definition/hidden {:deployment-id (:deployment-id d)})]
                                                      ctx)))
                                       defs)
                      stored (into run-events def-events)]
                  ((:project! svc) tx {:events stored})
                  (removal/enqueue! svc tx mode run-events)
                  {:op-id op-id
                   :events (into stored (deploy/resubscribe! svc tx (map :model-key defs) ctx))}))))
    (count defs)))
