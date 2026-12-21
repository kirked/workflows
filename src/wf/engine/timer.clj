;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.engine.timer
  "Pure due-date computation for timer definitions; UTC throughout, no clock access.

     (arm :duration \"PT1H\" now)           => {:due Instant}
     (arm :date \"2030-01-01T00:00:00Z\" now) => {:due Instant}
     (arm :cycle \"R3/PT10M\" now)          => {:due Instant :repeat \"R2/PT10M\"}

   :repeat is the remainder of a cycle to re-arm after the job fires (nil when exhausted),
   as Camunda's job `repeat`; pass it back as the :cycle value with {:after? true}. Cycle forms:
   ISO 8601 R[n]/interval, R[n]/start/interval (occurrences at start + k*interval), and Quartz
   cron (as Camunda); cron and R without n repeat forever. A value may be a string or a java.time
   object. Failures throw ex-info with ::error."
  (:require [clojure.string :as str])
  (:import (com.cronutils.model CronType)
           (com.cronutils.model.definition CronDefinitionBuilder)
           (com.cronutils.model.time ExecutionTime)
           (com.cronutils.parser CronParser)
           (java.time Duration Instant LocalDate LocalDateTime OffsetDateTime Period ZoneOffset
                      ZonedDateTime)))

(defn- fail
  [msg]
  (throw (ex-info msg {::error msg})))

(defn- utc
  ^ZonedDateTime [^Instant i]
  (.atZone i ZoneOffset/UTC))

(def ^:private interval-re
  #"P(?:(\d+)Y)?(?:(\d+)M)?(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?)?")

(defn- interval
  "{:period :duration} from an ISO 8601 duration string, Duration or Period."
  [x]
  (cond
    (instance? Duration x) {:period Period/ZERO :duration x}
    (instance? Period x) {:period x :duration Duration/ZERO}
    :else
    (let [s (str/trim (str x))
          [_ y mo w d h mi sec :as m] (re-matches interval-re s)
          n #(if % (Long/parseLong %) 0)]
      (when (or (nil? m) (= "P" s) (str/ends-with? s "T")) (fail (str "invalid duration " (pr-str s))))
      {:period (Period/of (int (n y)) (int (n mo)) (int (+ (* 7 (n w)) (n d))))
       :duration (-> (Duration/ofHours (n h)) (.plusMinutes (n mi))
                     (.plusMillis (if sec (long (* 1000 (Double/parseDouble sec))) 0)))})))

(defn- plus
  ^ZonedDateTime [^ZonedDateTime t {:keys [^Period period ^Duration duration]}]
  (-> t (.plus period) (.plus duration)))

(defn- zero-iv?
  [{:keys [^Period period ^Duration duration]}]
  (and (.isZero period) (.isZero duration)))

(defn ->instant
  "Instant from an ISO 8601 string (offset optional, UTC assumed) or a java.time value."
  ^Instant [x]
  (cond
    (instance? Instant x) x
    (instance? ZonedDateTime x) (.toInstant ^ZonedDateTime x)
    (instance? OffsetDateTime x) (.toInstant ^OffsetDateTime x)
    (instance? LocalDateTime x) (.toInstant ^LocalDateTime x ZoneOffset/UTC)
    (instance? LocalDate x) (.toInstant (.atStartOfDay ^LocalDate x ZoneOffset/UTC))
    (string? x)
    (let [s (str/trim x)]
      (try (Instant/parse s)
           (catch java.time.format.DateTimeParseException _
             (try (.toInstant (OffsetDateTime/parse s))
                  (catch java.time.format.DateTimeParseException _
                    (try (.toInstant (LocalDateTime/parse s) ZoneOffset/UTC)
                         (catch java.time.format.DateTimeParseException _
                           (fail (str "invalid date " (pr-str s))))))))))
    :else (fail (str "invalid date " (pr-str x)))))

(def ^:private cron-parser
  (delay (CronParser. (CronDefinitionBuilder/instanceDefinitionFor CronType/QUARTZ))))

(defn- cron-next
  ^Instant [s ^Instant now]
  (let [cron (try (.parse ^CronParser @cron-parser ^String s)
                  (catch IllegalArgumentException e (fail (str "invalid cron " (pr-str s) ": " (ex-message e)))))
        nxt (.nextExecution (ExecutionTime/forCron cron) (utc now))]
    (if (.isPresent nxt) (.toInstant ^ZonedDateTime (.get nxt)) (fail (str "cron never fires: " s)))))

(def ^:private iso-cycle #"R(-?\d*)/(.+)")

(defn- iso-cycle-due
  [[_ n tail] ^Instant now after?]
  (let [reps (when (seq n) (Long/parseLong n))
        parts (str/split tail #"/")
        [start iv] (case (count parts)
                     1 [nil (interval (first parts))]
                     2 [(->instant (first parts)) (interval (second parts))]
                     (fail (str "invalid cycle " (pr-str tail))))]
    (when (zero-iv? iv) (fail "cycle interval is zero"))
    (when (and reps (clojure.core/zero? reps)) (fail "cycle has no repetitions"))
    {:due (if start
            (loop [t (utc start) i 0]
              (when (> i 1000000) (fail "cycle start too far in the past"))
              (if (if after? (.isAfter (.toInstant t) now) (not (.isBefore (.toInstant t) now)))
                (.toInstant t)
                (recur (plus t iv) (inc i))))
            (.toInstant (plus (utc now) iv)))
     :repeat (cond (or (nil? reps) (neg? reps)) (str "R/" tail)
                   (> reps 1) (str "R" (dec reps) "/" tail))}))

(defn arm
  "{:due Instant :repeat remainder-or-nil}; :repeat only for :cycle. kind is :date, :duration
   or :cycle. With {:after? true} an occurrence at exactly `now` does not count (re-arming)."
  ([kind value now] (arm kind value now nil))
  ([kind value ^Instant now {:keys [after?]}]
   (case kind
     :date {:due (->instant value)}
     :duration {:due (.toInstant (plus (utc now) (interval value)))}
     :cycle (let [s (str/trim (str value))]
              (if-let [m (re-matches iso-cycle s)]
                (iso-cycle-due m now after?)
                {:due (cron-next s now) :repeat s}))
     (fail (str "unknown timer kind " kind)))))

(def default-retries 3)

(defn initial-retries
  "Retries of a new job: R<n> gives n, a list of k intervals k + 1."
  [cycle]
  (if (str/blank? cycle)
    default-retries
    (let [s (str/trim cycle)
          [_ n] (re-matches iso-cycle s)]
      (min 100 (cond
                 (nil? n) (inc (count (str/split s #",")))
                 (re-matches #"\d+" n) (max 1 (parse-long n))
                 :else default-retries)))))

(defn retry-plan
  "{:retries n :due Instant-or-nil} after a failure, as Camunda's DefaultJobRetryCmd. `cycle` is
   the failedJobRetryTimeCycle text (R<n>/<interval>, or a comma list of intervals) or nil;
   `retries` the job's current count; `first?` whether it has not failed before."
  [cycle retries first? ^Instant now]
  (let [left {:retries (max 0 (dec (or retries default-retries))) :due nil}]
    (if (str/blank? cycle)
      left
      (try
        (let [s (str/trim cycle)
              [_ n tail] (re-matches iso-cycle s)
              ivs (if tail
                    [(last (str/split tail #"/"))]
                    (mapv str/trim (str/split s #",")))
              n' (cond (not first?) (:retries left)
                       tail (max 0 (dec (if (seq n) (Long/parseLong n) default-retries)))
                       :else (count ivs))
              i (if first? 0 (max 0 (min (dec (count ivs)) (- (count ivs) (dec (or retries 1))))))]
          {:retries n' :due (:due (arm :duration (nth ivs i) now))})
        (catch RuntimeException _ left)))))
