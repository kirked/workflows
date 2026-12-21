;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.engine.expr
  "Expression evaluation for decide. Failures throw ex-info with ::error (becomes an incident);
   a bean call without a recorded result throws ex-info with ::invoke (decide returns :invoke)."
  (:require [clojure.string :as str]
            [wf.el :as el]
            [wf.lang :as lang]
            [wf.schema.value :as v])
  (:import (java.math BigDecimal)
           (java.time Duration Instant LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime
                      Period ZoneOffset ZonedDateTime)))

(defn- fail
  ([msg] (fail msg nil))
  ([msg language]
   (throw (ex-info (str msg) (cond-> {::error (str msg)} language (assoc ::language language))))))

(defn- stamp
  [lang impl]
  {:name (name lang) :version (lang/version impl)})

(defn- raws
  [x]
  (case (first x)
    :el/raw [x]
    :el/list (mapcat raws (second x))
    :el/map (mapcat raws (vals (second x)))
    nil))

(defn language
  "{:name :version} of the language that evaluates expr, nil for constants."
  [ctx expr]
  (some (fn [[_ lang text]]
          (when-not (and (= :juel lang) (not (el/expression? text)))
            (some->> (lang/lookup (:languages ctx) lang) (stamp lang))))
        (raws expr)))

(defn- run
  [lang text {:keys [languages evaluator context] :or {context :mapping} :as ctx}]
  (let [impl (or (lang/lookup languages lang)
                 (fail (str "unsupported expression language " lang)))
        fail* #(fail % (stamp lang impl))
        _ (some-> (lang/denial languages lang context) fail*)
        r (lang/run (or evaluator lang/in-process) impl text ctx (lang/limits languages lang))]
    (cond
      (:invoke r) (throw (ex-info "invoke" {::invoke (:invoke r)}))
      (:error r) (fail* (:error r))
      :else (:value r))))

(defn evaluate
  "Expr ([:el/lit v] or [:el/raw lang text]) to a plain value. ctx may carry :languages
   (settings), :context and :evaluator."
  [expr ctx]
  (case (first expr)
    :el/lit (second expr)
    :el/raw (let [[_ lang text] expr] (run lang text ctx))
    (fail (str "unsupported expression " (pr-str expr)))))

(defn condition
  "Boolean outcome of a flow or event condition."
  [expr ctx]
  (let [ctx (assoc ctx :context :condition)
        v (evaluate expr ctx)
        feel? (= [:el/raw :feel] (take 2 expr))]
    (cond
      (boolean? v) v
      (and (not feel?) (string? v) (#{"true" "false"} (str/lower-case v))) (= "true" (str/lower-case v))
      :else (fail (str "condition must evaluate to a boolean, got "
                       (if (and feel? (nil? v)) "null" (pr-str v)))
                  (language ctx expr)))))

(defn value->plain
  "Typed variable value to the plain value expressions see."
  [v]
  (case (:type v)
    (:file) (select-keys v [:filename :mime :encoding :size :ref])
    (:value v)))

(defn- whole-long
  [^BigDecimal d]
  (let [s (.stripTrailingZeros d)]
    (when (and (<= (.scale s) 0) (<= (.precision s) 18)) (.longValueExact s))))

(defn- jsonify
  [x]
  (cond
    (or (nil? x) (string? x) (boolean? x)) x
    (integer? x) (if (<= Long/MIN_VALUE x Long/MAX_VALUE) (long x) (str x))
    (instance? BigDecimal x) (or (whole-long x) (.doubleValue ^BigDecimal x))
    (number? x) (double x)
    (map? x) (into {} (map (fn [[k y]] [(if (keyword? k) k (str k)) (jsonify y)])) x)
    (or (sequential? x) (set? x)) (mapv jsonify x)
    :else (str x)))

(defn ->value
  "Plain evaluation result to a typed variable value (DESIGN 5.4). Whole numbers are integer or
   long, other numbers double; date-times become :date; durations and times become strings;
   collections become :json. A valid typed value passes through."
  [x]
  (cond
    (nil? x) {:type :null :value nil}
    (boolean? x) {:type :boolean :value x}
    (string? x) {:type :string :value x}
    (integer? x) (cond (<= -2147483648 x 2147483647) {:type :integer :value (long x)}
                       (<= Long/MIN_VALUE x Long/MAX_VALUE) {:type :long :value (long x)}
                       :else {:type :string :value (str x)})
    (instance? BigDecimal x) (if-let [l (whole-long x)] (->value l) {:type :double :value (.doubleValue ^BigDecimal x)})
    (number? x) {:type :double :value (double x)}
    (instance? Instant x) {:type :date :value x}
    (instance? ZonedDateTime x) {:type :date :value (.toInstant ^ZonedDateTime x)}
    (instance? OffsetDateTime x) {:type :date :value (.toInstant ^OffsetDateTime x)}
    (instance? LocalDateTime x) {:type :date :value (.toInstant ^LocalDateTime x ZoneOffset/UTC)}
    (instance? LocalDate x) {:type :date :value (.toInstant (.atStartOfDay ^LocalDate x) ZoneOffset/UTC)}
    (or (instance? Duration x) (instance? Period x) (instance? LocalTime x) (instance? OffsetTime x))
    {:type :string :value (str x)}
    (and (map? x) (keyword? (:type x)) (v/valid? x)) x
    :else {:type :json :value (jsonify x)}))
