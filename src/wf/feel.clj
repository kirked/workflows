(ns wf.feel
  "Adapter over camunda feel-engine (scala-shaded). Parse-only API is stable;
  evaluate is a Phase 2 spike with a deliberately small value mapper."
  (:require [clojure.string :as str])
  (:import (camundajar.impl.scala.collection Iterator)
           (java.util List Map)
           (org.camunda.feel.api FeelEngineApi FeelEngineBuilder ParseResult)
           (org.camunda.feel.syntaxtree Ref)))

(def ^:private api
  (delay
    (.build (.withEnabledExternalFunctions (FeelEngineBuilder/forJava) false))))

(defn- failure->error [^String text ^String msg]
  ;; engine messages end the expectation clause with ":line:col, found ..."
  (let [[_ l c] (re-find #":(\d+):(\d+)(?:,|$)" msg)]
    {:message  msg
     :position (when l {:line (parse-long l) :column (parse-long c)})
     :text     text}))

(defn- parse* [parse-fn s]
  (cond
    (not (string? s))
    {:error {:message "expression must be a string" :position nil :text s}}

    (str/starts-with? (str/triml s) "=")
    {:error {:message  "leading '=' is Camunda 8 syntax and is not accepted"
             :position {:line 1 :column (inc (- (count s) (count (str/triml s))))}
             :text     s}}

    :else
    (let [^ParseResult r (parse-fn @api s)]
      (if (.isSuccess r)
        {:ok (.parsedExpression r)}
        {:error (failure->error s (.message (.failure r)))}))))

(defn parse-expression
  "{:ok ParsedExpression} or {:error {:message :position {:line :column} :text}}."
  [s]
  (parse* (fn [^FeelEngineApi a s] (.parseExpression a ^String s)) s))

(defn parse-unary-tests
  "As parse-expression, for DMN input entries and unary-test lists."
  [s]
  (parse* (fn [^FeelEngineApi a s] (.parseUnaryTests a ^String s)) s))

(defn- scala-seq [^Iterator it]
  (loop [acc []] (if (.hasNext it) (recur (conj acc (.next it))) acc)))

(defn- walk-refs [x acc]
  (cond
    (instance? Ref x) (conj acc (first (scala-seq (.iterator ^camundajar.impl.scala.collection.Iterable (.names ^Ref x)))))
    (instance? camundajar.impl.scala.Product x)
    (reduce #(walk-refs %2 %1) acc (scala-seq (.productIterator ^camundajar.impl.scala.Product x)))
    (instance? camundajar.impl.scala.collection.Iterable x)
    (reduce #(walk-refs %2 %1) acc (scala-seq (.iterator ^camundajar.impl.scala.collection.Iterable x)))
    :else acc))

(defn referenced-names
  "Set of root variable names a parsed handle refers to. A superset: names
  bound inside the expression (for, some, function params) are included."
  [parsed]
  (set (walk-refs (.expression ^org.camunda.feel.syntaxtree.ParsedExpression parsed) [])))

;; ---- evaluate spike (Phase 2 owns the real mapper) ----

(defn- ->feel [x]
  (cond
    (map? x)  (into {} (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) (->feel v)])) x)
    (coll? x) (mapv ->feel x)
    (keyword? x) (name x)
    :else x))

(defn- <-feel [x]
  (cond
    (instance? Map x)  (into {} (map (fn [[k v]] [k (<-feel v)])) x)
    (instance? List x) (mapv <-feel x)
    (instance? BigDecimal x) x
    (instance? Number x) (bigdec (str x))
    :else x))

(defn- evaluate* [f]
  (let [r (f)]
    (if (.isSuccess r)
      {:ok (<-feel (.result r))}
      {:error {:message (.message (.failure r))}})))

(defn evaluate
  "Evaluate a parsed expression against Clojure data vars (map with string or
  keyword keys). Results: maps keep string keys, lists become vectors,
  numbers are normalised to BigDecimal, java.time values pass through."
  [parsed vars]
  (evaluate* #(.evaluate ^FeelEngineApi @api
                         ^org.camunda.feel.syntaxtree.ParsedExpression parsed
                         ^Map (->feel vars))))

(defn evaluate-unary-tests
  "Does `input` satisfy the parsed unary tests? {:ok boolean} or {:error ..}."
  [^String text input vars]
  (evaluate* #(.evaluateUnaryTests ^FeelEngineApi @api text (->feel input) ^Map (->feel vars))))
