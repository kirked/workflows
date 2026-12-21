;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.id
  "Identifiers (DESIGN 6.8): UUIDv7 generation and API text <-> UUID conversion."
  (:require [clojure.string :as str])
  (:import (java.nio ByteBuffer)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest SecureRandom)
           (java.util UUID)))

(set! *warn-on-reflection* true)

;;; UUIDv7

(def ^:private ^SecureRandom secure-random (SecureRandom.))

(defn- system-random
  ^long []
  (.nextLong secure-random))

(defn- make-uuid
  "Version 7 layout: 48 bit ms, version, 12 bit counter, variant, 62 random bits."
  ^UUID [^long ms ^long counter ^long rnd]
  (UUID. (bit-or (bit-shift-left ms 16) 0x7000 (bit-and counter 0xFFF))
         (bit-or Long/MIN_VALUE (bit-and rnd 0x3FFFFFFFFFFFFFFF))))

(defn make-generator
  "Returns a thread-safe zero-arg fn producing UUIDv7s that increase strictly,
   even within one millisecond or if the clock steps back. clock: fn -> epoch
   ms; random: fn -> long. Both default to the system's."
  ([] (make-generator System/currentTimeMillis system-random))
  ([clock random]
   (let [state (volatile! [-1 0])]
     (fn []
       (locking state
         (let [now           (long (clock))
               [last-ms ctr] @state
               [ms c]        (cond
                               (> now last-ms)    [now (bit-and (long (random)) 0x7FF)]
                               (< ctr 0xFFF)      [last-ms (inc (long ctr))]
                               :else              [(inc (long last-ms)) 0])]
           (vreset! state [ms c])
           (make-uuid ms c (random))))))))

(def ^:private default-generator (make-generator))

(defn uuid7 "A new UUIDv7."
  ^UUID []
  (default-generator))

;;; Ordering and bytes

(defn compare-uuid
  "Unsigned 128 bit comparison; matches byte-wise and lower case text order
   (java.util.UUID/compareTo is signed)."
  ^long [^UUID a ^UUID b]
  (let [c (Long/compareUnsigned (.getMostSignificantBits a) (.getMostSignificantBits b))]
    (if (zero? c)
      (Long/compareUnsigned (.getLeastSignificantBits a) (.getLeastSignificantBits b))
      c)))

(defn uuid->bytes
  ^bytes [^UUID u]
  (-> (ByteBuffer/allocate 16)
      (.putLong (.getMostSignificantBits u))
      (.putLong (.getLeastSignificantBits u))
      (.array)))

(defn bytes->uuid
  ^UUID [^bytes bs]
  (let [bb (ByteBuffer/wrap bs)]
    (UUID. (.getLong bb) (.getLong bb))))

(defn tombstone-id
  "Id of the tombstone stream of a purged stream: derived, so it can be found without a lookup."
  ^UUID [^UUID stream-id]
  (UUID/nameUUIDFromBytes (.getBytes (str "wf-tombstone:" stream-id) StandardCharsets/UTF_8)))

(defn history-stream-id
  "Id of the stream holding the imported history of a run (DESIGN 11.5): derived from the run's."
  ^UUID [^UUID run-id]
  (UUID/nameUUIDFromBytes (.getBytes (str "wf-import:history|" run-id) StandardCharsets/UTF_8)))

(defn period-id
  "Id of the archive stream of a period (`yyyy-mm`): derived, so it can be found without a lookup."
  ^UUID [^String period]
  (UUID/nameUUIDFromBytes (.getBytes (str "wf-period:" period) StandardCharsets/UTF_8)))

(defn version
  ^long [^UUID u]
  (bit-and (bit-shift-right (.getMostSignificantBits u) 12) 0xF))

;;; API text <-> UUID

(def ^:private uuid-re #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
(def ^:private number-re #"0|[1-9][0-9]{0,18}")
(def ^:private v8-bits 0x8000)

;; Numbers: msb is just the version nibble; lsb is variant bits then the
;; number (62 bits). Hashes set the top msb bit, so the two never collide.
(def ^:private max-number (bit-shift-left 1 62))

(defn- number->uuid
  ^UUID [^long n]
  (UUID. v8-bits (bit-or Long/MIN_VALUE n)))

(defn- uuid->number
  "The number held by u, or nil."
  [^UUID u]
  (when (and (= v8-bits (.getMostSignificantBits u))
             (neg? (.getLeastSignificantBits u)))
    (bit-and (.getLeastSignificantBits u) 0x3FFFFFFFFFFFFFFF)))

(defn- hash->uuid
  ^UUID [^String s]
  (let [h (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8))
        bb (ByteBuffer/wrap h)
        msb (bit-or Long/MIN_VALUE
                    (bit-and-not (.getLong bb) 0xF000)
                    v8-bits)
        lsb (bit-or Long/MIN_VALUE (bit-and (.getLong bb) 0x3FFFFFFFFFFFFFFF))]
    (UUID. msb lsb)))

(defn text->uuid
  "UUID for any API id text; never throws. Lower case non-v8 UUID text is itself,
   a canonical whole number is embedded, anything else is hashed. nil gives nil."
  ^UUID [s]
  (when (some? s)
    (let [^String s (str s)]
      (cond
        (and (re-matches uuid-re s)
             (not= 8 (version (UUID/fromString s))))
        (UUID/fromString s)

        (and (re-matches number-re s) (< (bigint s) max-number))
        (number->uuid (parse-long s))

        :else (hash->uuid s)))))

(defn uuid->text
  "API text for a stored UUID: the number, or the UUID text. Exact inverse of
   text->uuid for numbers and UUIDs; hashed ids show as their UUID."
  ^String [^UUID u]
  (when u
    (if-some [n (uuid->number u)] (str n) (str u))))

;;; Prefixed forms

(def ^:private max-id-length 64)

(defn- prefixed
  [prefix ^UUID u]
  (let [s (str prefix ":" (uuid->text u))]
    (if (> (count s) max-id-length) (uuid->text u) s)))

(defn definition-text
  "key:version:id, or just id when too long."
  [k v ^UUID u] (prefixed (str k ":" v) u))

(defn activity-text
  "activity:id, or just id when too long."
  [activity ^UUID u] (prefixed activity u))

(defn parse-definition
  "{:id uuid :key k :version v}; key and version are nil when no prefix was given."
  [s]
  (if-some [[_ k v i] (and (string? s) (re-matches #"(?s)(.+):([0-9]+):([^:]*)" s))]
    {:id (text->uuid i) :key k :version (parse-long v)}
    {:id (text->uuid s)}))

(defn parse-activity
  "{:id uuid :activity a}; activity is nil when no prefix was given."
  [s]
  (if-some [[_ a i] (and (string? s) (re-matches #"(?s)(.+):([^:]*)" s))]
    {:id (text->uuid i) :activity a}
    {:id (text->uuid s)}))

(defn prefix-ok?
  "True when the parsed prefix (nil parts are unchecked) equals the row's values."
  [parsed row]
  (every? (fn [[pk rk]] (or (nil? (get parsed pk)) (= (get parsed pk) (get row rk))))
          {:key :key, :version :version, :activity :activity}))
