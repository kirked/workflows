(ns wf.engine.expr
  "Expression evaluation for decide. Failures throw ex-info with ::error (becomes an incident);
  a bean call without a recorded result throws ex-info with ::invoke (decide returns :invoke)."
  (:require [clojure.string :as str]
            [wf.el :as el]
            [wf.feel :as feel]
            [wf.schema.value :as v])
  (:import (java.math BigDecimal)
           (java.time Duration Instant LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime
                      Period ZoneOffset ZonedDateTime)))

(def ^:private parse* (memoize el/parse))

(defn- fail [msg] (throw (ex-info (str msg) {::error (str msg)})))

(defn- eval-juel [text ctx]
  (if-not (el/expression? text)
    text
    (try
      (let [r (el/evaluate (parse* text) ctx)]
        (if-let [req (:invoke r)]
          (throw (ex-info "invoke" {::invoke req}))
          (:value r)))
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (if (or (::invoke d) (::error d))
            (throw e)
            (if (#{:el/parse-error :el/eval-error} (:type d)) (fail (ex-message e)) (throw e))))))))

(defn evaluate
  "Expr ([:el/lit v] or [:el/raw lang text]) to a plain value."
  [expr ctx]
  (case (first expr)
    :el/lit (second expr)
    :el/raw (let [[_ lang text] expr]
              (case lang
                :juel (eval-juel text ctx)
                :feel (let [r (if (str/starts-with? text "resource:")
                                (fail "script resources are not supported")
                                (feel/evaluate text (:vars ctx)))]
                        (if (:error r) (fail (get-in r [:error :message])) (:ok r)))
                (fail (str "unsupported expression language " lang))))
    (fail (str "unsupported expression " (pr-str expr)))))

(defn condition
  "Boolean outcome of a flow or event condition."
  [expr ctx]
  (if (= [:el/raw :feel] (take 2 expr))
    (let [r (feel/evaluate-condition (nth expr 2) (:vars ctx))]
      (if (:error r) (fail (get-in r [:error :message])) (:ok r)))
    (let [v (evaluate expr ctx)]
      (cond
        (boolean? v) v
        (and (string? v) (#{"true" "false"} (str/lower-case v))) (= "true" (str/lower-case v))
        :else (fail (str "condition must evaluate to a boolean, got " (pr-str v)))))))

(defn value->plain
  "Typed variable value to the plain value expressions see."
  [v]
  (case (:type v)
    (:file) (select-keys v [:filename :mime :ref])
    (:value v)))

(defn- whole-long [^BigDecimal d]
  (let [s (.stripTrailingZeros d)]
    (when (and (<= (.scale s) 0) (<= (.precision s) 18)) (.longValueExact s))))

(defn- jsonify [x]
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
