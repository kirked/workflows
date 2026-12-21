;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.history.ttl
  "History time to live (DESIGN 6.7), without I/O: reading a time to live, computing removal times,
   the cleanup window and which enforcement settings apply to a definition. Times are UTC."
  (:import (java.time Duration Instant LocalDate LocalTime ZoneOffset)))

(defn days
  "Days in a time to live held as text (\"5\" or \"P5D\"), or nil."
  [s]
  (when (string? s)
    (or (some-> (re-matches #"\d{1,9}" s) parse-long)
        (some-> (re-matches #"P(\d{1,9})D" s) second parse-long))))

(defn removal-time
  "The end of a root run, or the evaluation of a standalone decision, plus the time to live; nil
   without one."
  [^Instant at ttl]
  (when-let [n (days ttl)]
    (.plus at (Duration/ofDays n))))

;;; Window

(defn- minutes
  [hhmm]
  (let [t (LocalTime/parse hhmm)]
    (+ (* 60 (.getHour t)) (.getMinute t))))

(defn- minute-of-day
  [^Instant now]
  (let [t (.atOffset now ZoneOffset/UTC)]
    (+ (* 60 (.getHour t)) (.getMinute t))))

(defn in-window?
  "True when `now` is inside the window; no window means always. A window may cross midnight."
  [{:keys [start end] :as window} now]
  (if-not window
    true
    (let [s (minutes start) e (minutes end) m (minute-of-day now)]
      (if (<= s e) (and (<= s m) (< m e)) (or (<= s m) (< m e))))))

(defn- at-minute
  ^Instant [^LocalDate day m]
  (.toInstant (.atOffset (.atTime day (LocalTime/ofSecondOfDay (* 60 m))) ZoneOffset/UTC)))

(defn next-start
  "The start of the next window opening after `now`, or `now` when one is open; nil without one."
  [{:keys [start] :as window} ^Instant now]
  (when window
    (if (in-window? window now)
      now
      (let [today (LocalDate/ofInstant now ZoneOffset/UTC)
            s (at-minute today (minutes start))]
        (if (.isAfter s now) s (at-minute (.plusDays today 1) (minutes start)))))))

(defn window-times
  "{:start Instant :end Instant} of the window of `now`'s day, the end on the next day when the
   window crosses midnight; as Camunda's cleanup configuration reports it."
  [{:keys [start end]} ^Instant now]
  (let [today (LocalDate/ofInstant now ZoneOffset/UTC)
        s (minutes start) e (minutes end)]
    {:start (at-minute today s)
     :end (at-minute (if (<= e s) (.plusDays today 1) today) e)}))

;;; Enforcement

(defn enforcement
  "{:enforce? :mode} for a process or decision definition key under the :history/ttl config. A
   definition entry overrides the global setting."
  [{:keys [definitions] :as ttl} definition-key]
  (let [d (get definitions definition-key)]
    {:enforce? (boolean (if (contains? d :enforce?) (:enforce? d) (:enforce? ttl)))
     :mode (or (:mode d) (:mode ttl))}))

(defn enabled?
  "True when any removal can happen: enforcement is on globally or for some definition."
  [{:keys [definitions] :as ttl}]
  (boolean (or (:enforce? ttl) (some :enforce? (vals definitions)))))
