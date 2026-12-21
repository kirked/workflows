;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.dmn.eval
  "Pure evaluation of a parsed DMN model (wf.dmn.parse) with Camunda 7.24 results.
   Result rows are ordered maps of output name to typed value; an unnamed output has key nil.
   FEEL failures give null, as in Camunda. Errors are ex-info with :type :dmn/error."
  (:require [clojure.string :as str]
            [wf.el :as el]
            [wf.engine.expr :as expr]
            [wf.feel :as feel]
            [wf.lang :as lang])
  (:import (java.time Instant LocalDateTime ZoneOffset)
           (java.time.format DateTimeFormatter DateTimeParseException)))

(defn- fail
  [msg]
  (throw (ex-info msg {:type :dmn/error})))

;;; expressions

(defn- lenient
  [parse-fn eval-fn]
  (reify lang/Language
    (version [_] "1")
    (contexts [_] lang/all-contexts)
    (parse [_ text] (parse-fn text))
    (check [_ _] [])
    (evaluate [_ handle ctx]
      (let [r (eval-fn handle ctx)]
        (cond
          (contains? r :ok) {:value (:ok r)}
          (= :not-boolean (get-in r [:error :kind])) {:value false}
          :else {:error (get-in r [:error :message])})))
    (referenced-names [_ handle] (feel/referenced-names handle))))

(def ^:private feel-expression
  (lenient feel/compile-expression
           (fn [h ctx] (feel/evaluate h (:vars ctx) {:lenient true}))))

(def ^:private feel-tests
  (lenient feel/compile-unary-tests
           (fn [h ctx] (feel/evaluate-unary-tests h (:input ctx) (:vars ctx) {:lenient true}))))

(defn- run
  "cell is {:lang :text}; kind :expression or :tests."
  [{:keys [languages evaluator]} {:keys [lang text]} context kind ctx]
  (let [impl (if (= :feel lang)
               (if (= :tests kind) feel-tests feel-expression)
               (or (lang/lookup languages lang)
                   (fail (str "unsupported expression language " lang))))
        ;; Camunda wraps bare JUEL text in ${}
        text (if (and (= :juel lang) (not (el/expression? text))) (str "${" text "}") text)
        _ (some-> (lang/denial languages lang context) fail)
        r (lang/run (or evaluator lang/in-process) impl text ctx (lang/limits languages lang))]
    (cond
      (:invoke r) (fail "bean calls are not supported in decisions")
      (:error r) (fail (str "Unable to evaluate expression '" text "': " (:error r)))
      :else (:value r))))

;;; values

(defn- context-value
  "FEEL in Camunda sees dates as local date-times."
  [x]
  (cond
    (instance? Instant x) (LocalDateTime/ofInstant x ZoneOffset/UTC)
    (map? x) (update-vals x context-value)
    (sequential? x) (mapv context-value x)
    :else x))

(defn- context-vars
  [vars]
  (into {} (keep (fn [[k v]] (when-not (bytes? v) [(name k) (context-value v)]))) vars))

(defn- plain
  [typed]
  (context-value (:value typed)))

(defn- untyped
  [x]
  (cond
    (integer? x) (if (<= Long/MIN_VALUE x Long/MAX_VALUE)
                   {:type :long :value (long x)}
                   {:type :double :value (double x)})
    (decimal? x) {:type :double :value (.doubleValue ^BigDecimal x)}
    :else (expr/->value x)))

(defn- whole
  [x lo hi]
  (cond
    (string? x) (whole (parse-long x) lo hi)
    (and (number? x) (<= lo x hi) (== x (Math/floor (double x)))) (long x)))

(defn- java-str
  "String.valueOf of the value Camunda's FEEL would give."
  [x]
  (cond
    (nil? x) "null"
    (decimal? x) (str (.doubleValue ^BigDecimal x))
    (map? x) (str "{" (str/join ", " (for [[k v] x] (str (name k) "=" (java-str v)))) "}")
    (sequential? x) (str "[" (str/join ", " (map java-str x)) "]")
    :else (str x)))

(def ^:private date-format (DateTimeFormatter/ofPattern "uuuu-MM-dd'T'HH:mm:ss"))

(defn- transform
  "Typed value of x for a typeRef; unknown types leave it as it is."
  [type-ref x]
  (let [t (some-> type-ref str/lower-case)
        typed (fn [v]
                (when (nil? v) (fail (str "Invalid value '" x "' for type '" type-ref "'")))
                {:type (keyword t) :value v})]
    (if (nil? x)
      {:type :null :value nil}
      (case t
        "string" (typed (java-str x))
        "boolean" (typed (cond (boolean? x) x
                               (string? x) ({"true" true "false" false} (str/lower-case x))))
        "integer" (typed (whole x Integer/MIN_VALUE Integer/MAX_VALUE))
        "long" (typed (whole x Long/MIN_VALUE Long/MAX_VALUE))
        "double" (typed (cond (number? x) (double x)
                              (string? x) (parse-double x)))
        "date" (typed (cond
                        (instance? LocalDateTime x) (.toInstant ^LocalDateTime x ZoneOffset/UTC)
                        (instance? Instant x) x
                        (string? x) (try (.toInstant (LocalDateTime/parse x date-format) ZoneOffset/UTC)
                                         (catch DateTimeParseException _ nil))))
        ;; the compatible API reports no type for an output without a known typeRef
        (with-meta (untyped x) {:untyped true})))))

;;; decision table

(defn- blank-test?
  [{:keys [text]}]
  (or (nil? text) (= "-" text)))

(defn- input-value
  [opts {:keys [expr type-ref]} vars]
  (transform type-ref (when (:text expr) (run opts expr :dmn-input :expression {:vars vars}))))

(defn- matches?
  [opts cell {:keys [input-variable]} value vars]
  (or (blank-test? cell)
      (let [nm (or input-variable "cellInput")
            x (plain value)
            vars (assoc vars nm x "inputVariableName" nm)]
        (true? (run opts cell :dmn-input :tests {:vars vars :input x})))))

(defn- row
  [pairs]
  (apply array-map (mapcat identity pairs)))

(defn- rule-outputs
  "[{:id :label :name :value}] of a matched rule; empty entries are left out."
  [opts outputs rule vars]
  (vec (for [[{:keys [id label name type-ref]} cell] (map vector outputs (:outputs rule))
             :when (:text cell)]
         {:id id :label label :name name
          :value (transform type-ref (run opts cell :dmn-output :expression {:vars vars}))})))

(defn- aggregate
  "Typed result of COLLECT with an aggregator."
  [agg values]
  (if (= :count agg)
    {:type :integer :value (long (count values))}
    (let [f (case agg :sum + :min min :max max)
          as (fn [type convert]
               (let [xs (mapv convert values)]
                 (when (every? some? xs) {:type type :value (reduce f xs)})))]
      (or (as :integer #(when (= :integer (:type %)) (:value %)))
          (as :long #(let [v (:value %)]
                       (cond (int? v) (long v) (string? v) (parse-long v))))
          (as :double #(let [v (:value %)]
                         (cond (number? v) (double v) (string? v) (parse-double v))))
          (fail "Unable to aggregate values: they are not numbers")))))

(defn- hit-result
  "Rows of the matched rules under the hit policy."
  [{:keys [hit-policy aggregation]} matched]
  (let [rows (mapv (fn [m] (row (map (juxt :name :value) (:outputs m)))) matched)]
    (case hit-policy
      :unique (if (next rows) (fail "UNIQUE hit policy only allows a single rule to match") rows)
      :any (if (next (distinct rows))
             (fail "ANY hit policy only allows matching rules with equal outputs")
             (vec (take 1 rows)))
      :first (vec (take 1 rows))
      :rule-order rows
      :collect
      (cond
        (nil? aggregation) rows
        (and (empty? matched) (not= :count aggregation)) []
        :else (let [entries (mapcat :outputs matched)
                    names (distinct (map :name entries))]
                (when (next names) (fail "aggregation requires a single output"))
                (if (or (seq entries) (= :count aggregation))
                  [(array-map (first names) (aggregate aggregation (map :value entries)))]
                  [(array-map)])))
      (fail (str "unsupported hit policy " hit-policy)))))

(defn- eval-table
  [opts {:keys [inputs outputs rules] :as table} vars]
  (let [values (mapv #(input-value opts % vars) inputs)
        ;; column by column, as Camunda does
        hits (reduce (fn [rs i]
                       (filterv (fn [[_ r]]
                                  (matches? opts (nth (:inputs r) i) (nth inputs i) (nth values i) vars))
                                rs))
                     (vec (map-indexed (fn [n r] [(inc n) r]) rules))
                     (range (count inputs)))
        matched (mapv (fn [[n r]] {:rule-id (:id r) :rule-order n :outputs (rule-outputs opts outputs r vars)})
                      hits)
        result (hit-result table matched)]
    (cond-> {:hit-policy (:hit-policy table)
             :inputs (mapv (fn [i v] {:id (:id i) :label (:label i) :value v}) inputs values)
             :matched-rules (if (= :first (:hit-policy table)) (vec (take 1 matched)) matched)
             :result result}
      (:aggregation table) (assoc :aggregation (:aggregation table)
                                  :collect-value (first (vals (first result)))))))

;;; requirement graph

(defn- eval-logic
  [opts {:keys [kind table literal variable] :as d} vars]
  (case kind
    :table (eval-table opts table vars)
    :literal {:inputs []
              :matched-rules []
              :result [(array-map (:name variable)
                                  (transform (:type-ref variable)
                                             (run opts literal :dmn-literal :expression {:vars vars})))]}
    (fail (str "decision " (:id d) " has no supported decision logic"))))

(defn- required-order
  "Ids in evaluation order: requirements first, as declared, each once; id last."
  [decisions id]
  (letfn [(visit [[seen out :as acc] id]
            (if (seen id)
              acc
              (let [[seen out] (reduce visit [(conj seen id) out]
                                       (get-in decisions [id :requires :decisions]))]
                [seen (conj out id)])))]
    (second (visit [#{} []] id))))

(defn- add-result
  "Variables that requiring decisions see after d."
  [vars d {:keys [result]}]
  (let [{:keys [hit-policy aggregation]} (:table d)
        listed? (or (next result)
                    (= :rule-order hit-policy)
                    (and (= :collect hit-policy) (not aggregation)))
        entries (for [r result, [k v] r :when k] [k (plain v)])]
    (if listed?
      (merge vars (reduce (fn [m [k v]] (update m k (fnil conj []) v)) {} entries))
      (into vars entries))))

(defn evaluate
  "Evaluates decision `key` of a parsed model against plain variables.
   opts: :languages (settings), :evaluator.
   {:result rows
    :decisions [{:decision-key :decision-name :hit-policy? :aggregation? :collect-value?
                 :inputs [{:id :label :value typed}]
                 :matched-rules [{:rule-id :rule-order :outputs [{:id :label :name :value typed}]}]
                 :result rows}]}
   :decisions is in evaluation order, `key` last."
  ([model key vars] (evaluate model key vars nil))
  ([{:keys [decisions]} key vars opts]
   (when-not (get decisions key) (fail (str "no decision with key '" key "'")))
   (loop [[id & more] (required-order decisions key)
          vars (context-vars vars)
          done []]
     (if-not id
       {:result (:result (peek done)) :decisions done}
       (let [d (get decisions id)
             r (eval-logic opts d vars)]
         (recur more (add-result vars d r)
                (conj done (assoc r :decision-key id :decision-name (:name d)))))))))

;;; history

(defn- present
  [m]
  (into {} (remove (comp nil? val)) m))

(defn- history-data
  [{:keys [matched-rules result collect-value hit-policy aggregation] :as d}]
  (present
   {:decision-key (:decision-key d)
    :definition-id (:definition-id d)
    :decision-name (:decision-name d)
    :hit-policy (some-> hit-policy name)
    :aggregation (some-> aggregation name)
    :collect-result (some-> (:value collect-value) double)
    :inputs (mapv present (:inputs d))
    :outputs (if hit-policy
               (vec (for [r matched-rules, o (:outputs r)]
                      (present (assoc o :rule-id (:rule-id r) :rule-order (:rule-order r)))))
               (vec (for [r result, [n v] r]
                      (present {:name n :value v}))))}))

(defn history
  "[[id data] ...] of :decision/evaluated events for an evaluation whose :decisions carry
   :definition-id: the evaluated decision first, then those it required, which name it as
   :parent-id. `extra` is added to every data map."
  [{:keys [decisions]} new-id extra]
  (when (every? :definition-id decisions)
    (let [root (new-id)]
      (into [[root (merge (history-data (peek decisions)) extra)]]
            (map (fn [d] [(new-id) (merge (history-data d) extra {:parent-id root})]))
            (pop decisions)))))

;;; result mapping (camunda:mapDecisionResult)

(def mappers #{"singleEntry" "singleResult" "collectEntries" "resultList"})

(defn plain-rows
  "Result rows with plain values: what `decisionResult` holds."
  [rows]
  (mapv (fn [r] (row (map (fn [[k v]] [k (:value v)]) r))) rows))

(defn map-result
  "The result variable's typed value."
  [mapper rows]
  (let [single (fn []
                 (when (next rows) (fail (str "decision result mapper '" mapper "' needs at most one result")))
                 (first rows))
        only-entry (fn [r]
                     (when (next r) (fail (str "decision result mapper '" mapper "' needs single entries")))
                     (first r))
        null {:type :null :value nil}
        json (fn [x] {:type :json :value (:value (expr/->value x))})
        object (fn [r] (row (map (fn [[k v]] [(str (or k "null")) (:value v)]) r)))]
    (case (or mapper "resultList")
      "singleEntry" (if-let [e (some-> (single) only-entry)] (val e) null)
      "singleResult" (if-let [r (single)] (json (object r)) null)
      "collectEntries" (json (mapv (fn [r]
                                     (if-let [e (only-entry r)]
                                       (:value (val e))
                                       (fail "decision result has no entry to collect")))
                                   rows))
      "resultList" (json (mapv object rows))
      (fail (str "unknown decision result mapper '" mapper "'")))))
