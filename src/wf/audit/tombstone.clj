;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.tombstone
  "Tombstones (DESIGN 6.7): after a stream is purged, a :stream/purged event in a stream of its own
   records its last seq and hash. `verify` accepts the stream's absence from the log, and its
   heads in earlier seals, only through one of these. The tombstone is hashed, chained and sealed
   like any event, so it cannot be added afterwards without being reported."
  (:require [wf.codec :as codec]
            [wf.id :as id]
            [wf.store.events :as events]
            [wf.store.sql :as sql])
  (:import (java.util Arrays HexFormat)))

(set! *warn-on-reflection* true)

(defn hex
  ^String [^bytes bs]
  (.formatHex (HexFormat/of) bs))

(defn for-stream
  "The :stream/purged data of a purged stream, or nil."
  [{:keys [stmts]} db stream-id]
  (when-let [r (sql/call stmts :get-tombstone db {:stream-id (id/tombstone-id stream-id)})]
    (when (:data r)
      (codec/decode-data :stream/purged 1 (:data r) :json))))

(defn removal-ok
  "A verify :removal-ok? function over `ds`: true when a tombstone covers the head (stream, seq,
   hash) of a seal. Heads below the last purged seq are accepted on the strength of the tombstone
   alone; the last one must match its recorded hash."
  [kind ds]
  (let [st (events/store kind)]
    (fn [stream-id sq ^bytes h]
      (let [t (for-stream st ds stream-id)]
        (boolean
         (and t
              (<= (long sq) (long (:through-seq t)))
              (or (< (long sq) (long (:through-seq t)))
                  (and h (= (hex h) (:last-hash t))))))))))
