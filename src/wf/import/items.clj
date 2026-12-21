;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.items
  "Progress of an import (wf.import_items, STORAGE 6.x): one row per thing, so that a stopped import
   resumes and a delta import sees what changed since the warm copy. Not derived from events."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [wf.store.sql :as sql])
  (:import (java.time Instant OffsetDateTime ZoneOffset)
           (java.util Arrays)))

(def ^:private statements (memoize sql/load-statements))

(defn- call
  [{:keys [kind]} db name params]
  (sql/call (statements kind) name db params))

(defn- row
  [r]
  (when r
    (-> (update-keys r #(keyword (str/replace (name %) "_" "-")))
        (update :kind keyword)
        (update :status keyword)
        (update :data #(some-> % (json/read-json :key-fn keyword)))
        (update :updated-at #(cond (instance? OffsetDateTime %) (.toInstant ^OffsetDateTime %)
                                   (instance? java.sql.Timestamp %) (.toInstant ^java.sql.Timestamp %)
                                   :else %)))))

(defn get-item
  [svc db kind source-id]
  (row (call svc db :import-item-get {:kind (name kind) :source-id source-id})))

(defn items
  [svc db kind]
  (mapv row (call svc db :import-items {:kind (name kind)})))

(defn put!
  "Upserts an item: status :pending :done :skipped :failed :withdrawn; :fingerprint bytes, :reason
   text, :data any JSON value."
  [svc db kind source-id {:keys [status fingerprint reason data now]}]
  (call svc db :import-item-put
        {:kind (name kind) :source-id source-id :status (name status) :fingerprint fingerprint
         :reason reason :data (some-> data json/write-json-str)
         :updated-at (.atOffset ^Instant (or now (Instant/now)) ZoneOffset/UTC)}))

(defn delete!
  [svc db kind source-id]
  (call svc db :import-item-delete {:kind (name kind) :source-id source-id}))

(defn counts
  "{kind {status n}} over every item."
  [svc db]
  (reduce (fn [m {:keys [kind status n]}] (assoc-in m [(keyword kind) (keyword status)] (long n)))
          {} (call svc db :import-item-counts {})))

(defn same-fingerprint?
  [^bytes a ^bytes b]
  (and a b (Arrays/equals a b)))

(defn ensure-partition!
  [svc db ^java.time.LocalDate period]
  (call svc db :ensure-partition {:period (java.sql.Date/valueOf period)}))
