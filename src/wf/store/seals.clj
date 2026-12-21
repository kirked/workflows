;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.seals
  "Database side of sealing (DESIGN 6.5): the window in which event ids up to a bound are known to
   be final, seal rows, and the event scan used by verify."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.store.dialect :as dialect]
            [wf.store.events :as events]
            [wf.store.sql :as sql])
  (:import (java.sql Timestamp)
           (java.time Instant LocalDate OffsetDateTime ZoneOffset)
           (java.util.concurrent TimeUnit)
           (java.util.concurrent.locks ReentrantReadWriteLock)))

(set! *warn-on-reflection* true)

(def ^:private lock-key
  ;; arbitrary constant shared by all nodes
  7740290115)

(def ^:private poll-ms 50)

(defn- now-ms
  ^long []
  (System/currentTimeMillis))

(defn call-in-window
  "Runs (f tx bound) in a transaction where every event with id <= bound is committed or rolled
   back for good, and returns its value. Else returns {:status :deferred :blocked n} or
   {:status :busy}.
   PostgreSQL: after taking the sealing lock, reads the sequence, then takes a transaction id of
   its own and waits up to :wait-ms for older transactions to end. Commands take theirs before
   drawing ids (wf.store.events/txid!), so any id <= bound belongs to an older transaction.
   H2: holds the write side of the commit lock, so no command is mid-flight."
  [{:keys [kind stmts]} ds {:keys [wait-ms] :or {wait-ms 5000}} f]
  (if (dialect/single-node? kind)
    (let [l (.writeLock ^ReentrantReadWriteLock events/commit-lock)]
      (if (.tryLock l (long wait-ms) TimeUnit/MILLISECONDS)
        (try
          (jdbc/with-transaction [tx ds]
            (f tx (long (:bound (sql/call stmts :seq-bound tx {})))))
          (finally (.unlock l)))
        {:status :deferred :blocked :commands}))
    (jdbc/with-transaction [tx ds]
      (if-not (:locked (sql/call stmts :try-seal-lock tx {:key lock-key}))
        {:status :busy}
        (let [bound (long (:bound (sql/call stmts :seq-bound tx {})))
              _ (events/txid! {:stmts stmts} tx)
              deadline (+ (now-ms) (long wait-ms))]
          (loop []
            (let [n (long (:n (sql/call stmts :older-open tx {})))]
              (cond
                (zero? n) (f tx bound)
                (< (now-ms) deadline) (do (Thread/sleep (long poll-ms)) (recur))
                :else {:status :deferred :blocked n}))))))))

(defn last-seal
  [{:keys [stmts]} db]
  (sql/call stmts :last-seal db {}))

(defn ->instant
  ^Instant [t]
  (cond (nil? t) nil
        (instance? Instant t) t
        (instance? Timestamp t) (.toInstant ^Timestamp t)
        (instance? OffsetDateTime t) (.toInstant ^OffsetDateTime t)
        :else (throw (ex-info "unexpected timestamp class" {:class (class t)}))))

(defn- seal-row
  [r]
  {:seal-id (:seal_id r) :last-event-id (:last_event_id r) :heads (:heads r) :root (:root r)
   :prev-hash (:prev_hash r) :hash (:hash r) :key-id (:key_id r) :signature (:signature r)
   :created-at (->instant (:created_at r))})

(defn list-seals
  "Seals after `after` (default 0) in order, as maps."
  ([store db] (list-seals store db 0))
  ([{:keys [stmts]} db after]
   (mapv seal-row (sql/call stmts :list-seals db {:after after}))))

(defn insert-seal!
  [{:keys [stmts]} tx {:keys [seal-id last-event-id heads root prev-hash hash key-id signature created-at]}]
  (sql/call stmts :insert-seal tx
            {:seal-id seal-id :last-event-id last-event-id :heads heads :root root
             :prev-hash prev-hash :hash hash :key-id key-id :signature signature
             :created-at (.atOffset ^Instant created-at ZoneOffset/UTC)}))

(defn range-heads
  "Highest [stream-id seq hash] of each stream among events with id in (from, to]."
  [{:keys [stmts]} tx from to]
  (->> (sql/call stmts :range-heads tx {:from from :to to})
       (reduce (fn [m {:keys [stream_id seq hash]}]
                 (let [cur (get m stream_id)]
                   (if (and cur (>= (long (first cur)) (long seq)))
                     m
                     (assoc m stream_id [seq hash]))))
               {})
       (mapv (fn [[sid [sq h]]] [sid sq h]))))

(defn unsealed
  "{:count n :oldest instant-or-nil} of events with id above `after`."
  [{:keys [stmts]} db after]
  (let [r (sql/call stmts :unsealed db {:after after})]
    {:count (long (:n r)) :oldest (->instant (:oldest r))}))

(defn event-before
  "{:seq :hash} of the event at `seq` of a stream, or nil."
  [{:keys [stmts]} db stream-id seq]
  (when-let [r (sql/call stmts :event-before db {:stream-id stream-id :seq seq})]
    {:seq (:seq r) :hash (:hash r)}))

(defn stream-exists?
  [{:keys [stmts]} db stream-id]
  (pos? (long (:n (sql/call stmts :stream-exists db {:stream-id stream-id})))))

(defn- select-sql
  [kind]
  (str "SELECT period, event_id, stream_kind, stream_id, seq, root_id, subject_id, tenant_id, type,"
       " version, at, recorded_at, actor, op_id, "
       (if (= :postgres kind) "CAST(data AS text) AS data" "data")
       ", data_salt, data_hash, prev_hash, hash FROM wf.events"))

(defn reduce-events
  "Reduces over stored events ordered by stream and seq, as chain events (see
   wf.store.events/row->chain-event), without holding them all. opts: :stream-id, :period
   (LocalDate), :from-event-id (only events with a higher id)."
  [{:keys [kind]} ds {:keys [stream-id period from-event-id]} f init]
  (let [conds (cond-> []
                stream-id (conj ["stream_id = ?" stream-id])
                period (conj ["period = ?" (java.sql.Date/valueOf ^LocalDate period)])
                from-event-id (conj ["event_id > ?" from-event-id]))
        sql (str (select-sql kind)
                 (when (seq conds) (str " WHERE " (str/join " AND " (map first conds))))
                 " ORDER BY stream_id, seq, period")]
    (jdbc/with-transaction [tx ds]
      (with-open [ps (jdbc/prepare tx (into [sql] (map second) conds) {:fetch-size 2000})]
        (reduce (fn [acc row] (f acc (events/row->chain-event (into {} row))))
                init
                (jdbc/plan ps nil {:builder-fn rs/as-unqualified-lower-maps}))))))

(defn deletions
  "Map of target stream id to what :history/deleted events (modes :erase and :purge) allow to be
   erased: a set of seqs, or :all when one of them names the whole stream."
  [{:keys [kind]} ds decode]
  (let [rows (jdbc/execute! ds [(str "SELECT "
                                     (if (= :postgres kind) "CAST(data AS text) AS data" "data")
                                     " FROM wf.events WHERE type = 'history/deleted'")]
                            {:builder-fn rs/as-unqualified-lower-maps})]
    (reduce (fn [m {:keys [data]}]
              (let [d (try (decode data) (catch Exception _ nil))
                    sid (:target-stream-id d)]
                (cond
                  (not (and d (#{:erase :purge} (:mode d)))) m
                  (empty? (:seqs d)) (assoc m sid :all)
                  (= :all (get m sid)) m
                  :else (update m sid (fnil into #{}) (:seqs d)))))
            {} rows)))
