;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.dmn.parse
  "DMN XML to EDN (DESIGN 4.1, 4.3); no evaluation. Constructs the engine
   will not run are recorded under :unsupported and problems under :errors,
   both lists of {:kind :id :loc ...}; neither throws. Only hostile or
   non-DMN input throws (see wf.xml). FEEL and JUEL cells are pre-parsed to
   surface syntax errors; parsed forms are not kept, so the result is plain EDN."
  (:require [clojure.string :as str]
            [wf.el :as el]
            [wf.feel :as feel]
            [wf.xml :as xml]))

(def ^:private dmn-nss
  {"http://www.omg.org/spec/DMN/20151101/dmn.xml"   "1.1"
   "http://www.omg.org/spec/DMN/20151101/dmn11.xsd" "1.1"
   "http://www.omg.org/spec/DMN/20151101/dmn.xsd"   "1.1"
   "http://www.omg.org/spec/DMN/20180521/MODEL/"    "1.2"
   "http://www.omg.org/spec/DMN/20191111/MODEL/"    "1.3"
   "https://www.omg.org/spec/DMN/20191111/MODEL/"   "1.3"})

(def ^:private camunda-nss
  #{"http://camunda.org/schema/1.0/dmn" "http://camunda.org/schema/1.0/bpmn" "http://activiti.org/bpmn"})

(def ^:private hit-policies
  {"UNIQUE" :unique "ANY" :any "FIRST" :first "RULE ORDER" :rule-order
   "COLLECT" :collect "PRIORITY" :priority "OUTPUT ORDER" :output-order})

(def ^:private unsupported-policies #{:priority :output-order})

(def ^:private aggregations {"SUM" :sum "MIN" :min "MAX" :max "COUNT" :count})

;;; node access

(defn- dmn?
  [n]
  (contains? dmn-nss (first (:tag n))))
(defn- lname
  [n]
  (second (:tag n)))
(defn- kids
  [n local]
  (filter #(and (dmn? %) (= local (lname %))) (:content n)))
(defn- kid
  [n local]
  (first (kids n local)))
(defn- attr
  [n local]
  (get (:attrs n) ["" local]))
(defn- cattr
  [n local]
  (some #(get (:attrs n) [% local]) camunda-nss))
(defn- text
  [n]
  (some-> n :text str/trim not-empty))

(defn- type-ref
  "typeRef is an attribute on most elements and a child element on itemDefinition."
  [n]
  (or (attr n "typeRef") (text (kid n "typeRef"))))

;;; context

(defn- push!
  [ctx k kind node detail]
  (swap! (get ctx k) conj
         (cond-> {:kind kind :id (attr node "id") :loc (:loc node)}
           (seq detail) (merge detail))))

(defn- err!
  [ctx kind node & {:as detail}]
  (push! ctx :errors kind node detail))
(defn- unsup!
  [ctx kind node & {:as detail}]
  (push! ctx :unsupported kind node detail))

;;; expressions

(defn- lang-kw
  "Returns [kw raw]. Absent language is FEEL; juel is accepted; the rest are recorded."
  [raw]
  (let [l (some-> raw str/trim str/lower-case)]
    (cond
      (or (nil? l) (= "" l) (str/includes? l "feel")) [:feel raw]
      (= "juel" l) [:juel raw]
      :else [:other raw])))

(defn- check-cell!
  [ctx node cell kind]
  (let [{:keys [lang text]} cell]
    (when text
      (case lang
        :feel
        (let [r ((if (= kind :tests) feel/parse-unary-tests feel/parse-expression) text)]
          (when-let [e (:error r)]
            (err! ctx :feel-parse node :message (:message e) :position (:position e) :text text)))

        :juel
        (try (el/parse (if (el/expression? text) text (str "${" text "}")))
             (catch clojure.lang.ExceptionInfo e
               (err! ctx :el-parse node :message (ex-message e) :text text)))

        (unsup! ctx :expression-language node
                :language (:language cell) :text text)))))

(defn- cell
  "Expression cell from an element holding a <text> child. `owner` carries
   expressionLanguage; `dflt` is the definitions-level default."
  [ctx owner dflt kind]
  (let [t (kid owner "text")
        [lang raw] (lang-kw (or (attr owner "expressionLanguage") dflt))
        c (cond-> {:text (text t) :lang lang :loc (:loc (or t owner))}
            (= :other lang) (assoc :language raw))]
    (check-cell! ctx (or t owner) c kind)
    c))

;;; item definitions

(defn- item-definition
  [ctx n]
  (cond-> {:name (attr n "name") :id (attr n "id") :loc (:loc n)
           :collection? (= "true" (attr n "isCollection"))}
    (type-ref n) (assoc :type-ref (type-ref n))
    (some-> (kid n "allowedValues") (kid "text") text) (assoc :allowed-values (-> n (kid "allowedValues") (kid "text") text))
    (seq (kids n "itemComponent")) (assoc :components (mapv #(item-definition ctx %) (kids n "itemComponent")))))

;;; decision table

(defn- allowed
  [n tag]
  (some-> (kid n tag) (kid "text") text))

(defn- require-id!
  [ctx n]
  (when (str/blank? (attr n "id"))
    (err! ctx :missing-id n :element (lname n))))

(defn- parse-input
  [ctx dflt n]
  (require-id! ctx n)
  (let [ie (kid n "inputExpression")]
    (cond-> {:id (attr n "id") :label (attr n "label") :loc (:loc n)
             :expr (if ie (cell ctx ie dflt :expr) {:text nil :lang :feel :loc (:loc n)})}
      (and ie (type-ref ie)) (assoc :type-ref (type-ref ie))
      (allowed n "inputValues") (assoc :allowed-values (allowed n "inputValues"))
      (not-empty (cattr n "inputVariable")) (assoc :input-variable (cattr n "inputVariable")))))

(defn- parse-output
  [ctx n]
  (require-id! ctx n)
  (cond-> {:id (attr n "id") :label (attr n "label") :name (attr n "name") :loc (:loc n)}
    (type-ref n) (assoc :type-ref (type-ref n))
    (allowed n "outputValues") (assoc :allowed-values (allowed n "outputValues"))))

(defn- parse-rule
  [ctx dflt n]
  (require-id! ctx n)
  {:id (attr n "id") :loc (:loc n)
   :description (text (kid n "description"))
   :inputs (mapv #(cell ctx % dflt :tests) (kids n "inputEntry"))
   :outputs (mapv #(cell ctx % dflt :expr) (kids n "outputEntry"))})

(defn- parse-table
  [ctx dflt dn n]
  (let [raw (or (attr n "hitPolicy") "UNIQUE")
        hp (get hit-policies (str/upper-case (str/trim raw)))
        agg-raw (attr n "aggregation")
        agg (some-> agg-raw str/trim str/upper-case aggregations)
        inputs (mapv #(parse-input ctx dflt %) (kids n "input"))
        outputs (mapv #(parse-output ctx %) (kids n "output"))
        rules (mapv #(parse-rule ctx dflt %) (kids n "rule"))]
    (when-not hp (err! ctx :hit-policy n :value raw :decision (attr dn "id")))
    (when (contains? unsupported-policies hp)
      (unsup! ctx :hit-policy n :value raw :decision (attr dn "id")))
    (when (and agg-raw (not agg)) (err! ctx :aggregation n :value agg-raw))
    (when (and agg (not= hp :collect)) (err! ctx :aggregation n :value agg-raw
                                             :message "aggregation requires hit policy COLLECT"))
    (when (and (> (count outputs) 1) (some (complement :name) outputs))
      (err! ctx :output-name n :message "outputs of a multi-output table need names"))
    (doseq [r rules :let [rn {:attrs {["" "id"] (:id r)} :loc (:loc r)}]]
      (when (or (not= (count inputs) (count (:inputs r)))
                (not= (count outputs) (count (:outputs r))))
        (err! ctx :rule-arity rn :message "entry count does not match input/output columns")))
    (cond-> {:hit-policy (or hp :unique) :inputs inputs :outputs outputs :rules rules}
      agg (assoc :aggregation agg))))

;;; decisions

(defn- href-id
  [n]
  (some-> (attr n "href") (str/replace-first #"^#" "")))

(defn- requirements
  [n]
  (let [ir (kids n "informationRequirement")]
    {:decisions (vec (keep #(some-> (kid % "requiredDecision") href-id) ir))
     :inputs (vec (keep #(some-> (kid % "requiredInput") href-id) ir))
     :knowledge (vec (keep #(some-> % href-id) (mapcat #(kids % "requiredKnowledge") (kids n "knowledgeRequirement"))))}))

(def ^:private other-logic
  ["context" "relation" "list" "invocation" "functionDefinition" "conditional" "filter" "for" "some" "every"])

(defn- parse-decision
  [ctx dflt n]
  (require-id! ctx n)
  (let [tbl (kid n "decisionTable")
        lit (kid n "literalExpression")
        other (some #(when (kid n %) %) other-logic)
        v (kid n "variable")
        base {:id (attr n "id") :name (attr n "name") :loc (:loc n)
              :requires (requirements n)}
        base (cond-> base
               v (assoc :variable (cond-> {:name (attr v "name")}
                                    (type-ref v) (assoc :type-ref (type-ref v))))
               (cattr n "historyTimeToLive") (assoc :history-ttl (cattr n "historyTimeToLive"))
               (cattr n "versionTag") (assoc :version-tag (cattr n "versionTag")))]
    (cond
      tbl (assoc base :kind :table :table (parse-table ctx dflt n tbl))
      lit (do (when-not (:name (:variable base))
                (err! ctx :variable n :message "a literal expression needs a named variable"))
              (assoc base :kind :literal :literal (cell ctx lit dflt :expr)))
      other (do (unsup! ctx :decision-logic n :element other)
                (assoc base :kind :unsupported))
      :else (do (err! ctx :no-decision-logic n)
                (assoc base :kind :none)))))

(defn- parse-input-data
  [n]
  (let [v (kid n "variable")]
    (cond-> {:id (attr n "id") :name (attr n "name") :loc (:loc n)}
      v (assoc :variable (cond-> {:name (attr v "name")}
                           (type-ref v) (assoc :type-ref (type-ref v)))))))

;;; graph checks

(defn- check-graph!
  [ctx decisions input-data nodes]
  (let [by-id (into {} (map (juxt :id identity)) decisions)
        ins (set (map :id input-data))]
    (doseq [d decisions :let [n (get nodes (:id d))]]
      (doseq [r (-> d :requires :decisions) :when (not (contains? by-id r))]
        (err! ctx :dangling-requirement n :ref r))
      (doseq [r (-> d :requires :inputs) :when (not (contains? ins r))]
        (err! ctx :dangling-requirement n :ref r)))
    (let [state (volatile! {})]
      (letfn [(visit [id path]
                (case (get @state id)
                  :done nil
                  :open (err! ctx :cycle (get nodes id) :path (conj path id))
                  (when-let [d (by-id id)]
                    (vswap! state assoc id :open)
                    (run! #(visit % (conj path id)) (-> d :requires :decisions))
                    (vswap! state assoc id :done))))]
        (run! #(visit (:id %) []) decisions)))))

(defn- dup-ids!
  [ctx root]
  (let [all (remove #(nil? (attr % "id")) (tree-seq map? :content root))]
    (doseq [[id ns] (group-by #(attr % "id") all) :when (> (count ns) 1)]
      (err! ctx :duplicate-id (second ns) :ref id))))

(defn parse
  "Parse DMN XML (bytes or InputStream) into one model map:
   {:dmn/version \"1.3\" :id :name :namespace :item-definitions {name def}
    :input-data [..] :decisions {id decision} :unsupported [..] :errors [..]}
   Throws on hostile or ill-formed XML (see wf.xml) and when the root is not
   a DMN definitions element."
  ([src] (parse src nil))
  ([src opts]
   (let [root (xml/parse src opts)
         version (get dmn-nss (first (:tag root)))]
     (when-not (and version (= "definitions" (lname root)))
       (throw (ex-info "root element is not DMN definitions"
                       {:type ::not-dmn :tag (:tag root) :loc (:loc root)})))
     (let [ctx {:errors (atom []) :unsupported (atom [])}
           dflt (attr root "expressionLanguage")
           dnodes (kids root "decision")
           decisions (mapv #(parse-decision ctx dflt %) dnodes)
           input-data (mapv parse-input-data (kids root "inputData"))
           nodes (zipmap (map #(attr % "id") dnodes) dnodes)]
       (dup-ids! ctx root)
       (check-graph! ctx decisions input-data nodes)
       (doseq [k ["businessKnowledgeModel" "decisionService"]
               n (kids root k)]
         (unsup! ctx (keyword (str/lower-case (str/replace k #"([A-Z])" "-$1"))) n))
       (cond-> {:dmn/version version
                :id (attr root "id") :name (attr root "name")
                :namespace (attr root "namespace")
                :item-definitions (into {} (map (juxt :name identity))
                                        (map #(item-definition ctx %) (kids root "itemDefinition")))
                :input-data input-data
                :decisions (into {} (map (juxt :id identity)) decisions)
                :decision-order (mapv :id decisions)
                :unsupported @(:unsupported ctx)
                :errors @(:errors ctx)}
         dflt (assoc :expression-language dflt))))))
