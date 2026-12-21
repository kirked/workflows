;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.el.coerce
  "JUEL (EL 2.2) type coercion and operator semantics."
  (:import (java.math BigDecimal BigInteger RoundingMode)))

(defn el-error
  [msg data]
  (throw (ex-info (str "EL error: " msg) (assoc data :type :el/eval-error))))

(defn kind
  "Numeric class of x: :decimal :double :bigint :long, or nil if not a number."
  [x]
  (cond
    (instance? BigDecimal x) :decimal
    (or (instance? Double x) (instance? Float x)) :double
    (or (instance? BigInteger x) (instance? clojure.lang.BigInt x)) :bigint
    (or (instance? Long x) (instance? Integer x) (instance? Short x) (instance? Byte x)) :long))

(defn- bad
  [v to]
  (el-error (str "cannot coerce " (pr-str v) " to " (name to)) {:value v :to to}))

(defn to-string
  [x]
  (cond (nil? x) "" (string? x) x (keyword? x) (name x) :else (str x)))

(defn to-boolean
  [x]
  (cond (nil? x) false
        (boolean? x) x
        (string? x) (= "true" (.toLowerCase ^String x))
        :else (bad x :boolean)))

(defn to-decimal
  ^BigDecimal [x]
  (cond (or (nil? x) (= "" x)) BigDecimal/ZERO
        (instance? BigDecimal x) x
        (#{:double} (kind x)) (BigDecimal/valueOf (double x))
        (#{:long} (kind x)) (BigDecimal/valueOf (long x))
        (= :bigint (kind x)) (BigDecimal. (biginteger x))
        (string? x) (try (BigDecimal. ^String x) (catch NumberFormatException _ (bad x :decimal)))
        :else (bad x :decimal)))

(defn to-bigint
  ^BigInteger [x]
  (cond (or (nil? x) (= "" x)) BigInteger/ZERO
        (= :bigint (kind x)) (biginteger x)
        (= :long (kind x)) (BigInteger/valueOf (long x))
        (= :decimal (kind x)) (.toBigInteger ^BigDecimal x)
        (= :double (kind x)) (.toBigInteger (BigDecimal/valueOf (double x)))
        (string? x) (try (BigInteger. ^String x) (catch NumberFormatException _ (bad x :bigint)))
        :else (bad x :bigint)))

(defn to-long
  [x]
  (cond (or (nil? x) (= "" x)) 0
        (kind x) (.longValue ^Number (if (= :bigint (kind x)) (biginteger x) x))
        (string? x) (try (Long/parseLong ^String x) (catch NumberFormatException _ (bad x :long)))
        :else (bad x :long)))

(defn to-double
  [x]
  (cond (or (nil? x) (= "" x)) 0.0
        (kind x) (.doubleValue ^Number (if (= :bigint (kind x)) (biginteger x) x))
        (string? x) (try (Double/parseDouble ^String x) (catch NumberFormatException _ (bad x :double)))
        :else (bad x :double)))

(defn coerce
  "Coerce v to :boolean :string :long :double :decimal :bigint."
  [v to]
  (case to
    :boolean (to-boolean v) :string (to-string v) :long (to-long v)
    :double (to-double v) :decimal (to-decimal v) :bigint (to-bigint v)))

(defn- float-str?
  [x]
  (and (string? x) (boolean (re-find #"[.eE]" x))))
(defn- float-like?
  [x]
  (or (= :double (kind x)) (float-str? x)))
(defn- k=
  [k a b]
  (or (= k (kind a)) (= k (kind b))))

(defn- arith-class
  [a b]
  (cond (k= :decimal a b) :decimal
        (or (float-like? a) (float-like? b)) (if (k= :bigint a b) :decimal :double)
        (k= :bigint a b) :bigint
        :else :long))

(defn- check-operand
  [x]
  (when-not (or (nil? x) (string? x) (kind x)) (bad x :number)))

(defn- conv
  [cls x]
  (case cls :decimal (to-decimal x) :double (to-double x) :bigint (to-bigint x) :long (to-long x)))

(def ^:private arith-ops
  {:el/+ {:long unchecked-add :double + :decimal #(.add ^BigDecimal %1 ^BigDecimal %2)
          :bigint #(.add ^BigInteger %1 ^BigInteger %2)}
   :el/- {:long unchecked-subtract :double - :decimal #(.subtract ^BigDecimal %1 ^BigDecimal %2)
          :bigint #(.subtract ^BigInteger %1 ^BigInteger %2)}
   :el/* {:long unchecked-multiply :double * :decimal #(.multiply ^BigDecimal %1 ^BigDecimal %2)
          :bigint #(.multiply ^BigInteger %1 ^BigInteger %2)}})

(defn arith
  [op a b]
  (check-operand a) (check-operand b)
  (if (and (nil? a) (nil? b))
    0
    (let [cls (arith-class a b)]
      (let [r ((get-in arith-ops [op cls]) (conv cls a) (conv cls b))]
        (if (= cls :bigint) (bigint r) r)))))

(defn divide
  [a b]
  (check-operand a) (check-operand b)
  (cond
    (and (nil? a) (nil? b)) 0
    (or (k= :decimal a b) (k= :bigint a b))
    (let [d (to-decimal b)]
      (when (zero? (.signum d)) (el-error "division by zero" {}))
      (.divide (to-decimal a) d RoundingMode/HALF_UP))
    :else (/ (double (to-double a)) (double (to-double b)))))

(defn modulo
  [a b]
  (check-operand a) (check-operand b)
  (cond
    (and (nil? a) (nil? b)) 0
    (or (k= :decimal a b) (float-like? a) (float-like? b)) (rem (to-double a) (to-double b))
    (k= :bigint a b) (let [d (to-bigint b)]
                       (when (zero? (.signum d)) (el-error "division by zero" {}))
                       (bigint (.remainder (to-bigint a) d)))
    :else (let [d (to-long b)]
            (when (zero? d) (el-error "division by zero" {}))
            (rem (to-long a) d))))

(defn negate
  [a]
  (check-operand a)
  (cond (nil? a) 0
        (string? a) (if (float-str? a) (- (to-double a)) (unchecked-negate (to-long a)))
        :else (case (kind a)
                :long (unchecked-negate (long a))
                :double (- a)
                :decimal (.negate ^BigDecimal a)
                :bigint (.negate (biginteger a)))))

(defn- cmp-num
  [cls a b]
  (case cls
    :decimal (.compareTo (to-decimal a) (to-decimal b))
    :double (Double/compare (to-double a) (to-double b))
    :bigint (.compareTo (to-bigint a) (to-bigint b))
    :long (Long/compare (to-long a) (to-long b))))

(defn- cmp-class
  [a b]
  (some (fn [k] (when (k= k a b) k)) [:decimal :double :bigint :long]))

(defn el-equals
  [a b]
  (cond
    (and (nil? a) (nil? b)) true
    (or (nil? a) (nil? b)) false
    (cmp-class a b) (let [c (cmp-class a b)]
                      (if (and (= c :double) (or (and (= :double (kind a)) (Double/isNaN (double a)))
                                                 (and (= :double (kind b)) (Double/isNaN (double b)))))
                        false
                        (zero? (cmp-num c a b))))
    (or (boolean? a) (boolean? b)) (= (to-boolean a) (to-boolean b))
    (or (string? a) (string? b)) (= (to-string a) (to-string b))
    :else (= a b)))

(defn el-compare
  "Three-way compare of non-null a and b."
  [a b]
  (cond
    (cmp-class a b) (cmp-num (cmp-class a b) a b)
    (or (string? a) (string? b)) (compare (to-string a) (to-string b))
    (and (instance? Comparable a) (= (class a) (class b))) (compare a b)
    :else (el-error "cannot compare" {:a a :b b})))

(defn relational
  [op a b]
  (if (or (nil? a) (nil? b))
    (and (nil? a) (nil? b) (contains? #{:el/<= :el/>=} op))
    (let [c (el-compare a b)]
      (case op :el/< (neg? c) :el/> (pos? c) :el/<= (<= c 0) :el/>= (>= c 0)))))

(defn el-empty?
  [x]
  (cond (nil? x) true
        (string? x) (= "" x)
        (map? x) (empty? x)
        (coll? x) (empty? x)
        (instance? java.util.Collection x) (.isEmpty ^java.util.Collection x)
        (instance? java.util.Map x) (.isEmpty ^java.util.Map x)
        (.isArray (class x)) (zero? (java.lang.reflect.Array/getLength x))
        :else false))
