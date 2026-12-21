;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.el.eval
  "Pure evaluator. Bean calls without a recorded result unwind via an ::invoke signal."
  (:require [clojure.string :as str]
            [wf.el.coerce :as c]
            [wf.el.spin :as spin])
  (:import (java.time Duration Instant LocalDate LocalDateTime OffsetDateTime ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.util Date)
           (java.util.regex Pattern)))

(defrecord Implicit [kind data])

(def implicit-names #{"execution" "task" "externalTask" "caseExecution" "authenticatedUserId"})
(def ^:private implicit-ctx-key {"execution" :execution "task" :task "externalTask" :external-task})

(def implicit-props
  {"execution" #{"id" "processInstanceId" "processBusinessKey" "businessKey" "processDefinitionId"
                 "currentActivityId" "currentActivityName" "activityInstanceId" "eventName"
                 "parentId" "tenantId" "superExecutionId" "rootProcessInstanceId"}
   "task" #{"id" "name" "assignee" "owner" "description" "priority" "dueDate" "followUpDate"
            "createTime" "processInstanceId" "processDefinitionId" "executionId" "taskDefinitionKey"
            "eventName" "tenantId" "parentTaskId"}
   "externalTask" #{"id" "topicName" "workerId" "retries" "errorMessage" "errorDetails"
                    "processInstanceId" "processDefinitionId" "processDefinitionKey" "activityId"
                    "activityInstanceId" "executionId" "priority" "businessKey" "tenantId"}})

(def builtin-fns {"currentUser" #{0} "currentUserGroups" #{0} "now" #{0} "dateTime" #{0}
                  "S" #{1} "JSON" #{1} "XML" #{1}})

(defn- kebab
  [^String p]
  (keyword (str/lower-case (str/replace p #"([a-z0-9])([A-Z])" "$1-$2"))))

(defn- lookup
  "[found? v] for string key k in a map keyed by strings or keywords."
  [m k]
  (cond (contains? m k) [true (get m k)]
        (contains? m (keyword k)) [true (get m (keyword k))]
        :else [false nil]))

(defn- invoke!
  [req]
  (throw (ex-info "invoke" {::invoke req})))

(defn- plain
  "Value as passed to beans: implicit objects become plain maps."
  [ctx v]
  (if (instance? Implicit v)
    (assoc (:data v) :variables (:vars ctx))
    v))

(defn- resolve-ref
  [ctx n]
  (let [k (implicit-ctx-key n)]
    (cond
      (and k (contains? ctx k)) (->Implicit n (get ctx k))
      (= n "caseExecution") nil
      (= n "authenticatedUserId") (:authenticated-user-id ctx)
      :else
      (let [[found v] (lookup (:vars ctx) n)]
        (cond
          found v
          (contains? (:beans ctx) n) (c/el-error (str "bean " n " used as a value") {:name n})
          :else (c/el-error (str "unresolved identifier " n) {:name n :kind :unresolved}))))))

(defn- prop-get
  [base k]
  (let [p (c/to-string k)]
    (cond
      (nil? base) nil
      (instance? Implicit base)
      (let [[found v] (let [d (:data base)]
                        (let [[f1 v1] (lookup d p)]
                          (if f1 [f1 v1] [(contains? d (kebab p)) (get d (kebab p))])))]
        (cond found v
              (contains? (implicit-props (:kind base)) p) nil
              :else (c/el-error (str "no property " p " on " (:kind base)) {:property p})))
      (map? base) (second (lookup base p))
      (instance? java.util.Map base) (.get ^java.util.Map base p)
      :else (c/el-error (str "cannot read property " p) {:property p :base (class base)}))))

(defn- index-get
  [base k]
  (cond
    (nil? base) nil
    (nil? k) nil
    (instance? Implicit base) (prop-get base k)
    (map? base) (if (string? k) (second (lookup base k)) (get base k))
    (instance? java.util.Map base) (.get ^java.util.Map base k)
    (or (sequential? base) (instance? java.util.List base) (.isArray (class base)))
    (let [i (c/to-long k)
          v (if (.isArray (class base)) (vec base) base)]
      (if (and (>= i 0) (< i (count v))) (nth v i) nil))
    :else (c/el-error "cannot index value" {:base (class base)})))

(defn- ->coll
  [x]
  (cond (nil? x) [] (map? x) (vec (vals x)) (coll? x) x :else (vec x)))

(defn- ->instant
  ^Instant [x]
  (cond (instance? Instant x) x
        (instance? Date x) (.toInstant ^Date x)
        :else (c/el-error "not a date" {:value x})))

(defn- date-plus
  [unit sign]
  (fn [d [n]] (.plus (->instant d) (Duration/ofSeconds (* sign (c/to-long n) unit)))))

(defn- single-result
  [r]
  (when (next (->coll r)) (c/el-error "more than one decision result" {}))
  (first (->coll r)))

(defn- single-entry
  [r]
  (when r
    (let [m (if (map? r) r (single-result r))]
      (when (next m) (c/el-error "more than one entry in the decision result" {}))
      (some-> (first m) val))))

;; name -> {:arity #{..} :f (fn [recv args ctx])}. Receiver type is checked inside f.
(defn- str-recv
  [r m]
  (if (string? r) r (c/el-error (str m " needs a string") {:method m})))

(defn- sized
  [r]
  (long (cond (string? r) (count r) (coll? r) (count r) (instance? java.util.Collection r) (.size ^java.util.Collection r)
        (instance? java.util.Map r) (.size ^java.util.Map r)
        :else (c/el-error "size of unsupported value" {}))))

;; Joda uses Y for year-of-era; java.time's Y is week-year
(defn- joda-pattern
  [^String p]
  (apply str (map (fn [seg] (if (str/starts-with? seg "'") seg (str/replace seg \Y \y)))
                  (re-seq #"'[^']*'|[^']+" p))))

(defn- format-date
  [d pattern]
  (.format (DateTimeFormatter/ofPattern (joda-pattern (c/to-string pattern))) (.atOffset (->instant d) ZoneOffset/UTC)))

(defn- date-cal
  "Calendar arithmetic in UTC: unit is a ZonedDateTime method name."
  [d n f]
  (.toInstant ^java.time.ZonedDateTime (f (.atZone (->instant d) ZoneOffset/UTC) (c/to-long n))))

(defn- parse-date
  ^Instant [s]
  (let [s (c/to-string s)
        try-p (fn [f] (try (f) (catch java.time.format.DateTimeParseException _ nil)))]
    (or (try-p #(Instant/parse s))
        (try-p #(.toInstant (OffsetDateTime/parse s)))
        (try-p #(.toInstant (LocalDateTime/parse s) ZoneOffset/UTC))
        (try-p #(.toInstant (.atStartOfDay (LocalDate/parse s)) ZoneOffset/UTC))
        (c/el-error "unparseable date" {:value s}))))

(defn- interruptible
  "s as a CharSequence that throws once the thread is interrupted, so a catastrophic regex
   can be cancelled."
  ^CharSequence [^String s]
  (reify CharSequence
    (length [_] (.length s))
    (charAt [_ i]
      (when (.isInterrupted (Thread/currentThread)) (c/el-error "evaluation interrupted" {}))
      (.charAt s i))
    (subSequence [_ a b] (.subSequence s a b))
    (toString [_] s)))

(defn- regex
  [r]
  (try (Pattern/compile (c/to-string r))
       (catch java.util.regex.PatternSyntaxException e
         (c/el-error (str "bad regex: " (.getDescription e)) {:regex r}))))

(defn- exec-recv
  [r m]
  (if (and (instance? Implicit r) (= "execution" (:kind r)))
    r
    (c/el-error (str m " needs the execution") {:method m})))

(def value-methods
  {"size" {:arity #{0} :f (fn [r _ _] (sized r))}
   "length" {:arity #{0} :f (fn [r _ _] (long (count (str-recv r "length"))))}
   "isEmpty" {:arity #{0} :f (fn [r _ _] (c/el-empty? r))}
   "equals" {:arity #{1} :f (fn [r [a] _] (= (if (instance? Implicit r) (:data r) r) a))}
   "equalsIgnoreCase" {:arity #{1} :f (fn [r [a] _] (.equalsIgnoreCase ^String (str-recv r "equalsIgnoreCase") (c/to-string a)))}
   "contains" {:arity #{1}
               :f (fn [r [a] _] (if (string? r)
                                  (str/includes? r (c/to-string a))
                                  (boolean (some #(= a %) (if (map? r) (keys r) (->coll r))))))}
   "containsKey" {:arity #{1} :f (fn [r [a] _] (and (map? r) (first (lookup r (c/to-string a)))))}
   "containsValue" {:arity #{1} :f (fn [r [a] _] (boolean (some #(= a %) (->coll r))))}
   "get" {:arity #{1} :f (fn [r [a] _] (index-get r a))}
   "keySet" {:arity #{0} :f (fn [r _ _] (if (map? r) (set (keys r)) (c/el-error "not a map" {})))}
   "values" {:arity #{0} :f (fn [r _ _] (if (map? r) (vec (vals r)) (c/el-error "not a map" {})))}
   "indexOf" {:arity #{1} :f (fn [r [a] _] (if (string? r) (long (.indexOf ^String r (c/to-string a)))
                                              (long (.indexOf ^java.util.List (vec r) a))))}
   "startsWith" {:arity #{1} :f (fn [r [a] _] (str/starts-with? (str-recv r "startsWith") (c/to-string a)))}
   "endsWith" {:arity #{1} :f (fn [r [a] _] (str/ends-with? (str-recv r "endsWith") (c/to-string a)))}
   "toUpperCase" {:arity #{0} :f (fn [r _ _] (str/upper-case (str-recv r "toUpperCase")))}
   "toLowerCase" {:arity #{0} :f (fn [r _ _] (str/lower-case (str-recv r "toLowerCase")))}
   "trim" {:arity #{0} :f (fn [r _ _] (str/trim (str-recv r "trim")))}
   "concat" {:arity #{1} :f (fn [r [a] _] (str (str-recv r "concat") (c/to-string a)))}
   "replace" {:arity #{2} :f (fn [r [a b] _] (str/replace (str-recv r "replace") (c/to-string a) (c/to-string b)))}
   "substring" {:arity #{1 2}
                :f (fn [r args _]
                     (let [s (str-recv r "substring") [b e] (map c/to-long args)
                           e (or e (count s))]
                       (when-not (<= 0 b e (count s)) (c/el-error "substring out of range" {}))
                       (subs s b e)))}
   "matches" {:arity #{1} :f (fn [r [a] _] (.matches (.matcher (regex a) (interruptible (str-recv r "matches")))))}
   "replaceAll" {:arity #{2} :f (fn [r [a b] _] (.replaceAll (.matcher (regex a) (interruptible (str-recv r "replaceAll"))) (c/to-string b)))}
   "replaceFirst" {:arity #{2} :f (fn [r [a b] _] (.replaceFirst (.matcher (regex a) (interruptible (str-recv r "replaceFirst"))) (c/to-string b)))}
   "split" {:arity #{1 2} :f (fn [r [a n] _]
                               (let [s (interruptible (str-recv r "split"))]
                                 (vec (if n (.split (regex a) s (int (c/to-long n))) (.split (regex a) s)))))}
   "toString" {:arity #{0 1}
               :f (fn [r args _]
                   (cond (seq args) (format-date r (first args))
                         (instance? wf.el.spin.Spin r) (spin/to-text r)
                         :else (c/to-string r)))}
   "toInstant" {:arity #{0} :f (fn [r _ _] (->instant r))}
   "parse" {:arity #{1} :f (fn [_ [a] _] (parse-date a))}
   "plusWeeks" {:arity #{1} :f (fn [r a _] ((date-plus 604800 1) r a))}
   "minusWeeks" {:arity #{1} :f (fn [r a _] ((date-plus 604800 -1) r a))}
   "plusMonths" {:arity #{1} :f (fn [r [n] _] (date-cal r n #(.plusMonths ^java.time.ZonedDateTime %1 %2)))}
   "minusMonths" {:arity #{1} :f (fn [r [n] _] (date-cal r n #(.minusMonths ^java.time.ZonedDateTime %1 %2)))}
   "plusYears" {:arity #{1} :f (fn [r [n] _] (date-cal r n #(.plusYears ^java.time.ZonedDateTime %1 %2)))}
   "minusYears" {:arity #{1} :f (fn [r [n] _] (date-cal r n #(.minusYears ^java.time.ZonedDateTime %1 %2)))}
   ;; DmnDecisionResult and its entry maps
   "getSingleResult" {:arity #{0} :f (fn [r _ _] (single-result r))}
   "getFirstResult" {:arity #{0} :f (fn [r _ _] (first (->coll r)))}
   "getResultList" {:arity #{0} :f (fn [r _ _] r)}
   "getSingleEntry" {:arity #{0} :f (fn [r _ _] (single-entry r))}
   "getFirstEntry" {:arity #{0} :f (fn [r _ _] (first (vals (if (map? r) r (first (->coll r))))))}
   "getEntry" {:arity #{1} :f (fn [r [a] _] (index-get r a))}
   "getEntryMap" {:arity #{0} :f (fn [r _ _] r)}
   "collectEntries" {:arity #{1} :f (fn [r [a] _] (vec (keep #(index-get % a) (->coll r))))}
   "getVariableNames" {:arity #{0} :f (fn [r _ ctx] (exec-recv r "getVariableNames")
                                         (into (sorted-set) (map #(if (keyword? %) (name %) (str %))) (keys (:vars ctx))))}
   ;; side effect: surfaces as an :invoke on bean "execution"; the engine applies it and re-runs
   "setVariable" {:arity #{2} :f (fn [r args ctx]
                                    (exec-recv r "setVariable")
                                    (let [k ["execution" "setVariable" (vec args)]]
                                      (if (contains? (:invoked ctx) k)
                                        (get (:invoked ctx) k)
                                        (invoke! {:bean "execution" :method "setVariable" :args (vec args)}))))}
   "intValue" {:arity #{0} :f (fn [r _ _] (c/to-long r))}
   "longValue" {:arity #{0} :f (fn [r _ _] (c/to-long r))}
   "doubleValue" {:arity #{0} :f (fn [r _ _] (c/to-double r))}
   "plusSeconds" {:arity #{1} :f (fn [r a _] ((date-plus 1 1) r a))}
   "plusMinutes" {:arity #{1} :f (fn [r a _] ((date-plus 60 1) r a))}
   "plusHours" {:arity #{1} :f (fn [r a _] ((date-plus 3600 1) r a))}
   "plusDays" {:arity #{1} :f (fn [r a _] ((date-plus 86400 1) r a))}
   "minusSeconds" {:arity #{1} :f (fn [r a _] ((date-plus 1 -1) r a))}
   "minusMinutes" {:arity #{1} :f (fn [r a _] ((date-plus 60 -1) r a))}
   "minusHours" {:arity #{1} :f (fn [r a _] ((date-plus 3600 -1) r a))}
   "minusDays" {:arity #{1} :f (fn [r a _] ((date-plus 86400 -1) r a))}
   "isBefore" {:arity #{1} :f (fn [r [a] _] (.isBefore (->instant r) (->instant a)))}
   "isAfter" {:arity #{1} :f (fn [r [a] _] (.isAfter (->instant r) (->instant a)))}
   "getMillis" {:arity #{0} :f (fn [r _ _] (.toEpochMilli (->instant r)))}
   "toDate" {:arity #{0} :f (fn [r _ _] (Date/from (->instant r)))}
   "getVariable" {:arity #{1} :f (fn [r [a] ctx] (when (instance? Implicit r) (second (lookup (:vars ctx) (c/to-string a)))))}
   "getVariableLocal" {:arity #{1} :f (fn [r [a] ctx] (when (instance? Implicit r)
                                                          (second (lookup (or (:local-vars ctx) (:vars ctx)) (c/to-string a)))))}
   "hasVariable" {:arity #{1} :f (fn [r [a] ctx] (and (instance? Implicit r) (first (lookup (:vars ctx) (c/to-string a)))))}})

(defn value-method?
  "m/n is a String, collection, Map, date or Spin method (so a call on a variable, not a bean)."
  [m n]
  (boolean (or (when-let [v (value-methods m)] (contains? (:arity v) n))
               (spin/method-names m))))

(defn- getter
  [m]
  (when-let [[_ p] (re-matches #"(?:get|is)([A-Z]\w*)" m)]
    (when (not= p "Class") (str (str/lower-case (subs p 0 1)) (subs p 1)))))

(defn known-method?
  "Is m (with arity n) a method that can be called on some value?"
  [m n]
  (boolean
   (or (when-let [v (value-methods m)] (contains? (:arity v) n))
       (spin/method-names m)
       (and (zero? n) (getter m)))))

(defn- call-method
  [ctx recv m args]
  (cond
    (instance? wf.el.spin.Spin recv)
    (if (contains? (spin/methods-by-kind (:kind recv)) m)
      (spin/call recv m args)
      (c/el-error (str "no method " m " on Spin value") {:method m}))
    (and (instance? Implicit recv) (zero? (count args)) (getter m)
         (not (contains? value-methods m)))
    (prop-get recv (getter m))
    :else
    (let [spec (value-methods m)]
      (when-not (and spec (contains? (:arity spec) (count args)))
        (c/el-error (str "method not allowed: " m "/" (count args)) {:method m}))
      (when (nil? recv) (c/el-error (str "method " m " called on null") {:method m}))
      ((:f spec) recv args ctx))))

(declare ev)

(defn- call-fn
  [ctx f args]
  (when-not (contains? (get builtin-fns f) (count args))
    (c/el-error (str "unknown function or arity: " f) {:function f}))
  (case f
    "currentUser" (:user-id ctx)
    "currentUserGroups" (:user-groups ctx)
    ("now" "dateTime") (or (:now ctx) (c/el-error "no clock in context" {}))
    "S" (spin/make nil (first args))
    "JSON" (spin/make :json (first args))
    "XML" (spin/make :xml (first args))))

(defn- ev-method
  [ctx [_ target m args]]
  (let [plain-ref (when (= :el/ref (first target)) (second target))
        resolvable? (fn [n] (let [k (implicit-ctx-key n)]
                              (or (and k (contains? ctx k))
                                  (= n "caseExecution") (= n "authenticatedUserId")
                                  (first (lookup (:vars ctx) n)))))]
    (if (and plain-ref (not (resolvable? plain-ref)) (contains? (:beans ctx) plain-ref))
      (let [argv (mapv #(plain ctx (ev ctx %)) args)
            k [plain-ref m argv]]
        (when-not (contains? (get-in (:beans ctx) [plain-ref]) m)
          (c/el-error (str "unknown bean method " plain-ref "." m) {:bean plain-ref :method m}))
        (if (contains? (:invoked ctx) k)
          (get (:invoked ctx) k)
          (invoke! {:bean plain-ref :method m :args argv})))
      (let [recv (ev ctx target)]
        (call-method ctx recv m (mapv #(ev ctx %) args))))))

(defn ev
  [ctx ast]
  (when (.isInterrupted (Thread/currentThread)) (c/el-error "evaluation interrupted" {}))
  (case (first ast)
    :el/lit (second ast)
    :el/ref (resolve-ref ctx (second ast))
    :el/prop (prop-get (ev ctx (second ast)) (nth ast 2))
    :el/index (let [b (ev ctx (second ast))] (index-get b (ev ctx (nth ast 2))))
    :el/fn (call-fn ctx (second ast) (mapv #(ev ctx %) (nth ast 2)))
    :el/method (ev-method ctx ast)
    :el/neg (c/negate (ev ctx (second ast)))
    :el/not (not (c/to-boolean (ev ctx (second ast))))
    :el/empty (c/el-empty? (ev ctx (second ast)))
    :el/if (if (c/to-boolean (ev ctx (second ast))) (ev ctx (nth ast 2)) (ev ctx (nth ast 3)))
    :el/concat (apply str (map #(c/to-string (ev ctx %)) (second ast)))
    :el/and (and (c/to-boolean (ev ctx (nth ast 1))) (c/to-boolean (ev ctx (nth ast 2))))
    :el/or (or (c/to-boolean (ev ctx (nth ast 1))) (c/to-boolean (ev ctx (nth ast 2))))
    (let [[op a b] ast
          x (ev ctx a)
          y (ev ctx b)]
      (case op
        (:el/+ :el/- :el/*) (c/arith op x y)
        :el/div (c/divide x y)
        :el/mod (c/modulo x y)
        :el/== (c/el-equals x y)
        :el/!= (not (c/el-equals x y))
        (:el/< :el/> :el/<= :el/>=) (c/relational op x y)))))

(defn evaluate
  "Returns {:value v} or {:invoke {:bean :method :args}}. Throws ex-info with :type :el/eval-error."
  [ast ctx]
  (try {:value (plain ctx (ev ctx ast))}
       (catch clojure.lang.ExceptionInfo e
         (if-let [req (::invoke (ex-data e))]
           {:invoke req}
           (throw e)))))
