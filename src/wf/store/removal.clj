;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.removal
  "Removal jobs (DESIGN 6.7): what a deletion in :erase or :purge mode leaves for the `clean`
   process, written in the deleting transaction.

   A job is a `wf.jobs` row of kind `removal` whose payload is
     {\"items\" [{\"stream-id\" .. \"period\" \"yyyy-mm-dd\" \"seqs\" [..] \"seq\" n \"event-id\" n \"mode\" \"erase\"|\"purge\"}]}
   one item per :history/deleted event; `seq` and `event-id` locate that event. Only a deletion of a
   whole stream (empty seqs) can be purged; anything else is erased."
  (:require [charred.api :as json]
            [wf.store.dialect :as dialect]
            [wf.store.sql :as sql])
  (:import (java.time ZoneOffset)))

(defn item-mode
  "The mode an item is carried out in: :purge only for a whole stream."
  [mode seqs]
  (if (and (= :purge mode) (empty? seqs)) :purge :erase))

(defn event-mode
  "The mode recorded in a :history/deleted event for a deletion of `seqs` in configured `mode`."
  [mode seqs]
  (if (= :hide mode) :hide (item-mode mode seqs)))

(defn- item
  [{:keys [seq event-id period data] :as e}]
  {"stream-id" (str (:target-stream-id data))
   "period" (str period)
   "seqs" (vec (:seqs data))
   "seq" seq
   "event-id" event-id
   "mode" (name (item-mode (:mode data) (:seqs data)))
   "stream" (str (:stream/id e))})

(defn enqueue!
  "Adds one removal job for the :history/deleted events in `stored` (other events are ignored)
   when `mode` is :erase or :purge; returns its id, else nil. `svc` needs :store and :ids."
  [{:keys [store ids]} tx mode stored]
  (let [deletions (filter #(and (= :history/deleted (:type %)) (#{:erase :purge} (get-in % [:data :mode])))
                          stored)]
    (when (and (#{:erase :purge} mode) (seq deletions))
      (let [job-id (ids)
            stmts (:stmts store)]
        (sql/call stmts :insert-removal-job tx
                  {:job-id job-id
                   :created-at (.atOffset (:at (first deletions)) ZoneOffset/UTC)})
        (sql/call stmts :set-job-payload tx
                  {:job-id job-id :payload (json/write-json-str {"items" (mapv item deletions)})})
        job-id))))

(defn pending
  "Number of removal jobs not yet done."
  [{:keys [stmts]} db]
  (long (:n (sql/call stmts :removal-count db {}))))

(defn drop-period!
  "Detaches and drops the partitions of a past month (PostgreSQL); true when done, nil on H2.
   Throws while a derived table still holds rows of the month."
  [{:keys [kind stmts]} db period]
  (when-not (dialect/single-node? kind)
    (sql/call stmts :drop-partitions db {:period period})
    true))
