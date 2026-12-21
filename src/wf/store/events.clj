;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.events
  "Event log access for the command service: transaction id, root lock, stream load and insert.
   Stored events are plain maps with the header keys wf.audit.chain hashes, plus :data (decoded),
   :data-json, :data-salt, :data-hash, :prev-hash, :hash, :event-id and :period."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.archive.csv :as csv]
            [wf.codec :as codec]
            [wf.store.dialect :as dialect]
            [wf.store.sql :as sql])
  (:import (java.io StringReader StringWriter)
           (java.sql Date Timestamp)
           (java.time Instant LocalDate OffsetDateTime ZoneOffset)
           (java.util.concurrent.locks ReentrantReadWriteLock)
           (org.postgresql PGConnection)))

(set! *warn-on-reflection* true)

(def ^:private statements (memoize sql/load-statements))

(defn store
  "Statement map and kind for the dialect."
  [kind]
  {:kind kind :stmts (statements kind)})

;; H2 only: commands hold the read side for their whole transaction; a sealer takes the write side
;; to know that no command is mid-flight (the stand-in for txid_current ordering, DESIGN 6.5).
(defonce commit-lock (ReentrantReadWriteLock.))

(defn call-with-commit-lock
  "Calls (f). On the single-node dialect, under the shared side of `commit-lock`."
  [{:keys [kind]} f]
  (if (dialect/single-node? kind)
    (let [l (.readLock ^ReentrantReadWriteLock commit-lock)]
      (.lock l)
      (try (f) (finally (.unlock l))))
    (f)))

(defn- ->instant
  ^Instant [t]
  (cond (nil? t) nil
        (instance? Instant t) t
        (instance? Timestamp t) (.toInstant ^Timestamp t)
        (instance? OffsetDateTime t) (.toInstant ^OffsetDateTime t)
        :else (throw (ex-info "unexpected timestamp class" {:class (class t)}))))

(defn ->date
  ^LocalDate [d]
  (if (instance? Date d) (.toLocalDate ^Date d) d))

(defn- ->odt
  [^Instant t]
  (some-> t (.atOffset ZoneOffset/UTC)))

(defn- kw->text
  ^String [k]
  (subs (str k) 1))

(defn txid!
  "Transaction id (nil on H2). Call before drawing any event id."
  [{:keys [stmts]} tx]
  (:txid (sql/call stmts :txid tx {})))

(defn find-run
  "{:run-id :open :period :root-id} of the run's row, open first, or nil."
  [{:keys [stmts]} tx run-id]
  (when-let [r (or (sql/call stmts :find-open-run tx {:run-id run-id})
                   (sql/call stmts :find-run tx {:run-id run-id}))]
    {:run-id (:run_id r) :open (:open r) :period (->date (:period r)) :root-id (:root_id r)}))

(defn lock-root!
  "Locks the open row of the root run; {:run-id :period} or nil when no open row exists."
  [{:keys [stmts]} tx root-id]
  (when-let [r (sql/call stmts :lock-run tx {:run-id root-id})]
    {:run-id (:run_id r) :period (->date (:period r))}))

(defn row->chain-event
  "A stored row as a map with the keys wf.audit.chain hashes; :data is not decoded."
  [r]
  {:stream/kind (keyword (:stream_kind r)) :stream/id (:stream_id r) :seq (:seq r)
   :root-id (:root_id r) :subject-id (:subject_id r) :tenant-id (:tenant_id r)
   :type (keyword (:type r)) :version (long (:version r))
   :at (->instant (:at r)) :recorded-at (->instant (:recorded_at r))
   :actor (:actor r) :op-id (:op_id r) :period (->date (:period r))
   :event-id (:event_id r)
   :data-json (:data r) :data-salt (:data_salt r) :data-hash (:data_hash r)
   :prev-hash (:prev_hash r) :hash (:hash r)})

(defn- row->event
  [r]
  (let [e (row->chain-event r)
        text (:data-json e)]
    (cond-> e
      text (assoc :data (codec/decode-data (:type e) (:version e) text :json)))))

(defn stream-events
  "Events of one stream in seq order, decoded and upgraded."
  [{:keys [stmts]} tx period stream-id]
  (mapv row->event (sql/call stmts :stream-events tx {:period period :stream-id stream-id})))

(defn insert-event!
  "Inserts one chained event (see wf.audit.chain/chain-event); returns it with :event-id and :period."
  [{:keys [stmts]} tx period e]
  (let [r (sql/call stmts :insert-event tx
                    {:period period :stream-kind (kw->text (:stream/kind e)) :stream-id (:stream/id e)
                     :seq (:seq e) :root-id (:root-id e) :subject-id (:subject-id e)
                     :tenant-id (:tenant-id e) :type (kw->text (:type e)) :version (:version e)
                     :at (->odt (:at e)) :recorded-at (->odt (:recorded-at e)) :actor (:actor e)
                     :op-id (:op-id e) :data (:data-json e) :data-salt (:data-salt e)
                     :data-hash (:data-hash e) :prev-hash (:prev-hash e) :hash (:hash e)})]
    (assoc e :event-id (:event_id r) :period period)))

(defn- hex
  [^bytes b]
  (when b (str "\\x" (.formatHex (java.util.HexFormat/of) b))))

(def ^:private copy-sql
  "COPY wf.events (period, event_id, stream_kind, stream_id, seq, root_id, subject_id, tenant_id,
   type, version, at, recorded_at, actor, op_id, data, data_salt, data_hash, prev_hash, hash)
   FROM STDIN WITH (FORMAT csv)")

(defn- copy-events!
  [tx period evs]
  (let [ids (mapv val (mapcat identity (jdbc/execute! tx ["SELECT nextval('wf.event_ids') AS id FROM generate_series(1, ?) ORDER BY 1"
                                                          (count evs)]
                                                      {:builder-fn rs/as-unqualified-lower-maps})))
        stored (mapv #(assoc %1 :event-id %2 :period period) evs ids)
        w (StringWriter.)]
    (doseq [e stored]
      (csv/write-record w [period (:event-id e) (kw->text (:stream/kind e)) (:stream/id e) (:seq e)
                           (:root-id e) (:subject-id e) (:tenant-id e) (kw->text (:type e))
                           (:version e) (:at e) (:recorded-at e) (:actor e) (:op-id e)
                           (:data-json e) (hex (:data-salt e)) (hex (:data-hash e))
                           (hex (:prev-hash e)) (hex (:hash e))]))
    (.copyIn (.getCopyAPI ^PGConnection (.unwrap ^java.sql.Connection tx PGConnection))
             ^String copy-sql (StringReader. (str w)))
    stored))

(defn insert-events!
  "Inserts chained events of one period, as many as given: with COPY on PostgreSQL, one by one on
   H2. Returns them with :event-id and :period. Call txid! first, as for insert-event!."
  [store tx period evs]
  (if (and (seq evs) (= :postgres (:kind store)))
    (copy-events! tx period evs)
    (mapv #(insert-event! store tx period %) evs)))
