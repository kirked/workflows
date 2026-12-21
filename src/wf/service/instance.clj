;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.instance
  "Process instance operations behind the compatible API (DESIGN 5.1, 8.1, 8.2): start, cancel,
   suspend, variables of a run or an execution, the activity instance tree. Lists and counts go
   through wf.query. Everything that changes a run is one command on the command service.

   An execution id is a step id (a token) or a run id (the process instance itself). Variables
   written 'locally' on a step that is not a scope land in the nearest enclosing scope (DESIGN 8.2),
   so reads of local variables use the same rule, from the run's stored state.

   Config (`service`): :ds :kind :command (wf.service.command).

   Failures are ex-info with :type
     :instance/definition-suspended  start of a suspended definition
     :instance/not-found             no open run or execution; :id
     :instance/restart-missing       no finished run to restart; :id
     :instance/restart-active        the run to restart is open; :id
     :instance/restart-definition    the run to restart is of another definition; :id :definition-id
   and, passed through from the command service and the engine, :command/* and :engine/* types."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.codec :as codec]
            [wf.engine.evolve :as evolve]
            [wf.id :as id]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.dialect :as dialect]
            [wf.store.events :as events]
            [wf.store.sql :as sql])
  (:import (java.time Instant)
           (java.util Base64)))

(def ^:private statements
  (memoize (fn [_kind]
             (into {} (map (fn [[n v]] [n (:fn v)])) (sql/file-statements "sql/common" "instance")))))

(defn service
  "Service map; see the namespace doc."
  [{:keys [kind ds] :as cfg}]
  (dialect/check-kind! kind)
  (merge cfg
         {:stmts (statements kind)
          :loader (deploy/model-loader kind)
          :models (atom {})
          :definitions (atom {})}))

(defn- q
  [{:keys [stmts ds]} name params]
  ((or (get stmts name) (throw (ex-info "Unknown statement" {:name name}))) ds params))

(defn- failure
  [type msg data]
  (ex-info msg (assoc data :type type)))

(defn- kebab
  [r]
  (when r (into {} (map (fn [[k v]] [(keyword (str/replace (name k) "_" "-")) v])) r)))

;;; Definitions and models

(defn definition-info
  "{definition-id {:key :version :text}} for the ids; cached, as definitions never change."
  [{:keys [definitions] :as svc} ids]
  (let [ids (distinct (remove nil? ids))
        missing (remove @definitions ids)]
    (when (seq missing)
      (swap! definitions into
             (map (fn [r] (let [r (kebab r)]
                            [(:definition-id r) {:key (:model-key r) :version (:version r)
                                                 :text (id/definition-text (:model-key r) (:version r)
                                                         (:definition-id r))}]))
                  (q svc :definition-keys {:definition-ids (vec missing)}))))
    (select-keys @definitions ids)))

(defn- model
  [{:keys [loader ds models]} definition-id]
  (or (get @models definition-id)
      (let [m (loader ds definition-id)]
        (swap! models (fn [c] (assoc (if (> (count c) 256) {} c) definition-id m)))
        m)))

(defn definition-model
  "Parsed model of a definition."
  [svc definition-id]
  (model svc definition-id))

;;; Elements

(defn model-elements
  "{process-step-id element} of the definition's model, as wf.engine keeps them."
  [svc definition-id]
  (:elements (model svc definition-id)))

;;; Values

(defn- unb64
  ^bytes [^String s]
  (.decode (Base64/getDecoder) s))

(defn row->value
  "Typed value (wf.schema.value shape; :json keeps only :raw) from the raw columns of a variable
   row: {:type \"integer\" :text-value :num-value :meta json-text :file-id}."
  [{:keys [type text-value num-value file-id] :as r}]
  (let [meta (some-> (:meta r) (json/read-json :key-fn keyword))]
    (case type
      "null" {:type :null :value nil}
      "boolean" {:type :boolean :value (= 1M (bigdec num-value))}
      ("short" "integer" "long") {:type (keyword type) :value (.longValue (bigdec num-value))}
      "double" {:type :double :value (.doubleValue (bigdec num-value))}
      "string" {:type :string :value text-value}
      "date" {:type :date :value (Instant/ofEpochMilli (.longValue (bigdec num-value)))}
      "bytes" {:type :bytes :value (unb64 text-value)}
      "json" {:type :json :raw text-value}
      "xml" {:type :xml :value text-value}
      "object" {:type :object :raw text-value :format (:format meta) :class (:class meta)}
      "file" (assoc (select-keys meta [:filename :mime :size :sha256 :encoding])
                    :type :file :ref file-id))))

;;; Commands

(defn- execute!
  [{:keys [command]} run-id c actor]
  (cmd/execute! command run-id (cond-> c actor (assoc :actor actor))))

(defn- run-ref
  [svc run-id]
  (or (some-> (q svc :get-run {:run-id run-id}) kebab)
      (throw (failure :instance/not-found "no such process instance" {:id run-id}))))

(defn start!
  "Starts a run of `definition` (a row of wf.service.definition with :definition-id :suspended
   :text). Returns {:run-id :status :events :variables} where :variables are the run scope's
   values after the start."
  [svc {:keys [definition-id suspended text model-key]} {:keys [business-key variables actor]}]
  (authz/check! :run/start {:definition-key model-key})
  (when suspended
    (throw (failure :instance/definition-suspended "definition is suspended" {:definition text})))
  (let [r (execute! svc nil (cond-> {:type :run/start :definition-id definition-id}
                              business-key (assoc :business-key business-key)
                              (seq variables) (assoc :variables variables))
                    actor)
        vs (reduce evolve/evolve-variables {} (:events r))]
    {:run-id (:run-id r) :status (:run/status (:state r)) :events (:events r)
     :variables (update-vals (get vs (:run-id r)) :value)}))

(defn cancel!
  "Cancels an open run (and so its history is closed as terminated externally)."
  [svc run-id {:keys [reason actor]}]
  (run-ref svc run-id)
  (execute! svc run-id (cond-> {:type :run/cancel} reason (assoc :reason reason)) actor)
  nil)

(defn suspend!
  "Suspends or activates an open run; false when there is none."
  [svc run-id suspended? actor]
  (if (q svc :get-run {:run-id run-id})
    (do (execute! svc run-id {:type (if suspended? :run/suspend :run/activate)} actor) true)
    false))

;;; Modification

(defn modify!
  "Modifies an open run with wf.schema.command's :run/modify fields (:instructions
   :skip-custom-listeners? :skip-io-mappings? :annotation); false when there is no such run. A
   failed instruction is ex-info :type :engine/modification with :status and :error-type; its
   message names the definition."
  [svc run-id {:keys [actor] :as c}]
  (when-let [r (some-> (q svc :get-run {:run-id run-id}) kebab)]
    (try
      (execute! svc run-id (assoc (select-keys c [:instructions :skip-custom-listeners? :skip-io-mappings?
                                                  :silent? :annotation])
                                  :type :run/modify)
                actor)
      (catch clojure.lang.ExceptionInfo e
        (if (= :engine/modification (:type (ex-data e)))
          (let [text (:text (get (definition-info svc [(:definition-id r)]) (:definition-id r)))]
            (throw (ex-info (str/replace (ex-message e) "{definition}" (str text)) (ex-data e) e)))
          (throw e))))
    true))

;;; Restart

(declare file)

(defn- file-input
  "A stored file as the inline input a start accepts; others unchanged."
  [svc v]
  (if-let [f (and (= :file (:type v)) (file svc (:ref v)))]
    (cond-> {:type :file :filename (:filename v) :content (:content f)}
      (:mime v) (assoc :mime (:mime v))
      (:encoding v) (assoc :encoding (:encoding v)))
    v))

(defn restart-variables
  "Typed variables to restart a finished run with: those set before its first step when
   `initial?`, else the last value of each name in any scope, as Camunda's history keeps them."
  [{:keys [command ds] :as svc} run-id initial?]
  (let [store (:store command)
        evs (events/stream-events store ds (:period (events/find-run store ds run-id)) run-id)
        gone (into #{} (comp (filter #(= :history/deleted (:type %))) (mapcat #(:seqs (:data %)))) evs)
        evs (remove #(contains? gone (:seq %)) evs)
        values (if initial?
                 (->> evs
                      (take-while #(not= :step/started (:type %)))
                      (filter #(= :variable/set (:type %)))
                      (map (fn [{:keys [data]}] [(:name data) (:value data)])))
                 (->> (reduce evolve/evolve-variables {} evs)
                      vals (mapcat identity)
                      (sort-by (comp :seq val))
                      (map (fn [[n v]] [n (:value v)]))))]
    (into {} (map (fn [[n v]] [n (file-input svc v)])) values)))

(defn restart!
  "Starts a new run of `definition` (a row of wf.service.definition) from each finished run in
   `run-ids`, one command each, in the order given, sharing one operation. The runs are all checked
   before the first starts. Options: :instructions (engine start instructions, as wf.http.modification
   makes them), :initial-variables? :without-business-key? :skip-custom-listeners? :skip-io-mappings?
   :actor. Returns [{:run-id new :restarted-from old}]. Failures as for start!, and a failed
   instruction is ex-info :type :engine/modification, as for modify!."
  [{:keys [command] :as svc} {:keys [definition-id model-key suspended text]} run-ids
   {:keys [instructions initial-variables? without-business-key? skip-custom-listeners?
           skip-io-mappings? actor]}]
  (authz/check! :history/read {:definition-key model-key})
  (let [rows (mapv (fn [rid]
                     (let [r (or (some-> (q svc :get-any-run {:run-id rid}) kebab)
                                 (throw (failure :instance/restart-missing "no such run" {:id rid})))]
                       (when (:open r)
                         (throw (failure :instance/restart-active "run is open" {:id rid})))
                       (when (not= definition-id (:definition-id r))
                         (throw (failure :instance/restart-definition "run is of another definition"
                                         {:id rid :definition-id (:definition-id r)})))
                       r))
                   run-ids)
        op-id ((:ids command))]
    (authz/check! :run/start {:definition-key model-key})
    (when suspended
      (throw (failure :instance/definition-suspended "definition is suspended" {:definition text})))
    (vec
     (map-indexed
      (fn [i {:keys [run-id business-key]}]
        (let [vars (restart-variables svc run-id initial-variables?)
              c (cond-> {:type :run/start :definition-id definition-id :instructions instructions
                         :restarted-from run-id :op-id op-id}
                  (and business-key (not without-business-key?)) (assoc :business-key business-key)
                  (seq vars) (assoc :variables vars)
                  (zero? i) (assoc :restart-count (count rows))
                  skip-custom-listeners? (assoc :skip-custom-listeners? true)
                  skip-io-mappings? (assoc :skip-io-mappings? true))]
          (try
            {:run-id (:run-id (execute! svc nil c actor)) :restarted-from run-id}
            (catch clojure.lang.ExceptionInfo e
              (if (= :engine/modification (:type (ex-data e)))
                (throw (ex-info (str/replace (ex-message e) "{definition}" (str text)) (ex-data e) e))
                (throw e))))))
      rows))))

;;; Migration

(defn run-definition
  "Definition id of an open run, or nil."
  [svc run-id]
  (:definition-id (some-> (q svc :get-run {:run-id run-id}) kebab)))

(defn migrate!
  "Migrates an open run to :target-definition-id (wf.schema.command's :run/migrate fields:
   :instructions :variables :skip-custom-listeners? :skip-io-mappings? :annotation); nil when there is
   no such run, else the run's source definition id. Failures as for modify!."
  [svc run-id {:keys [actor] :as c}]
  (when-let [r (some-> (q svc :get-run {:run-id run-id}) kebab)]
    (execute! svc run-id (assoc (select-keys c [:target-definition-id :instructions :variables
                                                :skip-custom-listeners? :skip-io-mappings?
                                                :silent? :annotation])
                                :type :run/migrate)
              actor)
    (:definition-id r)))

;;; Executions

(defn- scope-of
  "Nearest scope id of a step id in the run's stored state."
  [svc run-id step-id]
  (let [st (some-> (q svc :run-state {:run-id run-id}) :state (codec/decode-state :json))]
    (cond (contains? (:scopes st) step-id) step-id
          (contains? (:tokens st) step-id) (get-in st [:tokens step-id :scope])
          :else step-id)))

(defn scope-chain
  "scope-id and its enclosing scopes, nearest first, ending at the run."
  [svc run-id scope-id]
  (let [st (some-> (q svc :run-state {:run-id run-id}) :state (codec/decode-state :json))]
    (distinct (conj (vec (take-while some? (iterate #(get-in st [:scopes % :parent]) scope-id)))
                    run-id))))

(defn execution
  "Resolves an execution id: {:execution-id :run-id :scope-id :step?} or nil. A run id resolves to
   the process instance's own execution."
  [svc exec-id]
  (if-let [s (kebab (q svc :get-step {:step-id exec-id}))]
    {:execution-id exec-id :run-id (:run-id s) :scope-id (scope-of svc (:run-id s) exec-id) :step? true}
    (when-let [r (kebab (q svc :get-run {:run-id exec-id}))]
      {:execution-id exec-id :run-id exec-id :scope-id exec-id :step? false})))

(defn modify-variables!
  "Sets and removes variables of a run's scope. target: {:run-id :scope-id}; :set is {name typed}.
   :local? writes exactly in the target's scope instead of propagating."
  [svc {:keys [run-id scope-id]} {:keys [set remove local? actor]}]
  (execute! svc run-id (cond-> {:type :variables/set :scope scope-id :variables (or set {})}
                         (seq remove) (assoc :remove (vec remove))
                         local? (assoc :local? true))
            actor)
  nil)

(defn candidate-group-counts
  "[{:group-name :task-count}] over the unassigned tasks `task-ids`."
  [svc task-ids]
  (if (empty? task-ids)
    []
    (mapv (fn [r] {:group-name (:group_id r) :task-count (long (:n r))})
          (q svc :candidate-group-counts {:task-ids (vec task-ids)}))))

;;; Commands on an execution

(defn- leaf-step
  "The step an execution id names; a run id names its only innermost open step."
  [svc {:keys [execution-id run-id step?]}]
  (if step?
    execution-id
    (let [steps (mapv kebab (q svc :run-steps {:run-id run-id}))
          parents (into #{} (keep :parent-id) steps)
          leaves (remove #(contains? parents (:step-id %)) steps)]
      (when (= 1 (count leaves)) (:step-id (first leaves))))))

(defn signal-execution!
  "Signals the wait state an execution holds, with `variables`; false when there is no such
   execution or it holds none."
  [svc exec-id variables actor]
  (when-let [x (execution svc exec-id)]
    (when-let [step-id (leaf-step svc x)]
      (execute! svc (:run-id x) (cond-> {:type :step/complete :step-id step-id}
                                  (seq variables) (assoc :variables variables))
                actor)
      true)))

(defn trigger-message!
  "Delivers message `message-name` to the subscription of an execution. False when it has none."
  [svc exec-id message-name variables actor]
  (when-let [x (execution svc exec-id)]
    (when-let [step-id (leaf-step svc x)]
      (try
        (execute! svc (:run-id x) (cond-> {:type :message/correlate :name message-name :step-id step-id}
                                    (seq variables) (assoc :variables variables))
                  actor)
        true
        (catch clojure.lang.ExceptionInfo e
          (if (= :engine/no-such-subscription (:type (ex-data e))) false (throw e)))))))

(defn create-incident!
  "A custom incident on an execution's activity; returns its id. Failures: nil execution, or
   ex-info :instance/no-activity."
  [svc exec-id {:keys [incident-type configuration message]} actor]
  (when-let [x (execution svc exec-id)]
    (let [step-id (or (leaf-step svc x)
                      (throw (failure :instance/no-activity "execution has no activity" {:id exec-id})))
          r (execute! svc (:run-id x) (cond-> {:type :incident/create :execution-id step-id
                                               :incident-type incident-type}
                                        configuration (assoc :configuration configuration)
                                        message (assoc :message message))
                      actor)]
      (some #(when (and (= :incident/raised (:type %))) (get-in % [:data :incident-id])) (:events r)))))

;;; Reads

(defn variable
  "Raw row of a variable instance by id (kebab keys, :meta as JSON text), or nil."
  [svc variable-id]
  (kebab (q svc :get-variable {:variable-id variable-id})))

(defn file
  "{:name :media-type :content} of a stored file, or nil."
  [svc file-id]
  (kebab (q svc :get-stored-file {:file-id file-id})))

(defn step-process-steps
  "{step-id process-step-id} for open or closed steps."
  [svc step-ids]
  (if (empty? step-ids)
    {}
    (into {} (map (fn [r] [(:step_id r) (:process_step_id r)]))
          (q svc :step-process-steps {:step-ids (vec step-ids)}))))

;;; Activity instances

(def ^:private event-kind-types
  {:message "Message" :timer "Timer" :signal "Signal" :conditional "Conditional" :link "Link"
   :escalation "Escalation" :compensation "Compensation" :error "Error" :cancel "Cancel"})

(defn activity-type
  "Camunda's activityType of a model element."
  [{:keys [type event]}]
  (let [k (when-let [k (:kind event)] (get event-kind-types k))]
    (case type
      :start-event "startEvent"
      :end-event (case (:kind event)
                   :terminate "terminateEndEvent"
                   :compensation "compensationEndEvent"
                   :cancel "cancelEndEvent"
                   :error "errorEndEvent"
                   :escalation "escalationEndEvent"
                   :message "messageEndEvent"
                   :signal "signalEndEvent"
                   "noneEndEvent")
      :intermediate-catch-event (case (:kind event)
                                  :conditional "intermediateConditional"
                                  :timer "intermediateTimer"
                                  (str "intermediate" (or k "None") "Catch"))
      :intermediate-throw-event (str "intermediate" (or k "None") "Throw"
                                     (when-not (#{:signal :link} (:kind event)) "Event"))
      :boundary-event (str "boundary" (or k "None"))
      :sub-process "subProcess"
      :event-sub-process "subProcess"
      :transaction "transaction"
      (str/replace (name type) #"-(\w)" #(str/upper-case (second %))))))

(defn activity-tree
  "Tree of an open run's steps, or nil when no such run. Nodes have :step-id, :process-step,
   :type, :name, :incidents [{:incident-id :process-step}] and :children; the root has :run-id,
   :definition-id, :definition-text and :name. Armed boundary and event subprocess start events
   are not activities."
  [svc run-id]
  (when-let [r (kebab (q svc :get-run {:run-id run-id}))]
    (let [m (model svc (:definition-id r))
          steps (mapv kebab (q svc :run-steps {:run-id run-id}))
          incidents (mapv kebab (q svc :run-incidents {:run-id run-id}))
          el (fn [s] (get-in m [:elements (:process-step-id s)]))
          by-id (into {} (map (juxt :step-id identity)) steps)
          armed? (fn [s]
                   (let [{:keys [type scope]} (el s)]
                     (or (= :boundary-event type)
                         (= :event-based-gateway
                            (:type (el (by-id (:parent-id s)))))
                         (and (= :start-event type)
                              (= :event-sub-process (get-in m [:elements scope :type]))
                              (not= scope (:process-step-id (by-id (:parent-id s))))))))
          tokens (:tokens (some-> (q svc :run-state {:run-id run-id}) :state (codec/decode-state :json)))
          ;; a token parked behind an async job is a transition instance, not an activity instance
          async? (fn [s] (= :async (get-in tokens [(:step-id s) :waiting :kind])))
          shown (remove armed? steps)
          children (group-by :parent-id (remove async? shown))
          transitions (group-by :parent-id (filter async? shown))
          incidents-of (fn [s] (mapv #(select-keys % [:incident-id :process-step-id])
                                     (filter #(= (:step-id s) (:step-id %)) incidents)))
          node (fn node [s]
                 (let [e (el s)]
                   {:step-id (:step-id s) :process-step (:process-step-id s)
                    :type (if (:called-run-id s) "callActivity" (activity-type e))
                    :name (:name e)
                    :incidents (incidents-of s)
                    :children (mapv node (get children (:step-id s)))
                    :transitions (mapv (fn [t] {:step-id (:step-id t) :process-step (:process-step-id t)
                                                :type (activity-type (el t)) :name (:name (el t))
                                                :incidents (incidents-of t)})
                                       (get transitions (:step-id s)))}))
          info (get (definition-info svc [(:definition-id r)]) (:definition-id r))]
      {:run-id run-id :definition-id (:definition-id r) :definition-text (:text info)
       :name (:model/name m)
       :incidents (mapv #(select-keys % [:incident-id :process-step-id])
                        (filter #(nil? (:step-id %)) incidents))
       :children (mapv node (get children nil))
       :transitions (mapv (fn [t] {:step-id (:step-id t) :process-step (:process-step-id t)
                                   :type (activity-type (el t)) :name (:name (el t))
                                   :incidents (incidents-of t)})
                          (get transitions nil))})))
