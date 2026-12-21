;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.feel
  "Adapter over camunda feel-engine (scala-shaded): parse, evaluate, and
   boolean conditions. Clojure data in and out (see wf.feel.value); no Scala
   types leak. Parsed handles are immutable and thread-safe.

   Failure policy: the engine turns many errors (type mismatch, unknown
   variable, bad function arguments) into null and records them as suppressed
   failures. By default any suppressed failure makes the call return
   {:error {:kind :evaluation ...}} so a caller can tell a real null from a
   failure; {:lenient true} instead returns {:ok v :suppressed [...]}.
   External function calls are disabled in the engine; they fail at parse or
   evaluation."
  (:require [clojure.string :as str]
            [wf.feel.value :as value])
  (:import (camundajar.impl.scala.collection Iterator)
           (java.util Map)
           (java.util.concurrent ConcurrentHashMap)
           (org.camunda.feel.api FeelEngineApi FeelEngineBuilder ParseResult)
           (org.camunda.feel.syntaxtree Ref)))

(def ^:private api
  (delay
    (.build (.withEnabledExternalFunctions (FeelEngineBuilder/forJava) false))))

(defn- failure->error
  [^String text ^String msg]
  ;; engine messages end the expectation clause with ":line:col, found ..."
  (let [[_ l c] (re-find #":(\d+):(\d+)(?:,|$)" msg)]
    {:message  msg
     :position (when l {:line (parse-long l) :column (parse-long c)})
     :text     text}))

(defn- parse*
  [parse-fn s]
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

(defn- scala-seq
  [^Iterator it]
  (loop [acc []] (if (.hasNext it) (recur (conj acc (.next it))) acc)))

(defn- walk-refs
  [x acc]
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

;; ---- evaluation ----

(defn- failures
  [^org.camunda.feel.api.EvaluationResult r]
  (mapv (fn [^org.camunda.feel.api.EvaluationFailure f]
          {:type    (keyword (str/lower-case (str/replace (str (.failureType f)) "_" "-")))
           :message (.failureMessage f)})
        (scala-seq (.iterator ^camundajar.impl.scala.collection.Iterable (.suppressedFailures r)))))

(defn- eval-error
  [kind msg & {:as more}]
  {:error (merge {:kind kind :message msg} more)})

(defn- run
  "Run an engine call on mapped vars; apply failure policy and map the result."
  [f vars {:keys [lenient]}]
  (try
    (let [^org.camunda.feel.api.EvaluationResult r (f (value/->feel vars))]
      (if-not (.isSuccess r)
        (eval-error :evaluation (.message (.failure r)) :failures (failures r))
        (let [fs (failures r)
              v  (value/<-feel (.result r))]
          (cond
            (empty? fs) {:ok v}
            lenient     {:ok v :suppressed fs}
            :else       (eval-error :evaluation (:message (first fs)) :failures fs)))))
    (catch clojure.lang.ExceptionInfo e
      (if (= :unsupported-value (:type (ex-data e)))
        (eval-error :value (ex-message e))
        (throw e)))))

(def ^:private cache-limit 10000)
(def ^:private caches {:expression (ConcurrentHashMap.) :unary (ConcurrentHashMap.)})

(defn- cached-parse
  [kind parse-fn s]
  (let [^ConcurrentHashMap c (caches kind)]
    (if-let [p (and (string? s) (.get c s))]
      {:ok p}
      (let [r (parse-fn s)]
        (when (:ok r)
          (when (> (.size c) cache-limit) (.clear c))
          (.put c ^String s (:ok r)))
        r))))

(defn compile-expression
  "Cached parse-expression keyed by text."
  [s] (cached-parse :expression parse-expression s))

(defn compile-unary-tests
  "Cached parse-unary-tests keyed by text."
  [s] (cached-parse :unary parse-unary-tests s))

(defn- resolve-handle
  [compile-fn x]
  (if (string? x)
    (let [r (compile-fn x)]
      (if (:error r) {:error (assoc (:error r) :kind :parse)} r))
    {:ok x}))

(defn evaluate
  "Evaluate `expr` (text or a parsed handle) against Clojure vars (map, string
   or keyword keys). Returns {:ok value} or {:error {:kind :message ...}};
   see the ns doc for the failure policy. opts: {:lenient true}."
  ([expr vars] (evaluate expr vars nil))
  ([expr vars opts]
   (let [{:keys [ok error] :as h} (resolve-handle compile-expression expr)]
     (if error
       h
       (run #(.evaluate ^FeelEngineApi @api
                        ^org.camunda.feel.syntaxtree.ParsedExpression ok ^Map %)
            vars opts)))))

(defn evaluate-unary-tests
  "Does `input` satisfy the unary tests (text or handle from
   parse-unary-tests)? {:ok boolean} or {:error ...}. A non-boolean result is
   an error (kind :not-boolean). In lenient mode a suppressed failure counts
   as no match."
  ([tests input vars] (evaluate-unary-tests tests input vars nil))
  ([tests input vars opts]
   (let [{:keys [ok error] :as h} (resolve-handle compile-unary-tests tests)]
     (if error
       h
       (let [r (run #(.evaluate ^FeelEngineApi @api
                                ^org.camunda.feel.syntaxtree.ParsedExpression ok
                                ^Map (doto (java.util.LinkedHashMap. ^Map %)
                                       (.put "cellInput" (value/->feel input))))
                    vars opts)]
         (cond
           (:error r)                    r
           (boolean? (:ok r))            r
           (and (nil? (:ok r)) (:suppressed r)) (assoc r :ok false)
           :else (eval-error :not-boolean "unary tests did not produce a boolean" :value (:ok r))))))))

(defn evaluate-condition
  "Boolean result for a BPMN condition. A null or non-boolean result is an
   error (kind :not-boolean), never silently false."
  ([expr vars] (evaluate-condition expr vars nil))
  ([expr vars opts]
   (let [r (evaluate expr vars opts)]
     (cond
       (:error r)         r
       (boolean? (:ok r)) r
       :else (eval-error :not-boolean
                         (str "condition must evaluate to a boolean, got "
                              (if (nil? (:ok r)) "null" (pr-str (:ok r))))
                         :value (:ok r))))))
