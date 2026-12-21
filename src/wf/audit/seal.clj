;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.seal
  "Signed seals over the event log (DESIGN 6.5).
   A seal covers the events with ids in (previous last-event-id, last-event-id]. Its `heads` are,
   for each stream with events in that range, the stream id, the highest seq and that event's
   hash (52 bytes each, sorted by unsigned stream id); `root` is their Merkle root
   (wf.audit.chain/merkle-root). Format 1, permanent:
     hash = SHA-256('wf-seal-1' | seal-id: i64 | last-event-id: i64 | root: 32 | prev-hash: 32)
   with 32 zero bytes for the first seal's prev-hash. The signature is Ed25519 over `hash`.
   `created_at` and `key_id` are not hashed; the signature binds the key."
  (:require [wf.audit.anchor :as anchor]
            [wf.audit.chain :as chain]
            [wf.audit.keys :as keys]
            [wf.id :as id]
            [wf.store.events :as events]
            [wf.store.seals :as store])
  (:import (java.nio ByteBuffer)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.time.temporal ChronoUnit)))

(set! *warn-on-reflection* true)

(def head-size 52)

(defn heads->bytes
  "Heads [stream-id seq hash] as one byte array, sorted by unsigned stream id."
  ^bytes [heads]
  (let [sorted (sort-by first id/compare-uuid heads)
        bb (ByteBuffer/allocate (* head-size (count sorted)))]
    (doseq [[sid sq ^bytes h] sorted]
      (.put bb (id/uuid->bytes sid))
      (.putInt bb (int sq))
      (.put bb h))
    (.array bb)))

(defn bytes->heads
  "Inverse of heads->bytes; nil when the length is not a whole number of heads."
  [^bytes bs]
  (when (zero? (mod (alength bs) head-size))
    (let [bb (ByteBuffer/wrap bs)]
      (vec (repeatedly (/ (alength bs) head-size)
                       #(let [u (id/bytes->uuid (let [b (byte-array 16)] (.get bb b) b))
                              sq (.getInt bb)
                              h (let [b (byte-array 32)] (.get bb b) b)]
                          [u sq h]))))))

(defn seal-hash
  ^bytes [{:keys [seal-id last-event-id root prev-hash]}]
  (chain/sha256 (.getBytes "wf-seal-1" StandardCharsets/UTF_8)
                (.array (doto (ByteBuffer/allocate 16) (.putLong (long seal-id)) (.putLong (long last-event-id))))
                root
                (or prev-hash chain/genesis)))

(defn- now
  ^Instant []
  (.truncatedTo (Instant/now) ChronoUnit/MICROS))

(defn build
  "A signed seal map from the previous seal ({:seal-id :hash} or nil), the new bound and heads."
  [ring prev bound heads created-at]
  (let [seal {:seal-id (inc (long (or (:seal_id prev) 0)))
              :last-event-id bound
              :heads (heads->bytes heads)
              :root (chain/merkle-root heads)
              :prev-hash (:hash prev)
              :created-at created-at}
        h (seal-hash seal)
        [key-id sig] (keys/sign ring h)]
    (assoc seal :hash h :key-id key-id :signature sig)))

(defn seal-once!
  "Seals the events committed since the last seal. opts: :ds :kind :ring, :wait-ms (default 5000),
   :clock (fn -> Instant). Returns {:status :sealed :seal s}, {:status :idle} (nothing new),
   {:status :deferred :blocked n} (an older transaction is still open) or {:status :busy}."
  [{:keys [ds kind ring wait-ms clock] :or {clock now}}]
  (let [st (events/store kind)]
    (store/call-in-window
     st ds {:wait-ms (or wait-ms 5000)}
     (fn [tx bound]
       (let [prev (store/last-seal st tx)
             from (long (or (:last_event_id prev) 0))]
         (if (<= bound from)
           {:status :idle}
           (let [heads (store/range-heads st tx from bound)]
             (if (empty? heads)
               {:status :idle}
               (let [seal (build ring prev bound heads (clock))]
                 (store/insert-seal! st tx seal)
                 {:status :sealed :seal seal})))))))))

(defn anchor-pending!
  "Writes to the anchor every seal after its latest. Returns the number written."
  [{:keys [ds kind anchor]}]
  (let [st (events/store kind)
        done (long (or (:seal-id (anchor/latest anchor)) 0))
        seals (store/list-seals st ds done)]
    (doseq [s seals] (anchor/append! anchor (anchor/record s)))
    (count seals)))

(defn status
  "Seal status for the API and metrics. opts: :ds :kind :anchor, :clock."
  [{:keys [ds kind anchor clock] :or {clock now}}]
  (let [st (events/store kind)
        t (clock)
        last-seal (store/last-seal st ds)
        un (store/unsealed st ds (long (or (:last_event_id last-seal) 0)))
        a (some-> anchor anchor/latest)
        secs (fn [^Instant i] (when i (/ (.toMillis (java.time.Duration/between i t)) 1000.0)))]
    {:last-seal (when last-seal
                  {:seal-id (:seal_id last-seal) :last-event-id (:last_event_id last-seal)
                   :hash (anchor/->hex (:hash last-seal))
                   :created-at (str (store/->instant (:created_at last-seal)))})
     :age-seconds (when last-seal (secs (store/->instant (:created_at last-seal))))
     :unsealed-events (:count un)
     :oldest-unsealed-age-seconds (secs (:oldest un))
     :anchor {:last-seal-id (:seal-id a)
              :lag (- (long (or (:seal_id last-seal) 0)) (long (or (:seal-id a) 0)))}}))
