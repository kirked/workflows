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
           (java.util.concurrent ExecutionException ExecutorService Executors ThreadFactory
                                 TimeoutException TimeUnit)))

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

(defn- scala-seq [^Iterator it]
  (loop [acc []] (if (.hasNext it) (recur (conj acc (.next it))) acc)))

(defn- scala-children [x]
  (cond
    (instance? camundajar.impl.scala.Product x)
    (scala-seq (.productIterator ^camundajar.impl.scala.Product x))
    (instance? camundajar.impl.scala.collection.Iterable x)
    (scala-seq (.iterator ^camundajar.impl.scala.collection.Iterable x))))

(defn- ref-names [x]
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

(defn enabled? [settings lang]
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

(defn limits [settings lang]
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

(defn- run* [language text ctx {:keys [max-depth] :as lim}]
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

(def ^:private pool
  (delay (Executors/newCachedThreadPool
          (reify ThreadFactory
            (newThread [_ r] (doto (Thread. r "wf-eval") (.setDaemon true)))))))

;; the timeout is cooperative: a runaway thread is abandoned, not killed
(defrecord InProcess []
  Evaluator
  (run [_ language text ctx {:keys [timeout-ms] :as lim}]
    (let [f (.submit ^ExecutorService @pool ^Callable (fn [] (run* language text ctx lim)))]
      (try (.get f timeout-ms TimeUnit/MILLISECONDS)
           (catch TimeoutException _
             (.cancel f true)
             {:error (str "evaluation exceeded " timeout-ms " ms")})
           (catch ExecutionException e (throw (.getCause e)))))))

(def in-process (->InProcess))
