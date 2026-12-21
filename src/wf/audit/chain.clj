;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.chain
  "Per-stream hash chain over events (DESIGN 6.5) and the Merkle root used by seals.

   Canonical header bytes (format 1; permanent), in order, big endian:
     0x01 | kind: str | stream-id: 16 | seq: i32 | subject-id: opt-uuid | tenant-id: opt-str |
     type: str | version: i32 | at: i64 epoch micros | actor: opt-str | op-id: 16 |
     root-id: opt-uuid | recorded-at: opt-i64 epoch micros
   str = i32 byte length + UTF-8 (keywords as `ns/name`); opt-x = 0x00 for null, else 0x01 + x.
   Not hashed: period, event_id.
   data-hash = SHA-256(salt(16) | data JSON text, UTF-8); the stored text, not a re-encoding.
   hash = SHA-256(prev-hash(32) | header bytes | data-hash(32)); the first event uses `genesis`.
   Ordering of commits by transaction id is the command service's concern, not this layer."
  (:require [wf.codec :as codec]
            [wf.id :as id])
  (:import (java.io ByteArrayOutputStream DataOutputStream)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest SecureRandom)
           (java.time Instant)
           (java.util Arrays UUID)))

(set! *warn-on-reflection* true)

(def genesis "prev-hash of the first event of a stream." (byte-array 32))

(def ^:private ^SecureRandom rng (SecureRandom.))

(defn sha256
  ^bytes [& parts]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (doseq [p parts] (.update md ^bytes p))
    (.digest md)))

(defn- name*
  ^String [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn- put-str
  [^DataOutputStream o s]
  (let [bs (.getBytes (name* s) StandardCharsets/UTF_8)]
    (.writeInt o (alength bs))
    (.write o bs)))

(defn- put-opt
  [^DataOutputStream o x f]
  (if (nil? x)
    (.writeByte o 0)
    (do (.writeByte o 1) (f o x))))

(defn- put-uuid
  [^DataOutputStream o ^UUID u]
  (.write o (id/uuid->bytes u)))

(defn- micros
  ^long [^Instant at]
  (+ (* 1000000 (.getEpochSecond at)) (quot (.getNano at) 1000)))

(defn header-bytes
  "Canonical bytes of the hashed header fields of an event."
  ^bytes [event]
  (let [bo (ByteArrayOutputStream.)
        o (DataOutputStream. bo)]
    (.writeByte o 1)
    (put-str o (:stream/kind event))
    (put-uuid o (:stream/id event))
    (.writeInt o (int (:seq event)))
    (put-opt o (:subject-id event) put-uuid)
    (put-opt o (:tenant-id event) put-str)
    (put-str o (:type event))
    (.writeInt o (int (:version event)))
    (.writeLong o (micros (:at event)))
    (put-opt o (:actor event) put-str)
    (put-uuid o (:op-id event))
    (put-opt o (:root-id event) put-uuid)
    (put-opt o (:recorded-at event) (fn [^DataOutputStream o t] (.writeLong o (micros t))))
    (.toByteArray bo)))

(defn data-hash
  ^bytes [^bytes salt ^String data-json]
  (sha256 salt (.getBytes data-json StandardCharsets/UTF_8)))

(defn event-hash
  ^bytes [prev-hash event ^bytes dhash]
  (sha256 (or prev-hash genesis) (header-bytes event) dhash))

(defn new-salt
  ^bytes []
  (let [b (byte-array 16)] (.nextBytes rng b) b))

(defn chain-event
  "Adds :data-json, :data-salt, :data-hash, :prev-hash (nil for the first event) and :hash to a
   full event (header and :data). opts :salt overrides the random 16 byte salt."
  ([prev-hash event] (chain-event prev-hash event nil))
  ([prev-hash event {:keys [salt]}]
   (let [json (codec/encode-data (:type event) (:data event) :json)
         salt (or salt (new-salt))
         dh (data-hash salt json)]
     (assoc event
            :data-json json :data-salt salt :data-hash dh
            :prev-hash prev-hash :hash (event-hash prev-hash event dh)))))

(defn- same?
  [a b]
  (and (some? a) (some? b) (Arrays/equals ^bytes a ^bytes b)))

(defn- check
  [prev-hash expected-seq stream-id e]
  (cond
    (not= (:stream/id e) stream-id) :stream-mismatch
    (not= (:seq e) expected-seq) :seq-gap
    (not (same? (or (:prev-hash e) genesis) prev-hash)) :prev-hash-mismatch
    (and (some? (:data-json e))
         (not (same? (:data-hash e) (data-hash (:data-salt e) (:data-json e)))))
    :data-hash-mismatch
    (not (same? (:hash e) (try (event-hash (:prev-hash e) e (:data-hash e))
                               (catch Exception _ nil))))
    :hash-mismatch))

(defn verify-stream
  "Verifies one stream's events in seq order. Erased events (nil :data-json) are checked against
   their stored :data-hash. opts: :start-seq (default 1), :prev-hash (default genesis) for a
   stream verified from a later point. Returns {:ok true :count n :head {:seq :hash}} or
   {:ok false :seq s :reason r}, r one of :stream-mismatch :seq-gap :prev-hash-mismatch
   :data-hash-mismatch :hash-mismatch. Truncation at the tail is not detectable here (seals)."
  ([events] (verify-stream events nil))
  ([events {:keys [start-seq prev-hash] :or {start-seq 1}}]
   (let [stream-id (:stream/id (first events))]
     (loop [[e & more :as es] events
            prev (or prev-hash genesis)
            n start-seq]
       (if (empty? es)
         (cond-> {:ok true :count (- n start-seq)}
           (> n start-seq) (assoc :head {:seq (dec n) :hash prev}))
         (if-some [r (check prev n stream-id e)]
           {:ok false :seq (:seq e) :reason r}
           (recur more (:hash e) (inc n))))))))

;;; Merkle root

(defn- head-bytes
  ^bytes [head]
  (let [[sid & more] head
        h (last more)
        sq (when (= 2 (count more)) (first more))
        bo (ByteArrayOutputStream.)
        o (DataOutputStream. bo)]
    (put-uuid o sid)
    (when sq (.writeInt o (int sq)))
    (.write o ^bytes h)
    (.toByteArray bo)))

(defn- leaf
  ^bytes [head]
  (sha256 (byte-array [0]) (head-bytes head)))
(defn- node
  ^bytes [a b]
  (sha256 (byte-array [1]) a b))

(defn merkle-root
  "Root over stream heads [stream-id hash] or [stream-id seq hash] (the 52 byte form of
   STORAGE 3.1), sorted by unsigned stream id. Leaves and nodes are domain separated; an odd node
   is carried up unchanged. Empty input gives 32 zero bytes."
  ^bytes [heads]
  (let [sorted (sort-by first id/compare-uuid heads)]
    (if (empty? sorted)
      (byte-array 32)
      (loop [level (mapv leaf sorted)]
        (if (= 1 (count level))
          (first level)
          (recur (into [] (map (fn [[a b]] (if b (node a b) a))) (partition-all 2 level))))))))
