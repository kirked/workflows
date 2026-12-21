;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.coerce
  "API values to JDBC parameters, by column type. Strict: a bad value is an
   error, never a silently different query."
  (:require [clojure.string :as str]
            [wf.id :as id]
            [wf.query.error :as err])
  (:import (java.sql Timestamp)
           (java.time Instant LocalDateTime OffsetDateTime ZoneOffset ZonedDateTime)
           (java.time.format DateTimeFormatter DateTimeParseException)
           (java.util Date UUID)))

(def types #{:uuid :text :int :num :bool :instant})

(def ^:private camunda-date (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSSZ"))

(defn format-date
  "Camunda's default date format, in UTC."
  [^Instant i]
  (.format camunda-date (.atOffset i ZoneOffset/UTC)))

(defn ->instant
  "Instant from temporal objects and ISO or Camunda date text; nil if not a date."
  [v]
  (cond
    (instance? Instant v) v
    (instance? OffsetDateTime v) (.toInstant ^OffsetDateTime v)
    (instance? ZonedDateTime v) (.toInstant ^ZonedDateTime v)
    (instance? Timestamp v) (.toInstant ^Timestamp v)
    (instance? Date v) (.toInstant ^Date v)
    (string? v)
    (or (try (.toInstant (OffsetDateTime/parse ^String v camunda-date))
             (catch DateTimeParseException _ nil))
        (try (.toInstant (OffsetDateTime/parse ^String v))
             (catch DateTimeParseException _ nil))
        (try (.toInstant (.atOffset (LocalDateTime/parse ^String v) ZoneOffset/UTC))
             (catch DateTimeParseException _ nil)))))

(defn- bad
  [what v ctx]
  (err/fail! :bad-value (str "Invalid " what " value for " (:name ctx) ": " (pr-str v))
             (assoc ctx :value v)))

(defn ->param
  "Value for a bind parameter of column type `type`. ctx names the filter for errors."
  [type v ctx]
  (case type
    :uuid (cond (instance? UUID v) v
                (and (string? v) (not (str/blank? v))) (id/text->uuid v)
                (integer? v) (id/text->uuid (str v))
                :else (bad "id" v ctx))
    :text (cond (string? v) v
                (or (number? v) (boolean? v) (keyword? v)) (str (if (keyword? v) (name v) v))
                :else (bad "text" v ctx))
    :int (cond (integer? v) (long v)
               (and (string? v) (re-matches #"-?\d{1,18}" v)) (parse-long v)
               :else (bad "integer" v ctx))
    :num (cond (instance? BigDecimal v) v
               (number? v) (bigdec v)
               (and (string? v) (re-matches #"-?\d+(\.\d+)?([eE][+-]?\d+)?" v)) (bigdec v)
               :else (bad "number" v ctx))
    :bool (cond (boolean? v) v
                (= "true" v) true
                (= "false" v) false
                :else (bad "boolean" v ctx))
    :instant (if-let [i (->instant v)]
               (.atOffset ^Instant i ZoneOffset/UTC)
               (bad "date" v ctx))))

(defn ->list
  "Collection of values; a string is split on commas (GET parameters)."
  [v ctx]
  (cond
    (string? v) (into [] (comp (map str/trim) (remove str/blank?)) (str/split v #","))
    (sequential? v) (vec v)
    (set? v) (vec v)
    :else (err/fail! :bad-value (str "Expected a list for " (:name ctx)) (assoc ctx :value v))))

(defn ->output
  "Normalises a JDBC result value to its column type (Instant, UUID, long...)."
  [type v]
  (when (some? v)
    (case type
      :instant (->instant v)
      :uuid (if (instance? UUID v) v (UUID/fromString (str v)))
      :int (long v)
      :num (bigdec v)
      :bool (boolean v)
      :text (str v))))
