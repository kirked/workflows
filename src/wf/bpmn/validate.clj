;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bpmn.validate
  "Semantic checks on parsed BPMN models (DESIGN 2.5, 4.2, 4.4). Never throws:
   every finding is data {:severity :code :id :loc :message ...}. Errors block
   deployment; warnings do not. Unknown bean methods are not checked here (the
   handler registry is)."
  (:require [clojure.string :as str]
            [wf.bpmn.parse :as parse]
            [wf.dmn.eval :as dmn-eval]
            [wf.el :as el]
            [wf.lang :as lang]))

;;; findings

(defn- finding
  [severity code owner msg & {:as extra}]
  (merge {:severity severity :code code :id (:id owner) :loc (:loc owner) :message msg} extra))

(defn- err
  [code owner msg & kvs]
  (apply finding :error code owner msg kvs))
(defn- warn
  [code owner msg & kvs]
  (apply finding :warning code owner msg kvs))

(defn- at
  [owner]
  (str (:id owner) (when-let [[l c] (:loc owner)] (str " (line " l ", column " c ")"))))

;;; unsupported constructs recorded by the parser

(def ^:private unsupported-text
  {:non-feel-script "scripts and conditions in languages other than FEEL are not supported"
   :complex-gateway "complex gateways are not supported"
   :cmmn-call "calls to CMMN cases are not supported"
   :async-signal "asynchronous signal events are not supported"
   :zeebe-extension "zeebe: extensions (Camunda 8) are not supported"
   :ad-hoc-sub-process "ad-hoc sub-processes are not supported"
   :standard-loop "standard loop characteristics are not supported"
   :unknown-element "unsupported BPMN element"
   :unsupported-listener-script "listener scripts in languages other than FEEL are not supported"})

(defn- unsupported-findings
  [model]
  (for [u (:unsupported model)]
    (err (keyword "unsupported" (name (:kind u))) u
         (str (unsupported-text (:kind u) "unsupported construct")
              (when-let [d (:detail u)] (str ": " d))
              " at " (at u)))))

(defn- connector-findings
  [model]
  (for [e (vals (:elements model))
        :let [{:keys [kind connector-id]} (:impl e)]
        :when (and (= :connector kind) (not= "http-connector" connector-id))]
    (err :unsupported/connector e
         (str (cond
                (= "soap-http-connector" connector-id)
                "soap-http-connector is not supported (use http-connector with an XML envelope as the payload)"
                connector-id (str "connector " connector-id " is not supported (only http-connector)")
                :else "connector has no connectorId")
              " at " (at e)))))

;;; expressions

(def ^:private external-java-call lang/external-java-call)

(defn- check-feel
  [owner text]
  (cond
    (str/blank? text) [(err :expr/empty owner (str "empty FEEL expression in " (at owner)))]
    :else
    (let [feel (lang/lookup nil :feel)
          r (lang/parse feel text)]
      (if-let [e (:error r)]
        [(err (if (str/starts-with? (str/triml text) "=") :expr/feel-leading-equals :expr/feel-parse)
              owner (str (:message e) " in " (at owner))
              :position (:position e) :text text)]
        (for [{call :name} (lang/check feel (:ok r))]
          (err :expr/feel-external-function owner
                (str "calls to external Java functions are not allowed: " call " in " (at owner))
                :text text))))))

(defn- check-juel
  [owner text]
  (let [juel (lang/lookup nil :juel)
        {:keys [ok error]} (lang/parse juel text)]
    (if error
      [(err :expr/juel-parse owner (str "unparseable JUEL: " (:message error) " in " (at owner))
            :text text)]
      (for [p (lang/check juel ok)]
        (err (keyword "expr" (str "juel-" (name (:problem p)))) owner
             (str "JUEL " (str/replace (name (:problem p)) "-" " ") ": "
                  (or (:name p) (:method p)) " in " (at owner))
             :detail p :text text)))))

(defn- exprs
  "Raw expressions and script impls reachable from x."
  [x]
  (cond
    (and (vector? x) (= :el/raw (first x))) [x]
    (and (map? x) (= :script (:kind x))) [x]
    (map? x) (mapcat exprs (vals x))
    (coll? x) (mapcat exprs x)))

(defn- check-script
  [owner s]
  (cond
    (:noop? s)
    [(warn :script/noop owner (str "script has no format and no code (no-op) in " (at owner)))]
    (= :feel (:language s))
    (cond
      (:text s) (check-feel owner (:text s))
      (:resource s) [(warn :script/resource-unchecked owner
                           (str "script resource not checked: " (:resource s) " in " (at owner)))]
      (= :script-task (:type owner))
      [(err :script/empty owner (str "script task without script in " (at owner)))])))

(defn- expr-findings
  [owner]
  (mapcat (fn [x]
            (if (map? x)
              (check-script owner x)
              (let [[_ lang text] x]
                (case lang
                  :juel (check-juel owner text)
                  :feel (if (str/starts-with? text "resource:")
                          [(warn :script/resource-unchecked owner
                                 (str "script resource not checked: " text " in " (at owner)))]
                          (check-feel owner text))
                  nil))))
          (exprs (dissoc owner :in :out))))

;;; language settings

(defn- uses
  "[language context] for every expression reachable from x."
  [x context]
  (cond
    (and (vector? x) (= :el/raw (first x))) [[(second x) context]]
    (and (map? x) (= :script (:kind x))) (when-not (:noop? x) [[(:language x) context]])
    (map? x) (mapcat (fn [[k v]]
                       (uses v (case k
                                 (:execution-listeners :task-listeners) :listener
                                 (:condition :completion-condition) (if (= :listener context)
                                                                      context
                                                                      :condition)
                                 context)))
                     x)
    (coll? x) (mapcat #(uses % context) x)))

(defn- user-uses
  [owner]
  (for [v (vals (:user owner))
        :when (and (string? v) (el/expression? v))]
    [:juel :mapping]))

(defn- language-findings
  [model settings]
  (for [owner (concat (vals (:elements model))
                      (vals (:flows model))
                      [{:id (:model/key model) :execution-listeners (:execution-listeners model)}])
        [language context] (distinct
                            (concat (uses (dissoc owner :in :out :impl) :mapping)
                                    (uses (:impl owner)
                                          (if (= :script-task (:type owner)) :script-task :mapping))
                                    (user-uses owner)))
        ;; unregistered languages are reported as unsupported
        :when (lang/lookup settings language)
        :let [why (lang/denial settings language context)]
        :when why]
    (err :language/not-allowed owner (str why " in " (at owner))
         :language language :context context)))

;;; structure

(def ^:private activity? #{:service-task :send-task :receive-task :user-task :business-rule-task
                           :manual-task :task :script-task :call-activity :sub-process :transaction})
(def ^:private gateway? #{:exclusive-gateway :parallel-gateway :inclusive-gateway
                          :event-based-gateway :complex-gateway})
(def ^:private container? #{:sub-process :transaction :event-sub-process})

(defn- scope-elements
  [model scope]
  (filter #(= scope (:scope %)) (vals (:elements model))))

(defn- flow-findings
  [model]
  (let [els (:elements model)]
    (concat
     (for [e (vals els) :when (str/starts-with? (:id e) "_anon_")]
       (err :element/missing-id e (str "element has no id at " (at e))))
     (for [[fid f] (:flows model)
           :let [src (get els (:from f)) dst (get els (:to f))]
           finding
           (concat
            (when (str/starts-with? fid "_anon_")
              [(err :flow/missing-id f (str "sequence flow has no id at " (at f)))])
            (cond
              (str/blank? (:from f)) [(err :flow/missing-source f (str "flow " (at f) " has no sourceRef"))]
              (nil? src) [(err :flow/dangling-source f
                               (str "flow " (at f) " refers to missing source " (:from f)))])
            (cond
              (str/blank? (:to f)) [(err :flow/missing-target f (str "flow " (at f) " has no targetRef"))]
              (nil? dst) [(err :flow/dangling-target f
                               (str "flow " (at f) " refers to missing target " (:to f)))])
            (when (and src dst (or (not= (:scope f) (:scope src)) (not= (:scope f) (:scope dst))))
              [(err :flow/crosses-scope f
                    (str "flow " (at f) " connects elements in different scopes"))]))]
       finding)
     (for [e (vals els)
           :when (:default e)
           :let [f (get (:flows model) (:default e))]
           :when (or (nil? f) (not= (:id e) (:from f)))]
       (err :flow/invalid-default e
            (str (at e) " has default flow " (:default e) " that is not one of its outgoing flows"))))))

(defn- scope-findings
  [model]
  (let [scopes (cons {:id (:model/key model) :type :process}
                     (filter #(container? (:type %)) (vals (:elements model))))]
    (mapcat
     (fn [s]
       (let [els (scope-elements model (:id s))
             starts (filter #(= :start-event (:type %)) els)
             ends (filter #(= :end-event (:type %)) els)
             label (if (= :process (:type s)) (str "process " (:id s)) (str (name (:type s)) " " (at s)))]
         (concat
          (cond
            (= :event-sub-process (:type s))
            (cond
              (not= 1 (count starts))
              [(err :scope/event-subprocess-start s (str label " needs exactly one start event"))]
              (= :none (:kind (:event (first starts))))
              [(err :scope/event-subprocess-start (first starts)
                    (str "start event of " label " needs an event definition"))])
            (empty? starts) [(err :scope/no-start-event s (str label " has no start event"))]
            (< 1 (count (filter #((if (= :process (:type s)) #{:none :timer} #{:none}) (:kind (:event %)))
                                starts)))
            [(err :scope/multiple-none-start s (str label " has more than one none or timer start event"))])
          (when (and (empty? ends) (seq els))
            [(warn :scope/no-end-event s (str label " has no end event (it ends implicitly)"))]))))
     scopes)))

(defn- node-findings
  [model]
  (let [flows (vals (:flows model))
        ins (group-by :to flows)
        outs (group-by :from flows)]
    (for [e (vals (:elements model))
          finding
          (case (:type e)
            :start-event (when (seq (ins (:id e)))
                           [(warn :start-event/incoming e (str "start event " (at e) " has incoming flows"))])
            :end-event (when (seq (outs (:id e)))
                         [(warn :end-event/outgoing e (str "end event " (at e) " has outgoing flows"))])
            :boundary-event (when (seq (ins (:id e)))
                              [(err :boundary/incoming e
                                    (str "boundary event " (at e) " cannot have incoming flows"))])
            nil)]
      finding)))

;;; gateways

(defn- gateway-findings
  [model]
  (let [els (:elements model)
        flow (:flows model)]
    (for [g (vals els)
          :when (gateway? (:type g))
          :let [out (keep flow (:out g))
                label (str (name (:type g)) " " (at g))]
          finding
          (case (:type g)
            (:exclusive-gateway :inclusive-gateway)
            (let [all-bare? (and (= :exclusive-gateway (:type g)) (> (count out) 1) (nil? (:default g))
                                 (every? #(nil? (:condition %)) out))]
              (concat
               (when (empty? out) [(warn :gateway/no-outgoing g (str label " has no outgoing flow"))])
               (when all-bare?
                 [(err :gateway/no-conditions g
                       (str label " has " (count out) " outgoing flows without conditions and no default"))])
               (when (and (> (count out) 1) (not all-bare?))
                 (for [f out :when (and (nil? (:condition f)) (not= (:id f) (:default g)))]
                   (warn :gateway/missing-condition f
                         (str label ": outgoing flow " (at f) " has no condition and is not the default"))))))
            :parallel-gateway
            (concat
             (when (empty? out) [(warn :gateway/no-outgoing g (str label " has no outgoing flow"))])
             (for [f out :when (:condition f)]
               (warn :gateway/ignored-condition f (str label ": condition on " (at f) " is ignored")))
             (when (:default g) [(warn :gateway/ignored-default g (str label " ignores its default flow"))]))
            :event-based-gateway
            (concat
             (when (empty? out) [(err :gateway/no-outgoing g (str label " has no outgoing flow"))])
             (for [f out :when (:condition f)]
               (err :gateway/condition-on-event-gateway f (str label ": flow " (at f) " must not have a condition")))
             (for [f out
                   :let [t (get els (:to f))]
                   :when (and t (not (or (= :receive-task (:type t))
                                         (and (= :intermediate-catch-event (:type t))
                                              (#{:message :signal :timer :conditional}
                                               (:kind (:event t)))))))]
               (err :gateway/invalid-event-target t
                    (str label ": target " (at t) " must be a message, signal, timer or "
                         "conditional catch event or a receive task"))))
            nil)]
      finding)))

;;; events

(def ^:private allowed-kinds
  {:start-event #{:none :message :timer :signal :conditional}
   :end-event #{:none :message :signal :error :escalation :terminate :compensation :cancel}
   :intermediate-catch-event #{:message :timer :signal :conditional :link}
   :intermediate-throw-event #{:none :message :signal :escalation :compensation :link}
   :boundary-event #{:message :timer :signal :conditional :error :escalation :compensation :cancel}})

(def ^:private subprocess-start-kinds #{:error :escalation :compensation})

(defn- definitions
  [e]
  (let [ev (:event e)]
    (if (= :multiple (:kind ev)) (:defs ev) (when ev [ev]))))

(defn- event-sub-scope
  "The scope that the event subprocess scope belongs to, or nil."
  [model scope]
  (let [e (get-in model [:elements scope])]
    (when (= :event-sub-process (:type e)) (:scope e))))

(defn- def-findings
  [model e d]
  (let [t (:type e)
        k (:kind d)
        throwing? (or (= :end-event t) (= :intermediate-throw-event t))
        scope (get-in model [:elements (:scope e)])]
    (concat
     (when-not (or ((allowed-kinds t #{}) k)
                   (and (= :start-event t) (subprocess-start-kinds k)
                        (= :event-sub-process (:type scope))))
       [(if (= :none k)
          (err :event/no-definition e (str (name t) " " (at e) " needs an event definition"))
          (err :event/invalid-definition e
               (str (name k) " event definition is not valid on " (name t) " " (at e))))])
     (case k
       :message
       (when (and (or (not throwing?) (:ref d)) (nil? (:name d)))
         [(err :event/message-ref e (str "message reference of " (at e) " does not resolve to a message"))])
       :signal
       (when (nil? (:name d))
         [(err :event/signal-ref e (str "signal reference of " (at e) " does not resolve to a named signal"))])
       :timer
       (when-not (or (:duration d) (:date d) (:cycle d))
         [(err :event/timer-incomplete e
               (str "timer of " (at e) " needs timeDuration, timeDate or timeCycle"))])
       :conditional
       (let [c (:condition d)]
         (when (or (nil? c) (and (= :el/lit (first c)) (str/blank? (second c))))
           [(err :event/condition-missing e (str "conditional event " (at e) " has no condition"))]))
       :error
       (when (and (= :end-event t) (nil? (:ref d)))
         [(err :event/error-ref e (str "error end event " (at e) " needs an errorRef"))])
       :escalation
       (when (and throwing? (nil? (:code d)))
         [(err :event/escalation-ref e
               (str "escalation of " (at e) " does not resolve to an escalation code"))])
       :compensation
       (when-let [a (:activity-ref d)]
         (let [target (get (:elements model) a)]
           (when-not (and target (activity? (:type target))
                        ;; an event subprocess acts for the scope around it
                          (some #(= (:scope target) %)
                                (take-while some? (iterate #(event-sub-scope model %) (:scope e)))))
             [(err :event/compensation-activity e
                   (str "compensation event " (at e) " refers to unknown activity " a))])))
       :link
       (when (nil? (:name d))
         [(err :event/link-name e (str "link event " (at e) " has no name"))])
       :cancel
       (case t
         :end-event (when (not= :transaction (:type scope))
                      [(err :event/cancel-scope e
                            (str "cancel end event " (at e) " must be inside a transaction"))])
         :boundary-event (let [target (get (:elements model) (:attached-to e))]
                           (when (and target (not= :transaction (:type target)))
                             [(err :event/cancel-scope e
                                   (str "cancel boundary event " (at e) " must be attached to a transaction"))]))
         nil)
       nil))))

(defn- link-findings
  [model]
  (let [links (for [e (vals (:elements model))
                    d (definitions e)
                    :when (and (= :link (:kind d)) (:name d))]
                [(:scope e) (second (:name d)) e])
        by (fn [type] (set (for [[s n e] links :when (= type (:type e))] [s n])))
        catches (by :intermediate-catch-event)
        throws (by :intermediate-throw-event)]
    (concat
     (for [[s n e] links
           :when (and (= :intermediate-throw-event (:type e)) (not (catches [s n])))]
       (err :event/link-unmatched e (str "link throw " (at e) " has no matching catch named " n)))
     (for [[s n e] links
           :when (and (= :intermediate-catch-event (:type e)) (not (throws [s n])))]
       (warn :event/link-unmatched e (str "link catch " (at e) " has no matching throw named " n))))))

(defn- event-findings
  [model]
  (concat
   (for [e (vals (:elements model))
         :when (allowed-kinds (:type e))
         finding
         (let [ds (definitions e)]
           (mapcat #(def-findings model e %) ds))]
     finding)
   (link-findings model)))

(defn- boundary-findings
  [model]
  (for [e (vals (:elements model))
        :when (= :boundary-event (:type e))
        :let [id (:attached-to e)
              target (get (:elements model) id)
              kind (:kind (:event e))]
        finding
        (cond
          (str/blank? id) [(err :boundary/no-attachment e (str "boundary event " (at e) " has no attachedToRef"))]
          (nil? target) [(err :boundary/missing-host e
                              (str "boundary event " (at e) " is attached to missing element " id))]
          (:compensation? target)
          [(err :boundary/compensation-host e
                (str "boundary event " (at e) " cannot be attached to compensation activity " id))]
          (not (activity? (:type target)))
          [(err :boundary/not-activity e
                (str "boundary event " (at e) " is attached to " (name (:type target)) " " id
                     ", which is not an activity"))]
          (not= (:scope e) (:scope target))
          [(err :boundary/other-scope e (str "boundary event " (at e) " is in a different scope than " id))]
          (and (#{:error :cancel :compensation} kind) (false? (:interrupting? e)))
          [(warn :boundary/non-interrupting-ignored e
                 (str (name kind) " boundary event " (at e) " is always interrupting"))])]
    finding))

;;; compensation and catch-all clashes

(defn- compensation-boundary?
  [e]
  (and (= :boundary-event (:type e)) (= :compensation (:kind (:event e)))))

(defn- escalation-clashes
  "Camunda allows one escalation catcher per code, and a catch-all only alone."
  [catchers label]
  (let [codes (map #(:code (:event %)) catchers)
        e (last (sort-by :loc catchers))
        bad (fn [what] [(err :event/escalation-duplicate e (str what " on " label))])]
    (cond
      (< 1 (count (filter str/blank? codes))) (bad "more than one escalation catch-all")
      (and (< 1 (count codes)) (some str/blank? codes)) (bad "escalation catch-all beside a coded catcher")
      (not= (count codes) (count (distinct codes))) (bad "more than one catcher of one escalation code"))))

(defn- compensation-findings
  [model]
  (let [els (:elements model)
        es (vals els)
        of-kind (fn [k] #(= k (:kind (:event %))))
        in-esp? #(= :event-sub-process (:type (els (:scope %))))
        esp-scope #(:scope (els (:scope %)))
        boundaries (group-by :attached-to (filter #(= :boundary-event (:type %)) es))
        esp-starts (filter #(and (= :start-event (:type %)) (in-esp? %)) es)]
    (concat
     (for [e es
           :when (and (compensation-boundary? e) (:handler e) (not (:compensation? (els (:handler e)))))]
       (err :boundary/compensation-handler e
            (str "compensation boundary " (at e) " must be associated with an isForCompensation activity")))
     (for [e es
           :when (and (:compensation? e) (some #(or (= (:id e) (:from %)) (= (:id e) (:to %)))
                                               (vals (:flows model))))]
       (err :activity/compensation-flow e
            (str "compensation activity " (at e) " cannot have sequence flows")))
     (for [[host bs] boundaries
           kind [:compensation :cancel]
           :let [same (sort-by :loc (filter (of-kind kind) bs))]
           :when (< 1 (count same))]
       (err :boundary/duplicate (second same)
            (str "more than one " (name kind) " boundary event on " host)))
     (mapcat (fn [[host bs]] (escalation-clashes (filter (of-kind :escalation) bs) host)) boundaries)
     (mapcat (fn [[scope starts]] (escalation-clashes starts scope))
             (group-by esp-scope (filter (of-kind :escalation) esp-starts)))
     (for [[scope starts] (group-by esp-scope (filter (of-kind :compensation) esp-starts))
           :let [[a b] (sort-by :loc starts)]
           [e why] [[b "is one too many"]
                    [(when-not (els scope) a) "is only supported in an embedded subprocess"]
                    [(when (some compensation-boundary? (boundaries scope)) a)
                     "cannot be combined with a compensation boundary on the same subprocess"]]
           :when e]
       (err :scope/compensation-event-subprocess e
            (str "compensation event subprocess " (at e) " " why)))
     (for [[_ starts] (group-by #(:condition (:event %))
                                (filter #(and (= :start-event (:type %)) (= (:model/key model) (:scope %))
                                              ((of-kind :conditional) %))
                                        es))
           :when (< 1 (count starts))]
       (err :start-event/duplicate-condition (second (sort-by :loc starts))
            "more than one conditional start event with the same condition")))))

;;; activities

(defn- loop-findings
  [e]
  (when-let [mi (:multi-instance e)]
    (concat
     (when-not (or (:cardinality mi) (:collection mi))
       [(err :activity/no-loop-size e
             (str "multi-instance " (at e) " needs loopCardinality or a collection"))])
     (when (seq (:outputs e))
       [(err :activity/loop-output e
             (str "camunda:outputParameter is not allowed on multi-instance " (at e)))]))))

(defn- call-findings
  [e]
  (let [{:keys [called-element binding version version-tag case-ref
                variable-mapping-class variable-mapping-delegate]} (:call e)
        bad (fn [code what] (err code e (str "call activity " (at e) " " what)))]
    (cond-> []
      (and (nil? called-element) (not case-ref)) (conj (bad :call/no-called-element "has no calledElement"))
      (or case-ref variable-mapping-class variable-mapping-delegate)
      (conj (bad :call/unsupported "uses caseRef or a variable mapping delegate, which are not supported"))
      (not (contains? #{nil "latest" "deployment" "version" "versionTag"} binding))
      (conj (bad :call/binding (str "has unknown calledElementBinding " binding)))
      (and (= "version" binding) (not version)) (conj (bad :call/binding "has no calledElementVersion"))
      (and (= "versionTag" binding) (not version-tag)) (conj (bad :call/binding "has no calledElementVersionTag")))))

(defn- decision-findings
  [e]
  (let [{:keys [kind binding version version-tag map-decision-result]} (:impl e)
        bad (fn [code what] (err code e (str (name (:type e)) " " (at e) " " what)))]
    (when (= :dmn kind)
      (cond-> []
        (not (contains? #{nil "latest" "deployment" "version" "versionTag"} binding))
        (conj (bad :decision/binding (str "has unknown decisionRefBinding " binding)))
        (and (= "version" binding) (not version))
        (conj (bad :decision/binding "has no decisionRefVersion"))
        (and (= "versionTag" binding) (not version-tag))
        (conj (bad :decision/binding "has no decisionRefVersionTag"))
        (and map-decision-result (not (dmn-eval/mappers map-decision-result)))
        (conj (bad :decision/mapper (str "has unknown mapDecisionResult " map-decision-result)))))))

(defn- activity-findings
  [model]
  (for [e (vals (:elements model))
        finding
        (concat
         (loop-findings e)
         (decision-findings e)
         (case (:type e)
          (:service-task :send-task :business-rule-task)
          (when (nil? (:impl e))
            [(err :task/no-implementation e
                  (str (name (:type e)) " " (at e) " needs class, delegateExpression, expression, type or decisionRef"))])
          :call-activity (call-findings e)
          :receive-task
          (when (and (:message e) (nil? (get-in e [:message :name])))
            [(err :event/message-ref e (str "message reference of " (at e) " does not resolve to a message"))])
          nil))]
    finding))

(defn- tag
  [model fs]
  (map #(assoc % :process (:model/key model)) fs))

;;; handler registry

(defn- delegate-ref
  "The handler name, when it is fixed."
  [{:keys [kind expr] :as impl}]
  (case kind
    :class (:class impl)
    :delegate-expression (second (re-matches #"\s*[$#]\{\s*([A-Za-z_]\w*)\s*\}\s*" (str (nth expr 2))))
    nil))

(defn handler-findings
  "Errors against a handler registry (wf.handlers): unknown bean methods, and detached handlers
   anywhere but on an asyncBefore activity."
  [model {:keys [beans delegates]}]
  (let [detached? #(= :detached (get-in delegates [(delegate-ref %) :mode]))
        process {:id (:model/key model) :execution-listeners (:execution-listeners model)}
        owners (concat (vals (:elements model)) (vals (:flows model)) [process])]
    (->> (concat
          (for [o owners
                [_ lang text] (filter vector? (exprs (dissoc o :in :out)))
                :when (= :juel lang)
                :let [ast (:ok (lang/parse (lang/lookup nil :juel) text))]
                :when ast
                p (el/check ast {:beans (or beans {})})
                :when (= :unknown-bean-method (:problem p))]
            (err :handler/unknown-bean-method o
                 (str "unknown bean method " (:bean p) "." (:method p) " in " (at o))))
          (for [o owners
                [impl ok?] (concat [[(:impl o) (and (:async-before? o) (activity? (:type o)))]]
                                   (for [l (concat (:execution-listeners o) (:task-listeners o))]
                                     [(:impl l) false]))
                :when (and (detached? impl) (not ok?))]
            (err :handler/detached-misplaced o
                 (str "detached handler " (delegate-ref impl)
                      " must be on an asyncBefore activity in " (at o)))))
         (tag model)
         vec)))

;;; entry points

(defn- model-findings
  [model settings]
  (if-not (:model/executable? model)
    [(warn :model/not-executable {:id (:model/key model)}
           (str "process " (:model/key model) " is not executable and is ignored"))]
    (concat (unsupported-findings model)
            (connector-findings model)
            (language-findings model settings)
            (flow-findings model)
            (scope-findings model)
            (node-findings model)
            (gateway-findings model)
            (event-findings model)
            (boundary-findings model)
            (compensation-findings model)
            (activity-findings model)
            (mapcat expr-findings (vals (:elements model)))
            (mapcat expr-findings (vals (:flows model)))
            (expr-findings {:id (:model/key model) :execution-listeners (:execution-listeners model)}))))

(defn findings
  "All findings for one model as a vector, sorted by line. Never throws.
   settings: the :languages config."
  ([model] (findings model nil))
  ([model settings]
   (try
     (->> (model-findings model settings) (tag model) (sort-by (juxt #(first (:loc %)) :code)) vec)
     (catch Throwable t
       [(assoc (err :validate/internal {:id (:model/key model)} (str "validator failed: " (ex-message t)))
               :process (:model/key model))]))))

(defn- split
  [fs]
  {:errors (filterv #(= :error (:severity %)) fs)
   :warnings (filterv #(= :warning (:severity %)) fs)})

(defn validate
  "{:errors [...] :warnings [...]} for one model, or a sequence of models."
  ([model-or-models] (validate model-or-models nil))
  ([model-or-models settings]
   (split (if (map? model-or-models)
            (findings model-or-models settings)
            (into [] (mapcat #(findings % settings)) model-or-models)))))

(defn validate-source
  "Parse BPMN bytes or a stream and validate every process, without throwing.
   Rejected or non-BPMN input becomes an :xml/rejected error. Adds :models."
  ([src] (validate-source src nil))
  ([src settings]
   (try
     (let [models (parse/parse src)]
       (assoc (validate models settings) :models models))
     (catch Throwable t
       (let [d (ex-data t)]
         {:errors [{:severity :error :code :xml/rejected :id nil :loc (:loc d)
                    :message (str "input rejected: " (ex-message t))
                    :reason (or (:reason d) (:type d))}]
          :warnings [] :models []})))))
