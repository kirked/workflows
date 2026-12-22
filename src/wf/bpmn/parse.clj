;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bpmn.parse
  "BPMN XML to model EDN (DESIGN 4.1, 4.2). Parses every element in the
   coverage table, including ones the engine cannot run; constructs that are
   rejected at deployment are recorded under :unsupported, never thrown.
   Expressions are placeholders: [:el/lit v] or [:el/raw lang text]."
  (:require [clojure.string :as str]
            [wf.xml :as xml]))

(def ^:private bpmn-ns "http://www.omg.org/spec/BPMN/20100524/MODEL")
(def ^:private camunda-nss #{"http://camunda.org/schema/1.0/bpmn" "http://activiti.org/bpmn"})
(def ^:private zeebe-ns "http://camunda.org/schema/zeebe/1.0")

;;; node access

(defn- bpmn?
  [n]
  (= bpmn-ns (first (:tag n))))
(defn- camunda?
  [n]
  (contains? camunda-nss (first (:tag n))))
(defn- lname
  [n]
  (second (:tag n)))

(defn- kids
  ([n] (:content n))
  ([n pred] (filter pred (:content n))))

(defn- bkids
  [n local]
  (filter #(and (bpmn? %) (= local (lname %))) (:content n)))
(defn- bkid
  [n local]
  (first (bkids n local)))
(defn- ckids
  [n local]
  (filter #(and (camunda? %) (= local (lname %))) (:content n)))
(defn- ckid
  [n local]
  (first (ckids n local)))

(defn- attr
  [n local]
  (get (:attrs n) ["" local]))
(defn- cattr
  [n local]
  (some #(get (:attrs n) [% local]) camunda-nss))

(defn- ext
  [n]
  (bkid n "extensionElements"))
(defn- cext
  "Camunda elements under extensionElements."
  [n local] (some-> (ext n) (ckids local)))

(defn- text
  [n]
  (some-> n :text str/trim not-empty))
(defn- bool
  [s default]
  (if (nil? s) default (= "true" (str/lower-case (str/trim s)))))
(defn- csv
  [s]
  (when s (->> (str/split s #",") (map str/trim) (remove empty?) vec)))

;;; expressions

(defn- juel-text?
  [s]
  (boolean (re-find #"[$#]\{" s)))

(defn- lang-kw
  [s]
  (case (some-> s str/trim str/lower-case)
    ("feel" "feel-scala") :feel
    ("juel" "" nil) :juel
    "groovy" :groovy
    ("javascript" "js" "ecmascript") :javascript
    :other))

(defn- lit-or-expr
  "Plain text is a literal; text containing ${...} or #{...} is JUEL."
  [s]
  (when (some? s)
    (if (juel-text? s) [:el/raw :juel s] [:el/lit s])))

(defn- juel
  [s]
  (when (some? s) [:el/raw :juel s]))

(defn- lang-expr
  [lang s]
  (let [l (lang-kw lang)]
    (if (= l :juel) (lit-or-expr s) [:el/raw l s])))

;;; parse context

(defn- note!
  [ctx kind node & [detail]]
  (swap! (:unsupported ctx) conj
         (cond-> {:kind kind :id (some-> node (attr "id")) :loc (:loc node)}
           detail (assoc :detail detail))))

(defn- noop-script?
  "No scriptFormat and nothing but blank lines and comments: Camunda deploys it and nothing runs."
  [lang body]
  (and (str/blank? lang)
       (str/blank? (-> (or body "")
                       (str/replace #"(?s)/\*.*?\*/" "")
                       (str/replace #"(?m)//.*$" "")))))

(defn- script-lang!
  [ctx node lang body]
  (when-not (or (= :feel (lang-kw lang)) (noop-script? lang body))
    (note! ctx :non-feel-script node (str "script language: " (or lang "none")))))

;;; extension elements

(defn- field-value
  [f]
  (cond
    (attr f "stringValue") [:el/lit (attr f "stringValue")]
    (attr f "expression") (juel (attr f "expression"))
    (ckid f "string") [:el/lit (text (ckid f "string"))]
    (ckid f "expression") (juel (text (ckid f "expression")))
    :else [:el/lit nil]))

(defn- field-list
  [fs]
  (vec (for [f fs] {:name (attr f "name") :value (field-value f)})))

(defn- script-node
  [ctx n]
  (let [lang (attr n "scriptFormat")
        resource (attr n "resource")]
    (script-lang! ctx n lang (text n))
    (cond-> {:kind :script :language (lang-kw lang) :format lang}
      (noop-script? lang (text n)) (assoc :noop? true)
      (text n) (assoc :text (text n))
      resource (assoc :resource resource))))

(declare timer-definition)

(defn- listener
  [ctx l]
  (let [impl (cond
               (attr l "class") {:kind :class :class (attr l "class")}
               (attr l "delegateExpression") {:kind :delegate-expression
                                              :expr (juel (attr l "delegateExpression"))}
               (attr l "expression") {:kind :expression :expr (juel (attr l "expression"))}
               (ckid l "script") (script-node ctx (ckid l "script"))
               :else {:kind :class :class nil})]
    (cond-> {:event (attr l "event") :impl impl}
      (attr l "id") (assoc :id (attr l "id"))
      (bkid l "timerEventDefinition") (assoc :timer (timer-definition (bkid l "timerEventDefinition")))
      (seq (ckids l "field")) (assoc :fields (field-list (ckids l "field"))))))

(defn- listeners
  [ctx n local]
  (some->> (cext n local) (mapv #(listener ctx %)) not-empty))

(defn- timer-definition
  [d]
  (let [t (or (bkid d "timeDuration") (bkid d "timeDate") (bkid d "timeCycle"))
        k ({"timeDuration" :duration "timeDate" :date "timeCycle" :cycle} (some-> t lname))]
    (cond-> {}
      t (assoc k (lit-or-expr (text t))))))

(defn- param-value
  [ctx p]
  (cond
    (ckid p "script")
    (let [s (ckid p "script")
          lang (attr s "scriptFormat")]
      (script-lang! ctx s lang (text s))
      (if-let [r (attr s "resource")]
        [:el/raw (lang-kw lang) (str "resource:" r)]
        [:el/raw (lang-kw lang) (or (text s) "")]))

    (ckid p "list")
    [:el/list (vec (for [v (kids (ckid p "list") camunda?)]
                     (if (= "list" (lname v)) [:el/list []] (lit-or-expr (text v)))))]

    (ckid p "map")
    [:el/map (into {} (for [e (ckids (ckid p "map") "entry")]
                        [(attr e "key") (lit-or-expr (text e))]))]

    :else (if-let [t (text p)] (lit-or-expr t) [:el/lit nil])))

(defn- params
  [ctx kind io]
  (not-empty (vec (for [p (ckids io kind)]
                    {:name (attr p "name") :value (param-value ctx p)}))))

(defn- io-params
  [ctx n kind]
  (some->> (first (cext n "inputOutput")) (params ctx kind)))

(defn- retry-cycle
  [n]
  (or (some-> (cattr n "failedJobRetryTimeCycle") lit-or-expr)
      (some-> (first (cext n "failedJobRetryTimeCycle")) text lit-or-expr)))

(defn- properties
  [n]
  (when-let [ps (first (cext n "properties"))]
    (not-empty (into {} (for [p (ckids ps "property")] [(attr p "name") (attr p "value")])))))

(defn- form
  [n]
  (let [fd (first (cext n "formData"))
        key (cattr n "formKey")
        props (cext n "formProperty")]
    (when (or key fd (seq props) (cattr n "formRef"))
      (cond-> {}
        key (assoc :key key)
        (cattr n "formRef") (assoc :ref (cattr n "formRef")
                                   :binding (cattr n "formRefBinding")
                                   :version (cattr n "formRefVersion"))
        fd (assoc :fields (vec (for [f (ckids fd "formField")]
                                 (cond-> {:id (attr f "id") :type (attr f "type")}
                                   (attr f "label") (assoc :label (attr f "label"))
                                   (attr f "defaultValue") (assoc :default (attr f "defaultValue"))))))
        (seq props) (assoc :properties (vec (for [p props]
                                              (cond-> {:id (attr p "id")}
                                                (attr p "name") (assoc :name (attr p "name"))
                                                (attr p "type") (assoc :type (attr p "type"))
                                                (attr p "variable") (assoc :variable (attr p "variable"))
                                                (attr p "default") (assoc :default (attr p "default"))))))))))

;;; task implementation

(defn- impl
  [ctx n]
  (let [cls (cattr n "class")
        de (cattr n "delegateExpression")
        ex (cattr n "expression")
        type (cattr n "type")
        conn (first (cext n "connector"))]
    (cond
      cls {:kind :class :class cls}
      de {:kind :delegate-expression :expr (juel de)}
      ex {:kind :expression :expr (juel ex)}
      (= "external" type) (cond-> {:kind :external :topic (lit-or-expr (cattr n "topic"))}
                            (cattr n "taskPriority") (assoc :priority (lit-or-expr (cattr n "taskPriority"))))
      (= "mail" type) {:kind :mail}
      (cattr n "decisionRef")
      (cond-> {:kind :dmn :decision-ref (lit-or-expr (cattr n "decisionRef"))}
        (cattr n "decisionRefBinding") (assoc :binding (cattr n "decisionRefBinding"))
        (cattr n "decisionRefVersion") (assoc :version (lit-or-expr (cattr n "decisionRefVersion")))
        (cattr n "decisionRefVersionTag") (assoc :version-tag (lit-or-expr (cattr n "decisionRefVersionTag")))
        (cattr n "decisionRefTenantId") (assoc :tenant-id (lit-or-expr (cattr n "decisionRefTenantId")))
        (cattr n "mapDecisionResult") (assoc :map-decision-result (cattr n "mapDecisionResult")))
      conn (let [io (ckid conn "inputOutput")
                 ins (some->> io (params ctx "inputParameter"))
                 outs (some->> io (params ctx "outputParameter"))]
             (cond-> {:kind :connector
                      :connector-id (some-> (ckid conn "connectorId") text)}
               ins (assoc :inputs ins)
               outs (assoc :outputs outs)))
      (some? type) {:kind :other :type type}
      :else nil)))

(defn- external-errors
  [defs n]
  (not-empty
   (vec (for [e (cext n "errorEventDefinition")
              :let [r (attr e "errorRef")]]
          (cond-> {:error-ref r
                   :error-code (get-in defs [:errors r])
                   :error-message (get-in defs [:error-messages r])}
            (attr e "expression") (assoc :expression (juel (attr e "expression")))
            (attr e "retryTimeCycle") (assoc :retry-cycle (attr e "retryTimeCycle")))))))

;;; events

(declare call-mapping)

(def ^:private event-def-tags
  {"messageEventDefinition" :message "timerEventDefinition" :timer
   "signalEventDefinition" :signal "conditionalEventDefinition" :conditional
   "errorEventDefinition" :error "escalationEventDefinition" :escalation
   "compensateEventDefinition" :compensation "cancelEventDefinition" :cancel
   "linkEventDefinition" :link "terminateEventDefinition" :terminate})

(defn- event-def
  [ctx d]
  (let [kind (event-def-tags (lname d))
        defs (:defs ctx)]
    (case kind
      :message (let [r (attr d "messageRef")]
                 {:kind :message :ref r :name (some-> (get-in defs [:messages r]) lit-or-expr)})
      :timer (assoc (timer-definition d) :kind :timer)
      :signal (let [r (attr d "signalRef")
                    in (not-empty (vec (map call-mapping (cext d "in"))))]
                (when (bool (cattr d "async") false) (note! ctx :async-signal d "camunda:async"))
                (cond-> {:kind :signal :ref r :name (some-> (get-in defs [:signals r]) lit-or-expr)}
                  in (assoc :in in)))
      :conditional (cond-> {:kind :conditional
                            :condition (let [c (bkid d "condition")]
                                         (lang-expr (some-> c (attr "language")) (or (text c) "")))}
                     (cattr d "variableName") (assoc :variable-name (cattr d "variableName"))
                     (cattr d "variableEvents") (assoc :variable-events (csv (cattr d "variableEvents"))))
      :error (let [r (attr d "errorRef")]
               (cond-> {:kind :error :ref r :code (get-in defs [:errors r])}
                 (get-in defs [:error-messages r]) (assoc :message (get-in defs [:error-messages r]))
                 (cattr d "errorCodeVariable") (assoc :error-code-variable (cattr d "errorCodeVariable"))
                 (cattr d "errorMessageVariable") (assoc :error-message-variable
                                                         (cattr d "errorMessageVariable"))))
      :escalation (let [r (attr d "escalationRef")]
                    (cond-> {:kind :escalation :ref r :code (get-in defs [:escalations r])}
                      (cattr d "escalationCodeVariable")
                      (assoc :escalation-code-variable (cattr d "escalationCodeVariable"))))
      :compensation (cond-> {:kind :compensation
                             :wait-for-completion? (bool (attr d "waitForCompletion") true)}
                      (attr d "activityRef") (assoc :activity-ref (attr d "activityRef")))
      :link {:kind :link :name (lit-or-expr (attr d "name"))}
      {:kind kind})))

(defn- event
  [ctx n]
  (let [ds (vec (for [d (kids n bpmn?) :when (event-def-tags (lname d))] (event-def ctx d)))]
    (case (count ds)
      0 {:kind :none}
      1 (first ds)
      {:kind :multiple :defs ds :parallel? (bool (attr n "parallelMultiple") false)})))

;;; multi-instance

(defn- multi-instance
  [n]
  (when-let [mi (bkid n "multiInstanceLoopCharacteristics")]
    (cond-> {:sequential? (bool (attr mi "isSequential") false)
             :exclusive? (bool (cattr mi "exclusive") true)}
      (cattr mi "collection") (assoc :collection (lit-or-expr (cattr mi "collection")))
      (cattr mi "elementVariable") (assoc :element-variable (cattr mi "elementVariable"))
      (text (bkid mi "loopDataInputRef"))
      (assoc :collection (lit-or-expr (text (bkid mi "loopDataInputRef"))))
      (bkid mi "inputDataItem") (assoc :element-variable (attr (bkid mi "inputDataItem") "name"))
      (retry-cycle mi) (assoc :retry-cycle (retry-cycle mi))
      (bkid mi "loopCardinality") (assoc :cardinality (lit-or-expr (text (bkid mi "loopCardinality"))))
      (bkid mi "completionCondition")
      (assoc :completion-condition
             (let [c (bkid mi "completionCondition")]
               (lang-expr (attr c "language") (or (text c) ""))))
      (bool (or (cattr mi "asyncBefore") (cattr mi "async")) false) (assoc :async-before? true)
      (bool (cattr mi "asyncAfter") false) (assoc :async-after? true))))

;;; call activity

(defn- call-mapping
  [m]
  (cond-> {}
    (attr m "source") (assoc :source (attr m "source"))
    (attr m "sourceExpression") (assoc :source-expression (juel (attr m "sourceExpression")))
    (attr m "target") (assoc :target (attr m "target"))
    (attr m "variables") (assoc :all? (= "all" (attr m "variables")))
    (attr m "local") (assoc :local? (bool (attr m "local") false))))

(defn- call
  [ctx n]
  (when (cattr n "caseRef") (note! ctx :cmmn-call n "caseRef"))
  (let [ins (cext n "in")
        bk (some #(when (attr % "businessKey") %) ins)]
    (cond-> {:called-element (lit-or-expr (attr n "calledElement"))
             :in (vec (map call-mapping (remove #(attr % "businessKey") ins)))
             :out (vec (map call-mapping (cext n "out")))}
      (cattr n "calledElementBinding") (assoc :binding (cattr n "calledElementBinding"))
      (cattr n "calledElementVersion") (assoc :version (lit-or-expr (cattr n "calledElementVersion")))
      (cattr n "calledElementVersionTag") (assoc :version-tag (lit-or-expr (cattr n "calledElementVersionTag")))
      (cattr n "calledElementTenantId") (assoc :tenant-id (lit-or-expr (cattr n "calledElementTenantId")))
      (cattr n "caseRef") (assoc :case-ref (lit-or-expr (cattr n "caseRef")))
      (cattr n "variableMappingClass") (assoc :variable-mapping-class (cattr n "variableMappingClass"))
      (cattr n "variableMappingDelegateExpression")
      (assoc :variable-mapping-delegate (juel (cattr n "variableMappingDelegateExpression")))
      bk (assoc :business-key (lit-or-expr (attr bk "businessKey"))))))

;;; elements

(def ^:private task-types
  {"serviceTask" :service-task "sendTask" :send-task "receiveTask" :receive-task
   "userTask" :user-task "businessRuleTask" :business-rule-task "manualTask" :manual-task
   "task" :task "scriptTask" :script-task "callActivity" :call-activity})

(def ^:private gateway-types
  {"exclusiveGateway" :exclusive-gateway "parallelGateway" :parallel-gateway
   "inclusiveGateway" :inclusive-gateway "eventBasedGateway" :event-based-gateway
   "complexGateway" :complex-gateway})

(def ^:private event-types
  {"startEvent" :start-event "endEvent" :end-event
   "intermediateCatchEvent" :intermediate-catch-event
   "intermediateThrowEvent" :intermediate-throw-event "boundaryEvent" :boundary-event})

(def ^:private ignored
  #{"documentation" "extensionElements" "laneSet" "dataObject" "dataObjectReference"
    "dataStoreReference" "textAnnotation" "group" "auditing" "monitoring"
    "property" "resourceRole" "ioSpecification" "dataInputAssociation"
    "dataOutputAssociation" "incoming" "outgoing" "category" "categoryValue"
    "multiInstanceLoopCharacteristics" "standardLoopCharacteristics"})

(declare parse-scope!)

(defn- anon-id
  [n]
  (let [[l c] (:loc n)] (str "_anon_" l "_" c)))

(defn- base
  [scope n type]
  (cond-> {:id (or (attr n "id") (anon-id n)) :type type :scope scope :loc (:loc n)
           :in [] :out []}
    (attr n "name") (assoc :name (attr n "name"))
    (attr n "default") (assoc :default (attr n "default"))))

(defn- common
  [ctx e n]
  (let [ins (io-params ctx n "inputParameter")
        outs (io-params ctx n "outputParameter")
        el (listeners ctx n "executionListener")
        tl (listeners ctx n "taskListener")
        fs (not-empty (field-list (cext n "field")))]
    (cond-> (assoc e :exclusive? (bool (cattr n "exclusive") true))
      (bool (or (cattr n "asyncBefore") (cattr n "async")) false) (assoc :async-before? true)
      (bool (cattr n "asyncAfter") false) (assoc :async-after? true)
      (cattr n "jobPriority") (assoc :job-priority (lit-or-expr (cattr n "jobPriority")))
      (retry-cycle n) (assoc :retry-cycle (retry-cycle n))
      ins (assoc :inputs ins)
      outs (assoc :outputs outs)
      el (assoc :execution-listeners el)
      tl (assoc :task-listeners tl)
      fs (assoc :fields fs)
      (properties n) (assoc :properties (properties n))
      (form n) (assoc :form (form n))
      (external-errors (:defs ctx) n) (assoc :error-event-definitions (external-errors (:defs ctx) n))
      (cattr n "resultVariable") (assoc :result-variable (cattr n "resultVariable"))
      (bool (attr n "isForCompensation") false) (assoc :compensation? true))))

(defn- user-props
  [n]
  (let [g (fn [k] (some-> (cattr n k) lit-or-expr))]
    (not-empty
     (cond-> {}
       (g "assignee") (assoc :assignee (g "assignee"))
       (g "candidateUsers") (assoc :candidate-users (g "candidateUsers"))
       (g "candidateGroups") (assoc :candidate-groups (g "candidateGroups"))
       (g "dueDate") (assoc :due-date (g "dueDate"))
       (g "followUpDate") (assoc :follow-up-date (g "followUpDate"))
       (g "priority") (assoc :priority (g "priority"))
       (g "formKey") (assoc :form-key (g "formKey"))
       (some-> (bkid n "documentation") text) (assoc :documentation (lit-or-expr (text (bkid n "documentation"))))))))

(defn- add-element!
  [ctx e]
  (swap! (:elements ctx) assoc (:id e) e))

(defn- parse-flow!
  [ctx scope n]
  (let [id (or (attr n "id") (anon-id n))
        ce (bkid n "conditionExpression")
        lang (some-> ce (attr "language"))
        ;; a flow listener needs no event: it is always "take"
        el (some->> (listeners ctx n "executionListener") (mapv #(assoc % :event "take")))]
    (when (and ce (not (#{:juel :feel} (lang-kw lang))))
      (note! ctx :non-feel-script n (str "condition language: " lang)))
    (swap! (:flows ctx) assoc id
           (cond-> {:id id :from (attr n "sourceRef") :to (attr n "targetRef")
                    :scope scope :loc (:loc n)}
             (attr n "name") (assoc :name (attr n "name"))
             ce (assoc :condition (lang-expr lang (or (text ce) "")))
             el (assoc :execution-listeners el)))))

(defn- with-mi
  [e n]
  (cond-> e (multi-instance n) (assoc :multi-instance (multi-instance n))))

(defn- parse-task
  [ctx scope n]
  (let [t (task-types (lname n))
        e (common ctx (base scope n t) n)
        e (case t
            :script-task
            (let [lang (attr n "scriptFormat")
                  sn (bkid n "script")]
              (script-lang! ctx n lang (text sn))
              (assoc e :impl (cond-> {:kind :script :language (lang-kw lang) :format lang}
                               (and (noop-script? lang (text sn)) (not (cattr n "resource"))) (assoc :noop? true)
                               (text sn) (assoc :text (text sn))
                               (cattr n "resource") (assoc :resource (cattr n "resource")))))
            :user-task (cond-> e (user-props n) (assoc :user (user-props n)))
            :call-activity (assoc e :call (call ctx n))
            :receive-task (cond-> e
                            (attr n "messageRef")
                            (assoc :message {:ref (attr n "messageRef")
                                             :name (some-> (get-in (:defs ctx) [:messages (attr n "messageRef")])
                                                           lit-or-expr)}))
            (cond-> e (impl ctx n) (assoc :impl (impl ctx n))))]
    (when (bkid n "standardLoopCharacteristics") (note! ctx :standard-loop n))
    (add-element! ctx (with-mi e n))))

(defn- message-impl
  "Camunda puts the implementation of a message throw event on its event definition."
  [ctx n]
  (when-let [d (bkid n "messageEventDefinition")]
    (when-let [i (impl ctx d)]
      (let [fs (not-empty (field-list (cext d "field")))
            rv (cattr d "resultVariable")]
        (cond-> {:impl i}
          fs (assoc :fields fs)
          rv (assoc :result-variable rv))))))

(defn- parse-event
  [ctx scope n]
  (let [t (event-types (lname n))
        i (impl ctx n)]
    (add-element!
     ctx
     (cond-> (assoc (common ctx (base scope n t) n) :event (event ctx n))
       (= t :boundary-event) (assoc :attached-to (attr n "attachedToRef")
                                    :interrupting? (bool (attr n "cancelActivity") true))
       (and (= t :start-event) (some? (attr n "isInterrupting")))
       (assoc :interrupting? (bool (attr n "isInterrupting") true))
       (cattr n "initiator") (assoc :initiator (cattr n "initiator"))
       i (assoc :impl i)
       (#{:end-event :intermediate-throw-event} t) (merge (message-impl ctx n))))))

(defn- parse-container
  [ctx scope n]
  (let [local (lname n)
        t (cond
            (= "transaction" local) :transaction
            (and (= "subProcess" local) (bool (attr n "triggeredByEvent") false)) :event-sub-process
            :else :sub-process)
        e (with-mi (common ctx (base scope n t) n) n)]
    (when (= "adHocSubProcess" local) (note! ctx :ad-hoc-sub-process n))
    (when (bkid n "standardLoopCharacteristics") (note! ctx :standard-loop n))
    (add-element! ctx e)
    (parse-scope! ctx (:id e) n)))

(defn- parse-element!
  [ctx scope n]
  (let [local (lname n)]
    (cond
      (= "sequenceFlow" local) (parse-flow! ctx scope n)
      (= "association" local) (swap! (:associations ctx) conj [(attr n "sourceRef") (attr n "targetRef")])
      (event-types local) (parse-event ctx scope n)
      (task-types local) (parse-task ctx scope n)
      (gateway-types local)
      (let [t (gateway-types local)]
        (when (= t :complex-gateway) (note! ctx :complex-gateway n))
        (add-element! ctx (cond-> (common ctx (base scope n t) n)
                            (= t :event-based-gateway)
                            (assoc :instantiate? (bool (attr n "instantiate") false)))))
      (#{"subProcess" "transaction" "adHocSubProcess"} local) (parse-container ctx scope n)
      (ignored local) nil
      :else (note! ctx :unknown-element n local))))

(defn- parse-scope!
  [ctx scope n]
  (doseq [c (kids n bpmn?)] (parse-element! ctx scope c)))

;;; zeebe scan

(defn- zeebe-scan
  [n id]
  (let [id (or (attr n "id") id)
        z-tag? (= zeebe-ns (first (:tag n)))
        z-attr? (some #(= zeebe-ns (first %)) (keys (:attrs n)))]
    (concat
     (when (or z-tag? z-attr?)
       [{:kind :zeebe-extension :id id :loc (:loc n)
         :detail (if z-tag? (lname n) "attribute")}])
     (mapcat #(zeebe-scan % id) (:content n)))))

;;; diagram interchange

(def ^:private di-ns "http://www.omg.org/spec/BPMN/20100524/DI")
(def ^:private dc-ns "http://www.omg.org/spec/DD/20100524/DC")
(def ^:private dd-ns "http://www.omg.org/spec/DD/20100524/DI")

(defn- tagged
  [n ns local]
  (filter #(= [ns local] (:tag %)) (:content n)))

(defn- coords
  "The named attributes of n as doubles, or nil unless all are finite numbers."
  [n ks]
  (let [vs (mapv #(some-> (attr n (name %)) parse-double) ks)]
    (when (every? #(and % (Double/isFinite %)) vs)
      (zipmap ks vs))))

(defn- bounds
  [n]
  (some-> (first (tagged n dc-ns "Bounds")) (coords [:x :y :width :height])))

(defn- label-bounds
  [n]
  (some-> (first (tagged n di-ns "BPMNLabel")) bounds))

(defn- layout
  "{bpmnElement {:bounds :label}} of shapes and {bpmnElement {:waypoints :label}} of edges."
  [root]
  (let [planes (for [d (tagged root di-ns "BPMNDiagram") p (tagged d di-ns "BPMNPlane")] p)
        part (fn [local geometry]
               (into {} (for [p planes
                              n (tagged p di-ns local)
                              :let [id (attr n "bpmnElement")
                                    g (when id (geometry n))]
                              :when g
                              :let [l (label-bounds n)]]
                          [id (cond-> g l (assoc :label l))])))]
    {:shapes (part "BPMNShape" #(when-let [b (bounds %)] {:bounds b}))
     :edges (part "BPMNEdge" (fn [n]
                               (let [ws (into [] (keep #(coords % [:x :y])) (tagged n dd-ns "waypoint"))]
                                 (when (next ws) {:waypoints ws}))))}))

(defn- with-layout
  [{:keys [elements flows] :as model} {:keys [shapes edges]}]
  (let [l (cond-> {}
            (some elements (keys shapes)) (assoc :shapes (select-keys shapes (keys elements)))
            (some flows (keys edges)) (assoc :edges (select-keys edges (keys flows))))]
    (cond-> model (seq l) (assoc :model/layout l))))

;;; entry

(defn- definitions-index
  [root]
  (letfn [(idx [local k] (into {} (for [m (bkids root local)] [(attr m "id") (attr m k)])))]
    {:messages (idx "message" "name")
     :signals (idx "signal" "name")
     :errors (idx "error" "errorCode")
     :error-messages (into {} (for [m (bkids root "error")] [(attr m "id") (cattr m "errorMessage")]))
     :escalations (idx "escalation" "escalationCode")}))

(defn- link-flows
  [elements flows]
  (let [add (fn [els k fid eid]
              (if (contains? els eid) (update-in els [eid k] conj fid) els))]
    (reduce (fn [els [fid f]] (-> els (add :out fid (:from f)) (add :in fid (:to f))))
            elements flows)))

(defn- link-handlers
  "A compensation boundary names its handler with an association."
  [elements associations]
  (reduce (fn [els [from to]]
            (if (and (= :compensation (get-in els [from :event :kind]))
                     (= :boundary-event (get-in els [from :type]))
                     (contains? els to))
              (assoc-in els [from :handler] to)
              els))
          elements associations))

(defn- parse-process
  [defs outside p]
  (let [ctx {:defs defs :elements (atom {}) :flows (atom (array-map)) :unsupported (atom [])
             :associations (atom [])}
        key (or (attr p "id") "_process")
        el (listeners ctx p "executionListener")]
    (parse-scope! ctx key p)
    (let [flows @(:flows ctx)]
      (cond-> {:model/key key
               :model/executable? (bool (attr p "isExecutable") false)
               :elements (link-handlers (link-flows @(:elements ctx) flows) @(:associations ctx))
               :flows flows
               :unsupported (vec (concat @(:unsupported ctx) (zeebe-scan p key) outside))}
        (attr p "name") (assoc :model/name (attr p "name"))
        (cattr p "historyTimeToLive") (assoc :model/history-ttl (cattr p "historyTimeToLive"))
        (cattr p "versionTag") (assoc :model/version-tag (cattr p "versionTag"))
        (cattr p "jobPriority") (assoc :model/job-priority (lit-or-expr (cattr p "jobPriority")))
        (cattr p "taskPriority") (assoc :model/task-priority (lit-or-expr (cattr p "taskPriority")))
        el (assoc :execution-listeners el)))))

(defn parse
  "Parse BPMN XML (bytes or InputStream) into a vector of models, one per
   process. The caller keeps the original bytes. Throws on hostile or
   ill-formed XML (see wf.xml) and when the root is not bpmn:definitions."
  ([src] (parse src nil))
  ([src opts]
   (let [root (xml/parse src opts)]
     (when-not (and (bpmn? root) (= "definitions" (lname root)))
       (throw (ex-info "root element is not BPMN definitions"
                       {:type ::not-bpmn :tag (:tag root) :loc (:loc root)})))
     (let [defs (definitions-index root)
           outside (vec (zeebe-scan (update root :content
                                            (fn [cs] (remove #(and (bpmn? %) (= "process" (lname %))) cs)))
                                    nil))
           di (layout root)]
       (mapv #(with-layout (parse-process defs outside %) di) (bkids root "process"))))))
