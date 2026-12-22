;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.commands
  "POST /api/commands (DESIGN 8.4). `requests` are the request schemas; engine commands are built
   from them and checked against wf.schema.command. Later phases add their commands here."
  (:require [charred.api :as c]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [wf.authz.context :as authz]
            [wf.http.format :as fmt]
            [wf.http.nativebatch :as nbatch]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.build :as build]
            [wf.query.coerce :as coerce]
            [wf.schema.command :as schema]
            [wf.schema.event :as ev]
            [wf.schema.value :as v]
            [wf.service.access :as access]
            [wf.service.batch :as batch]
            [wf.service.cleanup :as cleanup]
            [wf.service.command :as cmd]
            [wf.service.correlate :as correlate]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.service.external :as external]
            [wf.service.history :as history]
            [wf.service.identity :as identity]
            [wf.service.instance :as instance]
            [wf.service.job :as job]
            [wf.service.note :as note]
            [wf.service.signal :as signal]
            [wf.service.task :as task])
  (:import (java.util Base64 Date UUID)))

;;; Schemas

(def ^:private Definition
  [:and
   [:map {:closed true}
    [:id {:optional true} :uuid]
    [:key {:optional true} :string]
    [:version {:optional true} [:int {:min 1}]]]
   [:fn {:error/message "needs :id or :key"} #(boolean (or (:id %) (:key %)))]])

(def ^:private Vars
  [:map-of :string
   [:and v/Input
    [:fn {:error/message "a file is given by its base64 :value"} #(not (:ref %))]]])

(defn- request
  [t & fields]
  [t (into [:map {:closed true} [:command [:= t]]] fields)])

(defn- one-of
  "A request that must name exactly one of the optional fields `ks`."
  [[t schema] & ks]
  [t [:and schema
      [:fn {:error/message (str "exactly one of " (str/join ", " (map #(str ":" (name %)) ks)))}
       #(= 1 (count (filter (partial contains? %) ks)))]]])

(def ^:private rule-fields
  [[:effect [:enum :global :grant :revoke]]
   [:user-id {:optional true} :string]
   [:group-id {:optional true} :string]
   [:resource-type (into [:enum] (sort (keys identity/resource-types)))]
   [:resource-id :string]
   [:permissions [:set (into [:enum] (sort identity/permissions))]]])

(def requests
  (into
   [:multi {:dispatch :command}]
   [(request :run/start
             [:definition Definition]
             [:business-key {:optional true} [:maybe :string]]
             [:start-element {:optional true} :string]
             [:variables {:optional true} Vars])
    (request :run/cancel [:run-id :uuid] [:reason {:optional true} :string])
    (request :run/modify
             [:run-id :uuid]
             [:instructions [:vector {:min 1} ev/ModifyInstruction]]
             [:skip-custom-listeners? {:optional true} :boolean]
             [:skip-io-mappings? {:optional true} :boolean]
             [:annotation {:optional true} [:maybe :string]])
    (request :run/restart
             [:definition Definition]
             [:run-ids [:vector {:min 1} :uuid]]
             [:instructions [:vector {:min 1} ev/ModifyInstruction]]
             [:initial-variables? {:optional true} :boolean]
             [:without-business-key? {:optional true} :boolean]
             [:skip-custom-listeners? {:optional true} :boolean]
             [:skip-io-mappings? {:optional true} :boolean])
    (request :run/migrate
             [:run-id :uuid]
             [:definition Definition]
             [:instructions [:vector {:min 1}
                             [:map {:closed true}
                              [:source :string] [:target :string]
                              [:update-event-trigger? {:optional true} :boolean]]]]
             [:variables {:optional true} Vars]
             [:skip-custom-listeners? {:optional true} :boolean]
             [:skip-io-mappings? {:optional true} :boolean]
             [:annotation {:optional true} [:maybe :string]])
    (one-of (request :run/suspend
                     [:run-id {:optional true} :uuid]
                     [:run-ids {:optional true} [:vector {:min 1} :uuid]]
                     [:definition {:optional true} Definition])
            :run-id :run-ids :definition)
    (one-of (request :run/activate
                     [:run-id {:optional true} :uuid]
                     [:run-ids {:optional true} [:vector {:min 1} :uuid]]
                     [:definition {:optional true} Definition])
            :run-id :run-ids :definition)
    (request :variables/set
             [:run-id {:optional true} :uuid]
             [:scope {:optional true} :uuid]
             [:task-id {:optional true} :uuid]
             [:local? {:optional true} :boolean]
             [:variables {:optional true} Vars]
             [:remove {:optional true} [:vector :string]])
    (request :task/claim [:task-id :uuid] [:user-id :string])
    (request :task/unclaim [:task-id :uuid])
    (request :task/assign [:task-id :uuid] [:user-id [:maybe :string]])
    (request :task/delegate [:task-id :uuid] [:user-id :string])
    (request :task/resolve [:task-id :uuid] [:variables {:optional true} Vars])
    (request :task/complete [:task-id :uuid] [:variables {:optional true} Vars])
    (request :task/update
             [:task-id :uuid]
             [:name [:maybe :string]]
             [:description [:maybe :string]]
             [:assignee [:maybe :string]]
             [:owner [:maybe :string]]
             [:delegation [:maybe [:enum "pending" "resolved"]]]
             [:priority :int]
             [:due [:maybe inst?]]
             [:follow-up [:maybe inst?]])
    (request :task/bpmn-error
             [:task-id :uuid]
             [:error-code [:string {:min 1}]]
             [:error-message {:optional true} [:maybe :string]]
             [:variables {:optional true} Vars])
    (request :task/escalate
             [:task-id :uuid]
             [:escalation-code [:string {:min 1}]]
             [:variables {:optional true} Vars])
    (request :task/create
             [:id {:optional true} [:string {:min 1}]]
             [:name {:optional true} [:maybe :string]]
             [:description {:optional true} [:maybe :string]]
             [:assignee {:optional true} [:maybe :string]]
             [:owner {:optional true} [:maybe :string]]
             [:priority {:optional true} :int]
             [:due {:optional true} [:maybe inst?]]
             [:follow-up {:optional true} [:maybe inst?]]
             [:parent-id {:optional true} :uuid])
    (request :task/delete [:task-id :uuid])
    (request :task/add-identity
             [:task-id :uuid]
             [:user-id {:optional true} [:string {:min 1}]]
             [:group-id {:optional true} [:string {:min 1}]]
             [:role {:optional true} [:string {:min 1}]])
    (request :task/remove-identity
             [:task-id :uuid]
             [:user-id {:optional true} [:string {:min 1}]]
             [:group-id {:optional true} [:string {:min 1}]]
             [:role [:string {:min 1}]])
    (request :note/add
             [:task-id :uuid]
             [:kind [:enum :comment :attachment]]
             [:text {:optional true} [:maybe :string]]
             [:name {:optional true} :string]
             [:type {:optional true} :string]
             [:url {:optional true} :string]
             [:content {:optional true} [:fn {:error/message "base64 content"} bytes?]]
             [:mime {:optional true} :string])
    (request :note/change [:note-id :uuid] [:text :string])
    (request :note/delete [:note-id :uuid])
    (request :message/correlate
             [:name :string]
             [:business-key {:optional true} :string]
             [:run-id {:optional true} :uuid]
             [:correlation-keys {:optional true} Vars]
             [:local-keys {:optional true} Vars]
             [:variables {:optional true} Vars]
             [:all? {:optional true} :boolean])
    (request :signal/deliver
             [:name :string]
             [:step-id {:optional true} :uuid]
             [:variables {:optional true} Vars])
    (request :conditions/evaluate
             [:variables {:optional true} Vars]
             [:business-key {:optional true} :string]
             [:definition {:optional true} Definition])
    (request :definition/suspend [:definition Definition] [:include-instances? {:optional true} :boolean])
    (request :definition/activate [:definition Definition] [:include-instances? {:optional true} :boolean])
    (request :definition/delete [:definition Definition] [:cascade? {:optional true} :boolean])
    (request :decision/evaluate [:definition Definition] [:variables {:optional true} Vars])
    (request :decision/set-history-time-to-live [:definition Definition] [:days [:int {:min 0}]])
    (request :deployment/delete [:deployment-id :uuid] [:cascade? {:optional true} :boolean])
    (request :job/set-retries [:job-id :uuid] [:retries [:int {:min 0 :max 100}]])
    (request :job/set-due-date [:job-id :uuid] [:due inst?])
    (request :job/set-priority [:job-id :uuid] [:priority :int])
    (one-of (request :job/suspend
                     [:job-id {:optional true} :uuid]
                     [:run-id {:optional true} :uuid]
                     [:job-definition-id {:optional true} :uuid]
                     [:definition {:optional true} Definition])
            :job-id :run-id :job-definition-id :definition)
    (one-of (request :job/activate
                     [:job-id {:optional true} :uuid]
                     [:run-id {:optional true} :uuid]
                     [:job-definition-id {:optional true} :uuid]
                     [:definition {:optional true} Definition])
            :job-id :run-id :job-definition-id :definition)
    (request :job/execute [:job-id :uuid])
    (request :batch/suspend [:batch-id :uuid])
    (request :batch/activate [:batch-id :uuid])
    (request :batch/delete [:batch-id :uuid] [:cascade? {:optional true} :boolean])
    (one-of (request :job-definition/suspend
                     [:job-definition-id {:optional true} :uuid]
                     [:definition {:optional true} Definition]
                     [:include-jobs? {:optional true} :boolean])
            :job-definition-id :definition)
    (one-of (request :job-definition/activate
                     [:job-definition-id {:optional true} :uuid]
                     [:definition {:optional true} Definition]
                     [:include-jobs? {:optional true} :boolean])
            :job-definition-id :definition)
    (request :job-definition/set-priority
             [:job-definition-id :uuid]
             [:priority [:maybe :int]]
             [:include-jobs? {:optional true} :boolean])
    (request :job-definition/set-retries [:job-definition-id :uuid] [:retries [:int {:min 0 :max 100}]])
    (request :job/delete [:job-id :uuid])
    (request :job/recalculate-due-date [:job-id :uuid] [:creation-based? {:optional true} :boolean])
    (request :incident/create
             [:run-id :uuid]
             [:step-id {:optional true} :uuid]
             [:incident-type [:string {:min 1}]]
             [:configuration {:optional true} [:maybe :string]]
             [:message {:optional true} [:maybe :string]])
    (request :operation/annotate [:op-id :uuid] [:annotation [:maybe :string]])
    (request :history/delete-run [:run-id :uuid])
    (request :history/delete-variable [:variable-id :uuid])
    (request :history/delete-decision [:decision-id :uuid])
    (request :history/delete-run-variables [:run-id :uuid])
    (request :history/set-removal-time
             [:kind [:enum :run :decision :batch]]
             [:ids [:vector {:min 1} :uuid]]
             [:removal-time {:optional true} inst?]
             [:clear? {:optional true} :boolean]
             [:hierarchical? {:optional true} :boolean])
    (request :history/cleanup)
    (request :definition/set-history-time-to-live [:definition Definition] [:days [:int {:min 0}]])
    (request :deployment/redeploy
             [:deployment-id :uuid]
             [:file-ids {:optional true} [:vector :uuid]]
             [:names {:optional true} [:vector :string]]
             [:source {:optional true} :string])
    (request :message/trigger [:step-id :uuid] [:name :string] [:variables {:optional true} Vars])
    (request :external-task/complete
             [:external-task-id :uuid] [:worker-id :string]
             [:variables {:optional true} Vars] [:local-variables {:optional true} Vars])
    (request :external-task/fail
             [:external-task-id :uuid] [:worker-id :string]
             [:message {:optional true} [:maybe :string]]
             [:details {:optional true} [:maybe :string]]
             [:retries {:optional true} [:int {:min 0}]]
             [:retry-timeout-ms {:optional true} [:int {:min 0}]]
             [:variables {:optional true} Vars] [:local-variables {:optional true} Vars])
    (request :external-task/bpmn-error
             [:external-task-id :uuid] [:worker-id :string]
             [:error-code [:string {:min 1}]]
             [:error-message {:optional true} [:maybe :string]]
             [:variables {:optional true} Vars])
    (request :external-task/lock [:external-task-id :uuid] [:worker-id :string] [:lock-ms [:int {:min 1}]])
    (request :external-task/extend-lock
             [:external-task-id :uuid] [:worker-id :string] [:lock-ms [:int {:min 1}]])
    (request :external-task/unlock [:external-task-id :uuid])
    (request :external-task/set-retries [:external-task-ids [:vector {:min 1} :uuid]] [:retries [:int {:min 0}]])
    (request :external-task/set-priority [:external-task-id :uuid] [:priority :int])
    [:batch/create nbatch/Create]
    (request :incident/resolve [:incident-id :uuid])
    (request :incident/annotate [:incident-id :uuid] [:annotation [:maybe :string]])
    (request :user/create [:user-id :string] [:first-name {:optional true} :string]
             [:last-name {:optional true} :string] [:email {:optional true} :string]
             [:password {:optional true} :string])
    (request :user/update [:user-id :string] [:first-name {:optional true} :string]
             [:last-name {:optional true} :string] [:email {:optional true} :string])
    (request :user/set-password [:user-id :string] [:password :string]
             [:authenticated-user-password {:optional true} :string])
    (request :user/delete [:user-id :string])
    (request :user/unlock [:user-id :string])
    (request :group/create [:group-id :string] [:name {:optional true} :string]
             [:type {:optional true} :string])
    (request :group/update [:group-id :string] [:name {:optional true} :string]
             [:type {:optional true} :string])
    (request :group/delete [:group-id :string])
    (request :membership/create [:user-id :string] [:group-id :string])
    (request :membership/delete [:user-id :string] [:group-id :string])
    (apply request :access-rule/create rule-fields)
    (apply request :access-rule/update [:access-rule-id :uuid] rule-fields)
    (request :access-rule/delete [:access-rule-id :uuid])]))

(def types (mapv first (drop 2 requests)))

(def ^:private valid-request? (m/validator requests))

;;; Input coercion

(def ^:private value-keys
  #{:type :value :raw :format :class :filename :mime :ref :size :encoding})

(defn- uuid-in
  [x]
  (if (string? x) (or (parse-uuid x) x) x))

(defn- kw-in
  [x]
  (if (string? x) (keyword x) x))

(defn- keywords
  [m]
  (update-keys m kw-in))

(defn- typed-form
  "x as a typed value map when it is written as one, else nil."
  [x]
  (when (map? x)
    (let [t (keywords x)
          type (kw-in (:type t))]
      (when (and (some #{type} v/types)
                 (every? value-keys (keys t))
                 (or (contains? t :value) (#{:null :file :object} type)))
        (assoc t :type type)))))

(defn- decode64
  [x]
  (if (string? x)
    (try (.decode (Base64/getDecoder) ^String x) (catch IllegalArgumentException _ x))
    x))

(defn- coerce-typed
  [{:keys [type value] :as t}]
  (case type
    :null (assoc t :value nil)
    :date (assoc t :value (or (coerce/->instant value) value))
    :bytes (cond-> t (string? value) (assoc :value (decode64 value)))
    :double (cond-> t (number? value) (assoc :value (double value)))
    (:short :integer :long) (cond-> t (int? value) (assoc :value (long value)))
    :file (cond-> t (contains? t :value) (-> (dissoc :value) (assoc :content (decode64 value))))
    t))

(defn- value-in
  "Typed value from a typed or a plain one."
  [x]
  (cond
    (typed-form x) (coerce-typed (typed-form x))
    (nil? x) {:type :null :value nil}
    (string? x) {:type :string :value x}
    (boolean? x) {:type :boolean :value x}
    (integer? x) (cond (<= Integer/MIN_VALUE x Integer/MAX_VALUE) {:type :integer :value (long x)}
                       (<= Long/MIN_VALUE x Long/MAX_VALUE) {:type :long :value (long x)}
                       :else x)
    (number? x) {:type :double :value (double x)}
    (or (inst? x) (instance? Date x)) {:type :date :value (coerce/->instant x)}
    (or (map? x) (vector? x)) {:type :json :value x}
    :else x))

(defn- vars-in
  [m]
  (if (map? m)
    (into {} (map (fn [[k x]] [(if (keyword? k) (subs (str k) 1) k) (value-in x)])) m)
    m))

(defn- instruction-in
  [i]
  (if (map? i)
    (let [i (keywords i)]
      (reduce (fn [i [k f]] (if (contains? i k) (update i k f) i))
              i {:kind kw-in :step-id uuid-in :ancestor uuid-in
                 :variables vars-in :local-variables vars-in}))
    i))

(def ^:private coercions
  {:command kw-in
   :run-ids #(if (sequential? %) (mapv uuid-in %) %)
   :task-id uuid-in :parent-id uuid-in :note-id uuid-in :kind kw-in :content decode64
   :follow-up #(if (string? %) (or (coerce/->instant %) %) %)
   :run-id uuid-in :step-id uuid-in :scope uuid-in :deployment-id uuid-in
   :definition #(if (map? %)
                  (let [d (keywords %)] (cond-> d (:id d) (update :id uuid-in)))
                  %)
   :variables vars-in :correlation-keys vars-in :local-keys vars-in
   :op-id uuid-in :variable-id uuid-in :decision-id uuid-in
   :ids #(if (sequential? %) (mapv uuid-in %) %)
   :external-task-id uuid-in
   :external-task-ids #(if (sequential? %) (mapv uuid-in %) %)
   :file-ids #(if (sequential? %) (mapv uuid-in %) %)
   :source-definition #(if (map? %) (let [d (keywords %)] (cond-> d (:id d) (update :id uuid-in))) %)
   :target-definition #(if (map? %) (let [d (keywords %)] (cond-> d (:id d) (update :id uuid-in))) %)
   :local-variables vars-in :removal-time #(if (string? %) (or (coerce/->instant %) %) %)
   :job-id uuid-in :batch-id uuid-in :job-definition-id uuid-in :incident-id uuid-in
   :due #(if (string? %) (or (coerce/->instant %) %) (if (inst? %) (coerce/->instant %) %))
   :access-rule-id uuid-in :effect kw-in :resource-type kw-in
   :permissions #(if (sequential? %) (set (map kw-in %)) %)
   :instructions #(if (sequential? %) (mapv instruction-in %) %)})

(defn parse
  "Validated request from decoded EDN or JSON."
  [body]
  (when-not (map? body) (fmt/fail 400 :command/invalid "A command is a map"))
  (let [c (reduce (fn [c [k f]] (if (contains? c k) (update c k f) c)) (keywords body) coercions)]
    (when-not (some #{(:command c)} types)
      (fmt/fail 400 :command/unknown (str "Unknown command " (pr-str (:command c)))
                {:command [(str "one of " types)]}))
    (when-not (valid-request? c)
      (fmt/fail 400 :command/invalid "Invalid command" (me/humanize (m/explain requests c))))
    c))

;;; Execution

(defn- definitions-of
  "Definition rows for a reference; a key alone means every version, latest first."
  [{:keys [definitions]} {i :id k :key n :version :as ref}]
  (let [rows (cond->> (if i
                        (some-> (definition/get-definition definitions (str i)) vector)
                        (definition/versions definitions k))
               k (filter #(= k (:model-key %)))
               n (filter #(= n (:version %))))]
    (when (empty? rows)
      (fmt/fail 404 :definition/not-found (str "No such definition: " (pr-str ref))))
    (vec rows)))

(defn- decision-definition
  "The row for a reference to a decision definition; a key alone means the latest version."
  [{:keys [definitions]} {i :id k :key n :version :as ref}]
  (or (first (cond->> (if i
                        (some->> (definition/get-of definitions "decision" (str i)) vector)
                        (definition/versions-of definitions "decision" k))
               k (filter #(= k (:model-key %)))
               n (filter #(= n (:version %)))))
      (fmt/fail 404 :definition/not-found (str "No such definition: " (pr-str ref)))))

(defn- engine!
  [{:keys [command]} run-id c actor]
  (let [c (cond-> c actor (assoc :actor actor))]
    (when-not (schema/valid? c)
      (fmt/fail 400 :command/invalid "Invalid command" (schema/explain c)))
    (let [r (cmd/execute! command run-id c)]
      {:op-id (:op-id r) :run {:run-id (:run-id r) :status (:run/status (:state r))}})))

(defn- result
  [r]
  (-> r
      (dissoc :variables :key :version :ended?)
      (cond-> (contains? r :ended?) (assoc :ended (:ended? r)))))

(defmulti ^:private perform (fn [_ c _] (:command c)))

(defmethod perform :run/start [svc {:keys [definition business-key start-element variables]} actor]
  (let [{:keys [definition-id suspended text model-key]} (first (definitions-of svc definition))]
    (authz/check! :run/start {:definition-key model-key})
    (when suspended
      (fmt/fail 409 :definition/suspended (str "Definition " text " is suspended")))
    (engine! svc nil (cond-> {:type :run/start :definition-id definition-id}
                       business-key (assoc :business-key business-key)
                       start-element (assoc :start-element start-element)
                       (seq variables) (assoc :variables variables))
             actor)))

(defmethod perform :run/cancel [svc {:keys [run-id reason]} actor]
  (engine! svc run-id (cond-> {:type :run/cancel} reason (assoc :reason reason)) actor))

(defmethod perform :run/modify [{:keys [instances]} {:keys [run-id] :as c} actor]
  (let [c (-> c (dissoc :command :run-id) (assoc :actor actor))]
    (when-not (schema/valid? (assoc c :type :run/modify))
      (fmt/fail 400 :command/invalid "Invalid command" (schema/explain (assoc c :type :run/modify))))
    (when-not (instance/modify! instances run-id c)
      (fmt/fail 404 :run/not-found (str "No open run " run-id)))
    {:run {:run-id run-id}}))

(defmethod perform :run/restart [{:keys [instances] :as svc} {:keys [definition run-ids] :as c} actor]
  (let [d (first (definitions-of svc definition))]
    (try
      {:runs (instance/restart! instances d (distinct run-ids)
                                (assoc (select-keys c [:instructions :initial-variables? :without-business-key?
                                                       :skip-custom-listeners? :skip-io-mappings?])
                                       :actor actor))}
      (catch clojure.lang.ExceptionInfo e
        (let [{:keys [type id status]} (ex-data e)]
          (case type
            :instance/restart-missing (fmt/fail 404 :run/not-found (str "No such run " id))
            :instance/restart-active (fmt/fail 409 :run/open (str "Run " id " is not finished"))
            :instance/restart-definition (fmt/fail 409 :run/other-definition
                                                   (str "Run " id " is of another definition"))
            :instance/definition-suspended (fmt/fail 409 :definition/suspended
                                                     (str "Definition " (:text d) " is suspended"))
            :engine/modification (fmt/fail status :run/instruction-failed (ex-message e))
            (throw e)))))))

(defmethod perform :run/migrate [{:keys [instances] :as svc} {:keys [run-id definition] :as c} actor]
  (let [{:keys [definition-id]} (first (definitions-of svc definition))
        c (-> c (dissoc :command :run-id :definition)
              (assoc :target-definition-id definition-id :actor actor))]
    (when-not (instance/migrate! instances run-id c)
      (fmt/fail 404 :run/not-found (str "No open run " run-id)))
    {:run {:run-id run-id}}))

(defn- open-run-ids
  "Ids of the open runs of the definition rows."
  [{:keys [ds engine]} rows]
  (into []
        (mapcat
         (fn [{:keys [definition-id]}]
           (loop [after nil acc []]
             (let [r (q/fetch! ds engine (authz/scoped {:entity :process-instance :style :native :open true
                                                        :filter {"definition-id" definition-id}
                                                        :limit build/max-limit :after after}))
                   acc (into acc (map :run-id) (:items r))]
               (if (:next r) (recur (:next r) acc) acc)))))
        rows))

(defn- suspend-runs!
  [{:keys [instances] :as svc} {:keys [run-id run-ids definition]} suspended? actor]
  (if run-id
    (engine! svc run-id {:type (if suspended? :run/suspend :run/activate)} actor)
    (let [ids (or run-ids (open-run-ids svc (definitions-of svc definition)))]
      (doseq [u ids] (instance/suspend! instances u suspended? actor))
      {:runs (count ids)})))

(defmethod perform :run/suspend [svc c actor] (suspend-runs! svc c true actor))
(defmethod perform :run/activate [svc c actor] (suspend-runs! svc c false actor))

(defn- task!
  [{:keys [tasks]} task-id c actor]
  (when-not (schema/valid? (assoc c :task-id task-id))
    (fmt/fail 400 :command/invalid "Invalid command" (schema/explain (assoc c :task-id task-id))))
  (let [r (task/execute! tasks task-id c actor)]
    (cond-> {:op-id (:op-id r)}
      (:run-id r) (assoc :run {:run-id (:run-id r) :status (:run/status (:state r))}))))

(defmethod perform :variables/set [svc {:keys [run-id scope task-id local? variables] rm :remove} actor]
  (let [c (cond-> {:type :variables/set :variables (or variables {})}
            scope (assoc :scope scope)
            local? (assoc :local? true)
            (seq rm) (assoc :remove rm))]
    (cond
      task-id (task! svc task-id c actor)
      run-id (engine! svc run-id c actor)
      :else (fmt/fail 400 :command/invalid "A :run-id or :task-id is needed"))))

;; the engine command has the request's fields; unclaim is a claim by nobody
(defn- task-command
  [svc {:keys [command task-id] :as c} actor]
  (let [c (-> c (dissoc :command :task-id) (assoc :type command))
        c (if (= :task/unclaim command) {:type :task/claim :user-id nil} c)]
    (task! svc task-id c actor)))

(doseq [t [:task/claim :task/unclaim :task/assign :task/delegate :task/resolve :task/complete
           :task/update :task/bpmn-error :task/escalate]]
  (.addMethod ^clojure.lang.MultiFn perform t task-command))

(defmethod perform :task/create [{:keys [tasks]} c actor]
  (let [t (task/create! tasks (-> (dissoc c :command :parent-id)
                                  (assoc :parent-id (some-> (:parent-id c) id/uuid->text)
                                         :due (coerce/->instant (:due c))
                                         :follow-up (coerce/->instant (:follow-up c))))
                        actor)]
    {:op-id (:op-id t) :task-id (:task-id t)}))

(defmethod perform :task/delete [{:keys [tasks]} {:keys [task-id]} actor]
  (select-keys (task/delete! tasks task-id actor) [:op-id]))

(defn- link
  [op {:keys [user-id group-id role] :as c}]
  (let [role (or role "candidate")]
    (when (or (= (some? user-id) (some? group-id))
              (and group-id (#{"assignee" "owner"} role)))
      (fmt/fail 400 :command/invalid "One :user-id or :group-id is needed; assignee and owner are users"))
    (cond-> {:command :task/link :task-id (:task-id c) :op op :role role}
      user-id (assoc :user-id user-id)
      group-id (assoc :group-id group-id))))

(defmethod perform :task/add-identity [svc c actor] (task-command svc (link :add c) actor))
(defmethod perform :task/remove-identity [svc c actor] (task-command svc (link :remove c) actor))

(defmethod perform :note/add [{:keys [tasks]} {:keys [task-id kind text content url] :as c} actor]
  (when-not (task/find-any tasks task-id)
    (throw (task/not-found (id/uuid->text task-id))))
  (when (if (= :comment kind) (nil? text) (not (or content url)))
    (fmt/fail 400 :command/invalid "A comment needs :text; an attachment :content or :url"))
  {:note-id (if (= :comment kind)
              (note/add-comment! tasks task-id {:message text} actor)
              (note/add-attachment! tasks task-id (assoc (select-keys c [:name :type :url :content :mime])
                                                         :description text :filename (:name c))
                                    actor))})

(defn- note!
  "The note, when the caller may change it: as in Camunda, attachments ask nothing."
  [tasks note-id]
  (let [n (or (note/note tasks note-id)
              (fmt/fail 404 :note/not-found (str "No such note: " note-id)))]
    (when (= "comment" (:kind n))
      (let [t (task/find-any tasks (:task-id n))]
        (authz/check! :task/claim {:task-id (:id t) :definition-key (:definition-key t)})))
    n))

(defmethod perform :note/change [{:keys [tasks]} {:keys [note-id text]} actor]
  (let [n (note! tasks note-id)]
    (when-not (= "comment" (:kind n))
      (fmt/fail 409 :note/not-a-comment "Only a comment has text to change"))
    (note/change-comment! tasks n text actor)
    {}))

(defmethod perform :note/delete [{:keys [tasks]} {:keys [note-id]} actor]
  (note/remove! tasks [(note! tasks note-id)] actor)
  {})

(defmethod perform :message/correlate [{:keys [correlate]} {:keys [run-id] :as c} _]
  {:results (mapv result (:results (correlate/correlate!
                                    correlate
                                    (cond-> (dissoc c :command)
                                      run-id (assoc :run-id-text (str run-id))))))})

(defmethod perform :signal/deliver [{:keys [correlate]} {n :name :keys [step-id variables]} _]
  {:results (mapv result (signal/signal! correlate {:name n :variables variables
                                                    :execution-id (some-> ^UUID step-id id/uuid->text)}))})

(defmethod perform :conditions/evaluate [{:keys [correlate] :as svc} {:keys [variables business-key] d :definition} _]
  (let [row (when d (first (definitions-of svc d)))]
    {:results (mapv result (signal/evaluate-conditions!
                            correlate {:variables (or variables {}) :business-key business-key
                                       :definition-id (:definition-id row)
                                       :definition-text (:text row)}))}))

(defn- suspend!
  [{:keys [definitions] :as svc} c suspended? actor]
  {:definitions (definition/set-suspended! definitions (definitions-of svc (:definition c)) suspended?
                                           {:include-instances? (:include-instances? c) :actor actor})})

(defmethod perform :definition/suspend [svc c actor] (suspend! svc c true actor))
(defmethod perform :definition/activate [svc c actor] (suspend! svc c false actor))

(defmethod perform :definition/delete [{:keys [definitions] :as svc} c actor]
  {:definitions (definition/delete! definitions (definitions-of svc (:definition c))
                                    {:cascade? (:cascade? c) :actor actor})})

(defmethod perform :decision/evaluate [{:keys [definitions] :as svc} {:keys [variables] d :definition} actor]
  (let [r (definition/evaluate! definitions (decision-definition svc d)
                                (update-vals variables :value) {:actor actor})]
    (-> r
        (select-keys [:op-id :decision-ids])
        (assoc :result (mapv (fn [row] (into {} (map (fn [[n t]] [(str (or n "null")) (:value t)])) row))
                             (:result r))))))

(defmethod perform :decision/set-history-time-to-live [{:keys [definitions] :as svc} {:keys [days] d :definition} actor]
  (definition/set-time-to-live! definitions (decision-definition svc d) days {:actor actor})
  {})

(defmethod perform :deployment/delete [{:keys [deploy]} {:keys [deployment-id cascade?]} actor]
  (let [r (deploy/delete! deploy deployment-id {:cascade? cascade? :actor actor})]
    {:op-id (:op-id r) :deployment-id deployment-id}))

(defn- done
  [_]
  {})

(defmethod perform :job/set-retries [{:keys [jobs]} {:keys [job-id retries]} actor]
  (done (job/set-retries! jobs job-id retries {:actor actor})))
(defmethod perform :job/set-due-date [{:keys [jobs]} {:keys [job-id due]} actor]
  (done (job/set-due-date! jobs job-id (coerce/->instant due) {:actor actor})))
(defmethod perform :job/set-priority [{:keys [jobs]} {:keys [job-id priority]} actor]
  (done (job/set-priority! jobs job-id priority {:actor actor})))
(defn- suspend-jobs!
  [{:keys [jobs] :as svc} {:keys [job-id run-id job-definition-id definition]} suspended? actor]
  (let [o {:actor actor}]
    (done (cond
            job-id (job/set-suspended! jobs job-id suspended? o)
            run-id (job/set-jobs-suspended! jobs {:run-id run-id} suspended? o)
            job-definition-id (job/set-jobs-suspended! jobs {:job-definition-id job-definition-id}
                                                       suspended? o)
            :else (job/set-jobs-suspended! jobs {:definition-ids (mapv :definition-id (definitions-of svc definition))}
                                           suspended? o)))))

(defmethod perform :job/suspend [svc c actor] (suspend-jobs! svc c true actor))
(defmethod perform :job/activate [svc c actor] (suspend-jobs! svc c false actor))
(defmethod perform :job/execute [{:keys [jobs]} {:keys [job-id]} _]
  (done (job/execute-now!
         jobs job-id
         (fn [^Throwable t]
           (throw (ex-info (or (not-empty (ex-message t)) (.getName (class t)))
                           {:type :job/failed}
                           t))))))

(defmethod perform :job/delete [{:keys [jobs]} {:keys [job-id]} actor]
  (done (job/delete-job! jobs job-id {:actor actor})))
(defmethod perform :job/recalculate-due-date [{:keys [jobs]} {:keys [job-id creation-based?]} actor]
  (done (job/recalculate-due-date! jobs job-id {:actor actor :creation-based? (not (false? creation-based?))})))
(defmethod perform :incident/create [{:keys [instances]} {:keys [run-id step-id] :as c} actor]
  (if-let [incident-id (instance/create-incident! instances (or step-id run-id)
                                                  (select-keys c [:incident-type :configuration :message]) actor)]
    {:incident-id incident-id}
    (fmt/fail 404 :command/not-found "No such run or step")))
(defmethod perform :operation/annotate [{:keys [history]} {:keys [op-id annotation]} actor]
  (done (history/annotate-operation! history op-id annotation {:actor actor})))
(defmethod perform :history/delete-run [{:keys [history]} {:keys [run-id]} actor]
  (done (history/delete-run! history run-id {:actor actor})))
(defmethod perform :history/delete-variable [{:keys [history]} {:keys [variable-id]} actor]
  (done (history/delete-variable! history variable-id {:actor actor})))
(defmethod perform :history/delete-decision [{:keys [history]} {:keys [decision-id]} actor]
  (done (history/delete-decision! history decision-id {:actor actor})))

(defmethod perform :history/delete-run-variables [{:keys [history]} {:keys [run-id]} actor]
  (done (history/delete-run-variables! history run-id {:actor actor})))

(defmethod perform :history/set-removal-time
  [{:keys [history]} {:keys [kind ids removal-time clear? hierarchical?]} actor]
  (authz/check! :batch/set-removal-time {})
  {:count (history/set-removal-time! history (mapv (fn [i] [kind i]) ids)
                                     {:actor actor :hierarchical? hierarchical?
                                      :how (cond removal-time (coerce/->instant removal-time)
                                                 clear? :cleared
                                                 :else :calculated)})})

(defmethod perform :history/cleanup [{:keys [cleanup]} _ _]
  (authz/require-admin!)
  (let [j (cleanup/run-job! cleanup)]
    {:job-id (:id j) :created-at (:created j) :due-at (:due j)}))

(defmethod perform :definition/set-history-time-to-live [{:keys [definitions] :as svc} {:keys [days] d :definition} actor]
  (let [row (first (definitions-of svc d))]
    (definition/set-process-time-to-live! definitions row days {:actor actor})
    {}))

(defmethod perform :deployment/redeploy
  [{:keys [deploy]} {:keys [deployment-id file-ids names source]} actor]
  (let [d (or (deploy/get-deployment deploy deployment-id)
              (fmt/fail 404 :deployment/not-found (str "No such deployment: " deployment-id)))
        all (deploy/resources deploy deployment-id)
        by-id (into {} (map (juxt :file-id identity)) all)
        by-name (into {} (map (juxt :name identity)) all)
        missing (concat (map #(str "id " %) (remove by-id file-ids))
                        (map #(str "name " %) (remove by-name names)))]
    (authz/check! :deployment/read {:deployment-id (id/uuid->text deployment-id)})
    (when (seq missing)
      (fmt/fail 404 :deployment/resource-not-found
                (str "The deployment does not contain the resources: " (str/join ", " missing))))
    (let [chosen (if (or (seq file-ids) (seq names))
                   (distinct (concat (map by-id file-ids) (map by-name names)))
                   all)
          r (deploy/deploy! deploy
                            {:name (:name d) :source source :actor actor
                             :resources (mapv (fn [f]
                                                (let [x (deploy/resource deploy deployment-id (:file-id f))]
                                                  {:name (:name f) :bytes (:content x)
                                                   :media-type (:media-type f)}))
                                              chosen)})]
      (cond-> {:deployment (:deployment r) :definitions (:definitions r)}
        (:op-id r) (assoc :op-id (:op-id r))))))

(defmethod perform :message/trigger [{:keys [instances]} {:keys [step-id name variables]} actor]
  (when-not (instance/trigger-message! instances step-id name variables actor)
    (fmt/fail 404 :subscription/not-found
              (str "Step " step-id " has no subscription to message " name)))
  {})

(defn- worker-vars
  [c]
  (select-keys c [:worker-id :variables :local-variables]))

(defmethod perform :external-task/complete [{:keys [external]} {:keys [external-task-id] :as c} actor]
  (done (external/complete! external external-task-id (worker-vars c) {:actor actor})))
(defmethod perform :external-task/fail [{:keys [external]} {:keys [external-task-id] :as c} actor]
  (done (external/fail! external external-task-id
                        (-> (worker-vars c)
                            (assoc :error-message (:message c) :error-details (:details c)
                                   :retries (:retries c) :retry-timeout-ms (:retry-timeout-ms c)))
                        {:actor actor})))
(defmethod perform :external-task/bpmn-error [{:keys [external]} {:keys [external-task-id] :as c} actor]
  (done (external/bpmn-error! external external-task-id
                              (select-keys c [:worker-id :error-code :error-message :variables])
                              {:actor actor})))
(defmethod perform :external-task/lock [{:keys [external]} {:keys [external-task-id worker-id lock-ms]} _]
  (done (external/lock! external external-task-id {:worker-id worker-id :lock-ms lock-ms})))
(defmethod perform :external-task/extend-lock [{:keys [external]} {:keys [external-task-id worker-id lock-ms]} _]
  (done (external/extend-lock! external external-task-id {:worker-id worker-id :lock-ms lock-ms})))
(defmethod perform :external-task/unlock [{:keys [external]} {:keys [external-task-id]} _]
  (done (external/unlock! external external-task-id)))
(defmethod perform :external-task/set-retries [{:keys [external]} {:keys [external-task-ids retries]} actor]
  (done (external/set-retries! external external-task-ids retries {:actor actor})))
(defmethod perform :external-task/set-priority [{:keys [external]} {:keys [external-task-id priority]} actor]
  (done (external/set-priority! external external-task-id priority {:actor actor})))

(defmethod perform :batch/create [{:keys [batches] :as svc} c actor]
  (let [definition-text (fn [ref]
                          (let [{:keys [definition-id model-key version]} (first (definitions-of svc ref))]
                            (id/definition-text model-key version definition-id)))
        {:keys [type items config]} (nbatch/spec c definition-text)
        b (batch/create! batches {:type type :items items :config (c/write-json-str config)
                                  :actor actor})]
    {:batch-id (:batch-id b)}))

(defmethod perform :batch/suspend [{:keys [batches]} {:keys [batch-id]} actor]
  (done (batch/suspend! batches batch-id true {:actor actor})))
(defmethod perform :batch/activate [{:keys [batches]} {:keys [batch-id]} actor]
  (done (batch/suspend! batches batch-id false {:actor actor})))
(defmethod perform :batch/delete [{:keys [batches]} {:keys [batch-id cascade?]} actor]
  (done (batch/delete! batches batch-id (boolean cascade?) {:actor actor})))

(defn- suspend-job-definition!
  [{:keys [jobs] :as svc} {:keys [job-definition-id include-jobs? definition]} suspended? actor]
  (let [o {:include-jobs? include-jobs? :actor actor}]
    (done (if job-definition-id
            (job/set-job-definition-suspended! jobs job-definition-id suspended? o)
            (doseq [u (mapcat #(job/job-definition-ids jobs %)
                              (mapv :definition-id (definitions-of svc definition)))]
              (job/set-job-definition-suspended! jobs u suspended? o))))))

(defmethod perform :job-definition/suspend [svc c actor] (suspend-job-definition! svc c true actor))
(defmethod perform :job-definition/activate [svc c actor] (suspend-job-definition! svc c false actor))
(defmethod perform :job-definition/set-priority
  [{:keys [jobs]} {:keys [job-definition-id priority include-jobs?]} actor]
  (done (job/set-job-definition-priority! jobs job-definition-id priority
                                          {:include-jobs? include-jobs? :actor actor})))
(defmethod perform :job-definition/set-retries [{:keys [jobs]} {:keys [job-definition-id retries]} actor]
  (done (job/set-job-definition-retries! jobs job-definition-id retries {:actor actor})))

(defmethod perform :incident/resolve [{:keys [jobs]} {:keys [incident-id]} actor]
  (done (job/resolve-incident! jobs incident-id {:actor actor})))
(defmethod perform :incident/annotate [{:keys [jobs]} {:keys [incident-id annotation]} actor]
  (done (job/annotate-incident! jobs incident-id annotation {:actor actor})))

(defmethod perform :user/create [{:keys [identity]} c actor]
  (done (access/create-user! identity (dissoc c :command) actor)))
(defmethod perform :user/update [{:keys [identity]} {:keys [user-id] :as c} actor]
  (done (access/update-user! identity user-id (dissoc c :command :user-id) actor)))
(defmethod perform :user/set-password [{:keys [identity]} c actor]
  (done (access/set-password! identity (:user-id c) (:password c) (:authenticated-user-password c)
                              actor)))
(defmethod perform :user/delete [{:keys [identity]} {:keys [user-id]} actor]
  (done (access/delete-user! identity user-id actor)))
(defmethod perform :user/unlock [{:keys [identity]} {:keys [user-id]} actor]
  (done (access/unlock-user! identity user-id actor)))
(defmethod perform :group/create [{:keys [identity]} c actor]
  (done (access/create-group! identity (dissoc c :command) actor)))
(defmethod perform :group/update [{:keys [identity]} {:keys [group-id] :as c} actor]
  (done (access/update-group! identity group-id (dissoc c :command :group-id) actor)))
(defmethod perform :group/delete [{:keys [identity]} {:keys [group-id]} actor]
  (done (access/delete-group! identity group-id actor)))
(defmethod perform :membership/create [{:keys [identity]} {:keys [user-id group-id]} actor]
  (done (access/add-membership! identity user-id group-id actor)))
(defmethod perform :membership/delete [{:keys [identity]} {:keys [user-id group-id]} actor]
  (done (access/remove-membership! identity user-id group-id actor)))

(defn- rule
  [c]
  (-> (dissoc c :command :effect :access-rule-id)
      (assoc :type (:effect c))
      (update :resource-type identity/resource-types)))

(defmethod perform :access-rule/create [{:keys [identity]} c actor]
  {:access-rule-id (access/create-rule! identity (rule c) actor)})
(defmethod perform :access-rule/update [{:keys [identity]} c actor]
  (done (access/update-rule! identity (:access-rule-id c) (rule c) actor)))
(defmethod perform :access-rule/delete [{:keys [identity]} c actor]
  (done (access/delete-rule! identity (:access-rule-id c) actor)))

(defn execute!
  "Runs a parsed request. `svc` has :command :definitions :correlate :deploy :identity :jobs :tasks
   services."
  [svc c actor]
  (perform svc c actor))
