;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.timer-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.engine.timer :as timer])
  (:import (java.time Duration Instant LocalDateTime Period ZoneOffset ZonedDateTime)))

(def now (Instant/parse "2026-01-31T10:00:00Z"))
(defn- i
  [s]
  (Instant/parse s))
(defn- due
  [k v & [opts]]
  (:due (timer/arm k v now opts)))
(defn- err
  [k v]
  (try (timer/arm k v now) nil
       (catch clojure.lang.ExceptionInfo e (::timer/error (ex-data e)))))

(deftest durations
  (is (= (i "2026-01-31T11:00:00Z") (due :duration "PT1H")))
  (is (= (i "2026-02-01T10:00:00Z") (due :duration "P1D")))
  (is (= (i "2026-02-28T10:00:00Z") (due :duration "P1M")) "calendar months, clamped")
  (is (= (i "2026-02-07T10:00:01.500Z") (due :duration "P1WT1.5S")))
  (is (= (i "2026-01-31T10:30:00Z") (due :duration (Duration/ofMinutes 30))))
  (is (= (i "2027-01-31T10:00:00Z") (due :duration (Period/ofYears 1))))
  (is (nil? (:repeat (timer/arm :duration "PT1H" now))))
  (doseq [bad ["" "P" "PT" "1H" "PT1X" "tomorrow"]]
    (is (err :duration bad) (pr-str bad))))

(deftest dates
  (is (= (i "2030-01-01T00:00:00Z") (due :date "2030-01-01T00:00:00Z")))
  (is (= (i "2030-01-01T00:00:00Z") (due :date "2030-01-01T01:00:00+01:00")))
  (is (= (i "2030-01-01T09:30:00Z") (due :date "2030-01-01T09:30:00")))
  (is (= (i "2030-01-01T09:30:00Z") (due :date (LocalDateTime/of 2030 1 1 9 30))))
  (is (= (i "2030-01-01T09:30:00Z") (due :date (ZonedDateTime/of 2030 1 1 10 30 0 0 (java.time.ZoneId/of "Europe/Paris")))))
  (is (= (i "2020-01-01T00:00:00Z") (due :date "2020-01-01T00:00:00Z")) "past dates are due at once")
  (is (err :date "soon")))

(deftest cycles
  (testing "R[n]/interval counts down and ends"
    (is (= {:due (i "2026-01-31T10:10:00Z") :repeat "R2/PT10M"} (timer/arm :cycle "R3/PT10M" now)))
    (is (= {:due (i "2026-01-31T10:10:00Z") :repeat "R1/PT10M"}
           (timer/arm :cycle "R2/PT10M" now {:after? true})))
    (is (= {:due (i "2026-01-31T10:10:00Z") :repeat nil} (timer/arm :cycle "R1/PT10M" now))))
  (testing "no count or negative: forever"
    (is (= "R/PT1H" (:repeat (timer/arm :cycle "R/PT1H" now))))
    (is (= "R/PT1H" (:repeat (timer/arm :cycle "R-1/PT1H" now)))))
  (testing "with a start, occurrences are start + k * interval"
    (is (= (i "2026-02-01T00:00:00Z") (due :cycle "R5/2026-02-01T00:00:00Z/PT1H")))
    (is (= (i "2026-01-31T10:10:00Z") (due :cycle "R5/2026-01-31T08:10:00Z/PT30M")))
    (is (= (i "2026-01-31T10:00:00Z") (due :cycle "R5/2026-01-31T08:00:00Z/PT1H")) "on the dot counts")
    (is (= (i "2026-01-31T11:00:00Z") (due :cycle "R5/2026-01-31T08:00:00Z/PT1H" {:after? true}))))
  (testing "cron (Quartz) is next after now and repeats forever"
    (is (= {:due (i "2026-01-31T12:00:00Z") :repeat "0 0 12 * * ?"}
           (timer/arm :cycle "0 0 12 * * ?" now)))
    (is (= (i "2026-01-31T10:05:00Z") (due :cycle "0 0/5 * * * ?")))
    (is (= (i "2026-01-31T10:05:00Z") (due :cycle "0 0/5 * * * ?" {:after? true}))))
  (testing "failures"
    (doseq [bad ["R3/" "R0/PT1H" "R3/PT0S" "R3/a/b/c" "not a cron" "0 0 12 * *"]]
      (is (err :cycle bad) (pr-str bad)))))

(deftest initial-retries
  (doseq [[cycle n] {nil 3 "" 3 "R7/PT1M" 7 "R0/PT1M" 1 "R/PT1M" 3 "PT1M,PT2M,PT3M" 4}]
    (is (= n (timer/initial-retries cycle)) (pr-str cycle))))
