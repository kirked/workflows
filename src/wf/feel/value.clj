;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.feel.value
  "Clojure data <-> FEEL engine values. Only plain JVM types cross the
   boundary; Scala wrappers returned by the engine are copied into Clojure data.

   Into the engine:
     nil, boolean, string      unchanged
     integers                  long (BigInt/BigInteger become BigDecimal)
     double, float             BigDecimal via valueOf (shortest decimal; NaN/Inf rejected)
     ratio                     BigDecimal, 34 digits
     keyword, uuid, char       string (keyword keeps its namespace as ns/name)
     Instant                   ZonedDateTime at UTC
     other java.time           unchanged (LocalDate, LocalTime, LocalDateTime,
                               OffsetTime, ZonedDateTime, Duration)
     Period                    year-month (days must be 0) or Duration of days
                               (years and months must be 0)
     map                       context (keys: string or keyword)
     sequential, set, List     list

   Out of the engine:
     whole numbers             long, otherwise BigDecimal
     ZonedDateTime at UTC      Instant (D5.4 :date); other zones stay ZonedDateTime
     context / list            map with string keys / vector
     anything else (java.time, boolean, string, nil) unchanged

   Round trip is exact for these except: doubles come back as BigDecimal or
   long, whole BigDecimals as long, keywords as strings, sets as vectors."
  (:import (java.math BigDecimal BigInteger MathContext)
           (java.time Duration Instant LocalDate LocalDateTime LocalTime
                      OffsetTime Period ZoneOffset ZonedDateTime)
           (java.util ArrayList Collection LinkedHashMap List Map UUID)))

(defn- unsupported
  [x what]
  (throw (ex-info (str "unsupported " what ": " (some-> x class .getName))
                  {:type :unsupported-value :class (some-> x class .getName)})))

(defn- key-name
  [k]
  (cond
    (string? k)  k
    (keyword? k) (subs (str k) 1)
    :else        (unsupported k "context key")))

(defn- period->feel
  [^Period p]
  (let [ym (+ (* 12 (.getYears p)) (.getMonths p))
        d  (.getDays p)]
    (cond
      (zero? d) (.normalized p)
      (zero? ym) (Duration/ofDays d)
      :else (throw (ex-info "period mixes months and days" {:type :unsupported-value :value (str p)})))))

(defn ->feel
  "Clojure value to a value the FEEL engine understands."
  [x]
  (cond
    (nil? x)                        nil
    (or (string? x) (boolean? x))   x
    (or (instance? Long x) (instance? Integer x) (instance? Short x) (instance? Byte x)) (long x)
    (instance? BigDecimal x)        x
    (instance? clojure.lang.BigInt x) (BigDecimal. (.toBigInteger ^clojure.lang.BigInt x))
    (instance? BigInteger x)        (BigDecimal. ^BigInteger x)
    (or (instance? Double x) (instance? Float x))
    (if (or (Double/isNaN (double x)) (Double/isInfinite (double x)))
      (throw (ex-info "NaN and infinity have no FEEL representation" {:type :unsupported-value}))
      (BigDecimal/valueOf (double x)))
    (ratio? x)                      (.divide (BigDecimal. ^BigInteger (biginteger (numerator x)))
                                             (BigDecimal. ^BigInteger (biginteger (denominator x)))
                                             MathContext/DECIMAL128)
    (keyword? x)                    (key-name x)
    (or (uuid? x) (char? x))        (str x)
    (instance? Instant x)           (ZonedDateTime/ofInstant ^Instant x ZoneOffset/UTC)
    (instance? Period x)            (period->feel x)
    (or (instance? LocalDate x) (instance? LocalTime x) (instance? LocalDateTime x)
        (instance? OffsetTime x) (instance? ZonedDateTime x) (instance? Duration x)) x
    (instance? Map x)               (let [m (LinkedHashMap.)]
                                      (doseq [[k v] x] (.put m (key-name k) (->feel v)))
                                      m)
    (or (sequential? x) (set? x) (instance? List x) (instance? Collection x))
    (let [l (ArrayList.)] (doseq [v x] (.add l (->feel v))) l)
    :else (unsupported x "value")))

(defn- number<-
  [n]
  (if (or (instance? Long n) (instance? Integer n) (instance? Short n) (instance? Byte n))
    (long n)
    (let [^BigDecimal bd (cond (instance? BigDecimal n) n
                               (or (instance? Double n) (instance? Float n)) (BigDecimal/valueOf (double n))
                               (instance? BigInteger n) (BigDecimal. ^BigInteger n)
                               :else (BigDecimal. (str n)))
          s (.stripTrailingZeros bd)]
      (if (and (<= (.scale s) 0) (<= (- (.precision s) (.scale s)) 18))
        (.longValueExact s)
        bd))))

(defn <-feel
  "Engine value to Clojure data."
  [x]
  (cond
    (nil? x)                       nil
    (or (string? x) (boolean? x))  x
    (number? x)                    (number<- x)
    (instance? ZonedDateTime x)    (if (= ZoneOffset/UTC (.getZone ^ZonedDateTime x))
                                     (.toInstant ^ZonedDateTime x)
                                     x)
    (or (instance? LocalDate x) (instance? LocalTime x) (instance? LocalDateTime x)
        (instance? OffsetTime x) (instance? Duration x) (instance? Period x)) x
    (instance? Map x)              (persistent!
                                    (reduce (fn [m ^java.util.Map$Entry e]
                                              (assoc! m (str (.getKey e)) (<-feel (.getValue e))))
                                            (transient {}) (.entrySet ^Map x)))
    (instance? List x)             (mapv <-feel x)
    :else (unsupported x "engine result")))
