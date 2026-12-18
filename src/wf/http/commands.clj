(ns wf.http.commands
  "POST /api/commands (DESIGN 8.4). `requests` are the request schemas; engine commands are built
  from them and checked against wf.schema.command. Later phases add their commands here."
  (:require [malli.core :as m]
            [malli.error :as me]
            [wf.authz.context :as authz]
            [wf.http.format :as fmt]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.schema.command :as schema]
            [wf.schema.value :as v]
            [wf.service.access :as access]
            [wf.service.command :as cmd]
            [wf.service.correlate :as correlate]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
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

(defn- request [t & fields]
  [t (into [:map {:closed true} [:command [:= t]]] fields)])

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
    (request :run/suspend [:run-id :uuid])
    (request :run/activate [:run-id :uuid])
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
    (request :job/suspend [:job-id :uuid])
    (request :job/activate [:job-id :uuid])
    (request :job/execute [:job-id :uuid])
    (request :job-definition/suspend [:job-definition-id :uuid] [:include-jobs? {:optional true} :boolean])
    (request :job-definition/activate [:job-definition-id :uuid] [:include-jobs? {:optional true} :boolean])
    (request :job-definition/set-priority
             [:job-definition-id :uuid]
             [:priority [:maybe :int]]
             [:include-jobs? {:optional true} :boolean])
    (request :job-definition/set-retries [:job-definition-id :uuid] [:retries [:int {:min 0 :max 100}]])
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

(defn- uuid-in [x]
  (if (string? x) (or (parse-uuid x) x) x))

(defn- kw-in [x] (if (string? x) (keyword x) x))

(defn- keywords [m] (update-keys m kw-in))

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

(defn- decode64 [x]
  (if (string? x)
    (try (.decode (Base64/getDecoder) ^String x) (catch IllegalArgumentException _ x))
    x))

(defn- coerce-typed [{:keys [type value] :as t}]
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

(defn- vars-in [m]
  (if (map? m)
    (into {} (map (fn [[k x]] [(if (keyword? k) (subs (str k) 1) k) (value-in x)])) m)
    m))

(def ^:private coercions
  {:command kw-in
   :task-id uuid-in :parent-id uuid-in :note-id uuid-in :kind kw-in :content decode64
   :follow-up #(if (string? %) (or (coerce/->instant %) %) %)
   :run-id uuid-in :step-id uuid-in :scope uuid-in :deployment-id uuid-in
   :definition #(if (map? %)
                  (let [d (keywords %)] (cond-> d (:id d) (update :id uuid-in)))
                  %)
   :variables vars-in :correlation-keys vars-in :local-keys vars-in
   :job-id uuid-in :job-definition-id uuid-in :incident-id uuid-in
   :due #(if (string? %) (or (coerce/->instant %) %) (if (inst? %) (coerce/->instant %) %))
   :access-rule-id uuid-in :effect kw-in :resource-type kw-in
   :permissions #(if (sequential? %) (set (map kw-in %)) %)})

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

(defn- engine! [{:keys [command]} run-id c actor]
  (let [c (cond-> c actor (assoc :actor actor))]
    (when-not (schema/valid? c)
      (fmt/fail 400 :command/invalid "Invalid command" (schema/explain c)))
    (let [r (cmd/execute! command run-id c)]
      {:op-id (:op-id r) :run {:run-id (:run-id r) :status (:run/status (:state r))}})))

(defn- result [r]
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

(defmethod perform :run/suspend [svc {:keys [run-id]} actor]
  (engine! svc run-id {:type :run/suspend} actor))

(defmethod perform :run/activate [svc {:keys [run-id]} actor]
  (engine! svc run-id {:type :run/activate} actor))

(defn- task! [{:keys [tasks]} task-id c actor]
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
(defn- task-command [svc {:keys [command task-id] :as c} actor]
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

(defn- link [op {:keys [user-id group-id role] :as c}]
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

(defn- suspend! [{:keys [definitions] :as svc} c suspended? actor]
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

(defn- done [_] {})

(defmethod perform :job/set-retries [{:keys [jobs]} {:keys [job-id retries]} actor]
  (done (job/set-retries! jobs job-id retries {:actor actor})))
(defmethod perform :job/set-due-date [{:keys [jobs]} {:keys [job-id due]} actor]
  (done (job/set-due-date! jobs job-id (coerce/->instant due) {:actor actor})))
(defmethod perform :job/set-priority [{:keys [jobs]} {:keys [job-id priority]} actor]
  (done (job/set-priority! jobs job-id priority {:actor actor})))
(defmethod perform :job/suspend [{:keys [jobs]} {:keys [job-id]} actor]
  (done (job/set-suspended! jobs job-id true {:actor actor})))
(defmethod perform :job/activate [{:keys [jobs]} {:keys [job-id]} actor]
  (done (job/set-suspended! jobs job-id false {:actor actor})))
(defmethod perform :job/execute [{:keys [jobs]} {:keys [job-id]} _]
  (done (job/execute-now! jobs job-id)))

(defn- suspend-job-definition! [{:keys [jobs]} {:keys [job-definition-id include-jobs?]} suspended? actor]
  (done (job/set-job-definition-suspended! jobs job-definition-id suspended?
                                           {:include-jobs? include-jobs? :actor actor})))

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

(defn- rule [c]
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
