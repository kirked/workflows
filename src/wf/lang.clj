;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.lang
  "Language registry and evaluator protocol (DESIGN 4.5).
   Settings are the :languages config map {lang {:enabled :contexts :limits :plugin}}.
   Expressions that are not conditions, scripts, listeners or DMN cells (mappings, names, topics,
   timers) are in the :mapping context."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [wf.el :as el]
            [wf.feel :as feel])
  (:import (camundajar.impl.scala.collection Iterator)
           (java.util.concurrent ArrayBlockingQueue Callable ExecutionException Future
                                 RejectedExecutionException ThreadFactory ThreadPoolExecutor
                                 TimeoutException TimeUnit)
           (java.util.concurrent.atomic AtomicInteger AtomicLong)))

(defprotocol Language
  (version [l])
  (contexts [l] "Contexts the language supports.")
  (parse [l text] "{:ok handle} or {:error {:message ...}}. No side effects.")
  (check [l handle] "Static problems, empty when ok. No side effects.")
  (evaluate [l handle ctx] "Pure. {:value v}, {:invoke request} or {:error message}.")
  (referenced-names [l handle] "Variables the expression reads."))

(defprotocol Evaluator
  (run [e language text ctx limits] "Parse and evaluate; same results as `evaluate`."))

(def all-contexts
  #{:condition :mapping :script-task :listener :dmn-input :dmn-output :dmn-literal})

(def default-limits {:timeout-ms 5000 :max-result-size 10000000 :max-depth 500})

;;; built-in languages

(def ^:private juel-parse (memoize el/parse))

(defrecord Juel []
  Language
  (version [_] "1")
  (contexts [_] (disj all-contexts :script-task))
  (parse [_ text]
    (try (let [ast (juel-parse text)]
           ;; plain text is returned verbatim, escapes included
           {:ok (if (el/expression? text) ast [:el/lit text])})
         (catch clojure.lang.ExceptionInfo e
           (if (= :el/parse-error (:type (ex-data e)))
             {:error {:message (ex-message e)}}
             (throw e)))))
  (check [_ ast] (el/check ast {}))
  (evaluate [_ ast ctx]
    (try (el/evaluate ast ctx)
         (catch clojure.lang.ExceptionInfo e
           (if (= :el/eval-error (:type (ex-data e)))
             {:error (ex-message e)}
             (throw e)))))
  (referenced-names [_ ast] (el/refs ast)))

(defn- scala-seq
  [^Iterator it]
  (loop [acc []] (if (.hasNext it) (recur (conj acc (.next it))) acc)))

(defn- scala-children
  [x]
  (cond
    (instance? camundajar.impl.scala.Product x)
    (scala-seq (.productIterator ^camundajar.impl.scala.Product x))
    (instance? camundajar.impl.scala.collection.Iterable x)
    (scala-seq (.iterator ^camundajar.impl.scala.collection.Iterable x))))

(defn- ref-names
  [x]
  (when (instance? org.camunda.feel.syntaxtree.Ref x)
    (scala-seq (.iterator ^camundajar.impl.scala.collection.Iterable (.names ^org.camunda.feel.syntaxtree.Ref x)))))

(defn external-java-call
  "Any dotted call, e.g. java.lang.Math.abs(-1); FEEL built-ins are never qualified."
  [parsed]
  (let [root (.expression ^org.camunda.feel.syntaxtree.ParsedExpression parsed)]
    (->> (tree-seq some? scala-children root)
         (some (fn [n]
                 (when (instance? org.camunda.feel.syntaxtree.QualifiedFunctionInvocation n)
                   (let [names (ref-names (first (scala-children n)))]
                     (when (seq names)
                       (str (str/join "." names) "." (second (scala-children n)))))))))))

(def ^:private feel-version
  (delay (or (some-> (io/resource "META-INF/maven/org.camunda.feel/feel-engine/pom.properties")
                     slurp
                     (->> (re-find #"version=(\S+)"))
                     second)
             "unknown")))

(defrecord Feel []
  Language
  (version [_] @feel-version)
  (contexts [_] all-contexts)
  (parse [_ text]
    (if (str/starts-with? text "resource:")
      {:error {:message "script resources are not supported"}}
      (feel/compile-expression text)))
  (check [_ parsed]
    (if-let [call (external-java-call parsed)]
      [{:problem :external-function :name call}]
      []))
  (evaluate [_ parsed ctx]
    (let [r (feel/evaluate parsed (:vars ctx))]
      (if (:error r)
        {:error (get-in r [:error :message])}
        {:value (:ok r)})))
  (referenced-names [_ parsed] (feel/referenced-names parsed)))

;;; registry

(defonce ^:private registry (atom {:juel (->Juel) :feel (->Feel)}))

(defn register!
  "Called by a plugin namespace."
  [lang impl]
  (swap! registry assoc lang impl))

(defn lookup
  "The registered language or nil, loading its :plugin first."
  [settings lang]
  (or (@registry lang)
      (when-let [plugin (get-in settings [lang :plugin])]
        (require plugin)
        (@registry lang))))

(defn enabled?
  [settings lang]
  (get-in settings [lang :enabled] (contains? #{:juel :feel} lang)))

(defn denial
  "Why lang may not be used in context, or nil."
  [settings lang context]
  (let [setting (str ":languages " lang)]
    (cond
      (not (enabled? settings lang))
      (str "language " (name lang) " is disabled (setting " setting " :enabled)")
      (when-let [allowed (get-in settings [lang :contexts])]
        (not (contains? (set allowed) context)))
      (str "language " (name lang) " is not allowed in context " context
           " (setting " setting " :contexts)"))))

(defn limits
  [settings lang]
  (merge default-limits (get-in settings [lang :limits])))

;;; in-process evaluator

(defn- nesting
  "Deepest bracket nesting of the source."
  [^String text]
  (loop [i 0 d 0 deepest 0]
    (if (= i (.length text))
      deepest
      (case (.charAt text i)
        (\( \[ \{) (recur (inc i) (inc d) (max deepest (inc d)))
        (\) \] \}) (recur (inc i) (dec d) deepest)
        (recur (inc i) d deepest)))))

(defn- oversize
  "Error message if v exceeds the size or depth limit."
  [v {:keys [max-result-size max-depth]}]
  (let [left (volatile! (long max-result-size))
        walk (fn walk [x depth]
               (cond
                 (> depth max-depth) (str "result is nested deeper than " max-depth)
                 (neg? (vswap! left - (if (string? x) (max 1 (count x)) 1)))
                 (str "result is larger than " max-result-size)
                 (map? x) (some #(or (walk (key %) (inc depth)) (walk (val %) (inc depth))) x)
                 (coll? x) (some #(walk % (inc depth)) x)))]
    (walk v 0)))

(defn- run*
  [language text ctx {:keys [max-depth] :as lim}]
  (try
    (if (> (nesting text) max-depth)
      {:error (str "expression is nested deeper than " max-depth)}
      (let [{:keys [ok error]} (parse language text)]
        (if error
          {:error (:message error)}
          (let [r (evaluate language ok ctx)]
            (if-let [m (and (contains? r :value) (oversize (:value r) lim))]
              {:error m}
              r)))))
    (catch StackOverflowError _
      {:error "expression recursion is too deep"})))

;;; bounded pool (DESIGN 4.5, Isolated Evaluation, in-process subset)
;; A thread cannot be killed in the JVM, so a timeout interrupts the evaluation and, if it is still
;; running, counts it as stuck. Stuck evaluations hold pool threads, so the damage is bounded:
;; the pool and its queue have fixed sizes, an expression that timed out is refused for a while,
;; and past :max-stuck all evaluation is refused until some of them end.

(def pool-defaults
  "In-process evaluation: :max-threads, :queue (waiting evaluations), :max-stuck (timed-out
   evaluations still running that suspend evaluation) and :quarantine-ms (how long an expression
   that timed out is refused)."
  {:max-threads 16 :queue 64 :max-stuck 8 :quarantine-ms 60000})

(def ^:private thread-factory
  (reify ThreadFactory
    (newThread [_ r] (doto (Thread. r "wf-eval") (.setDaemon true)))))

(defn- make-state
  [{:keys [max-threads queue] :as cfg}]
  (assoc cfg
         :pool (doto (ThreadPoolExecutor. max-threads max-threads 30 TimeUnit/SECONDS
                                          (ArrayBlockingQueue. queue) thread-factory)
                 (.allowCoreThreadTimeOut true))
         :stuck (AtomicInteger.)
         :quarantine (atom {})
         :timeouts (AtomicLong.)
         :rejected (AtomicLong.)))

(defonce ^:private pool-state (atom nil))

(defn configure!
  "Replaces the in-process pool settings (see pool-defaults); evaluations already running finish
   on the old pool."
  [opts]
  (let [old (first (reset-vals! pool-state (make-state (merge pool-defaults opts))))]
    (some-> ^ThreadPoolExecutor (:pool old) .shutdown)))

(defn- current
  []
  (or @pool-state (swap! pool-state #(or % (make-state pool-defaults)))))

(defn stats
  "Counters of the in-process pool."
  []
  (let [{:keys [^ThreadPoolExecutor pool ^AtomicInteger stuck ^AtomicLong timeouts ^AtomicLong rejected
                max-threads max-stuck]} (current)]
    {:max-threads max-threads :max-stuck max-stuck :active (.getActiveCount pool)
     :queued (.size (.getQueue pool)) :stuck (.get stuck) :timeouts (.get timeouts)
     :rejected (.get rejected)}))

(defn- tracked
  "A task for run* that keeps the stuck count: st is 0 queued, 1 running, 2 abandoned by its caller
   while running, 3 finished, 4 withdrawn."
  [{:keys [^AtomicInteger stuck quarantine]} ^AtomicInteger st qk f]
  (fn []
    (when (.compareAndSet st 0 1)
      (try (f)
           (finally
             (when (= 2 (.getAndSet st 3))
               (.decrementAndGet stuck)
               (swap! quarantine dissoc qk)))))))

(defn- refusal
  [^AtomicLong rejected msg]
  (.incrementAndGet rejected)
  {:error msg})

(defrecord InProcess []
  Evaluator
  (run [_ language text ctx {:keys [timeout-ms] :as lim}]
    (let [{:keys [^ThreadPoolExecutor pool ^AtomicInteger stuck quarantine ^AtomicLong timeouts
                  ^AtomicLong rejected max-stuck quarantine-ms] :as p} (current)
          qk [(.getName (class language)) text]
          now (System/currentTimeMillis)]
      (cond
        (> (get @quarantine qk 0) now)
        (refusal rejected "expression exceeded its time limit earlier and is refused for a while")

        (>= (.get stuck) max-stuck)
        (refusal rejected (str "expression evaluation is suspended: " (.get stuck)
                               " timed-out evaluations are still running"))

        :else
        (let [st (AtomicInteger. 0)
              ^Future f (try (.submit pool ^Callable (tracked p st qk #(run* language text ctx lim)))
                             (catch RejectedExecutionException _ nil))]
          (if-not f
            (refusal rejected "expression evaluation capacity is exhausted")
            (try (.get f timeout-ms TimeUnit/MILLISECONDS)
                 (catch TimeoutException _
                   (.cancel f true)
                   (.incrementAndGet timeouts)
                   (cond
                     (.compareAndSet st 1 2)
                     (do (.incrementAndGet stuck)
                         (swap! quarantine (fn [q] (assoc (into {} (filter #(> (val %) now)) q) qk (+ now quarantine-ms))))
                         ;; it may have ended in between
                         (when (= 3 (.get st)) (swap! quarantine dissoc qk)))
                     (.compareAndSet st 0 4) nil)
                   {:error (str "evaluation exceeded " timeout-ms " ms")})
                 (catch ExecutionException e (throw (.getCause e))))))))))

(def in-process (->InProcess))
