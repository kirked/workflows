;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.verify
  "Verification of the event log against its seals and the external anchor (DESIGN 6.5).

   Checks, over the whole log or a scope:
   - seals: ids, links, hashes, Merkle roots and Ed25519 signatures of trusted keys;
   - events: each stream's hash chain, seqs without gaps, event ids rising with seq;
   - heads: the highest event of every stream in each seal's range is what the seal recorded, which
     exposes edits, insertions, truncation and removal of whole streams that a chain alone cannot;
   - anchor: its own line chain, hashes and signatures, and agreement with the database's seals.
   Events after the last seal are counted, not checked; a change there is not detectable yet.
   Not covered: `period` (not hashed), file contents, derived tables.

   Result {:ok :findings [{:type :severity ...}] ...}; :ok is false on any :error finding."
  (:require [wf.audit.anchor :as anchor]
            [wf.audit.chain :as chain]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.codec :as codec]
            [wf.store.events :as events]
            [wf.store.seals :as store])
  (:import (java.util Arrays)))

(set! *warn-on-reflection* true)

(defn- same?
  [a b]
  (and (some? a) (some? b) (Arrays/equals ^bytes a ^bytes b)))

(defn- finding
  [type & kvs]
  (apply array-map :type type :severity :error kvs))

(defn- warn
  [f]
  (assoc f :severity :warn))

;;; Seals

(defn check-seals
  "Findings about the seals themselves, and each seal's parsed heads map (nil when unreadable).
   A :partial? run of seals (an export) is taken as starting at its first seal: no gap or link
   check for it."
  ([ring seals] (check-seals ring seals nil))
  ([ring seals {:keys [partial?]}]
   (loop [[s & more] seals, prev nil, findings [], expected []]
     (if (nil? s)
       [findings expected]
       (let [{:keys [seal-id last-event-id heads root prev-hash hash key-id signature]} s
             at (fn [type & kvs] (apply finding type :seal-id seal-id kvs))
             parsed (seal/bytes->heads heads)
             ids (map first parsed)
             fs (cond-> []
                  (and (not (and partial? (nil? prev)))
                       (not= seal-id (inc (long (or (:seal-id prev) 0)))))
                  (conj (at :seal-gap :expected (inc (long (or (:seal-id prev) 0)))))

                  (and (not (and partial? (nil? prev)))
                       (if prev
                         (not (same? prev-hash (:hash prev)))
                         (some? prev-hash)))
                  (conj (at :seal-link-broken))

                  (and prev (<= (long last-event-id) (long (:last-event-id prev))))
                  (conj (at :seal-bound-not-rising))

                  (nil? parsed) (conj (at :seal-heads-malformed))

                  (and parsed (not= (count ids) (count (set ids))))
                  (conj (at :seal-heads-duplicate))

                  (and parsed (not (same? root (chain/merkle-root parsed))))
                  (conj (at :seal-root-mismatch))

                  (not (same? hash (seal/seal-hash s)))
                  (conj (at :seal-hash-mismatch))

                  true
                  (as-> fs
                        (let [r (keys/check ring key-id seal-id (or hash (byte-array 0)) (or signature (byte-array 0)))]
                          (cond-> fs (not= :ok r) (conj (at :seal-signature-invalid :reason r :key-id key-id))))))]
         (recur more s (into findings fs)
                (conj expected (when parsed (into {} (map (fn [[sid sq h]] [sid [sq h]])) parsed)))))))))

;;; Anchor

(defn- check-anchor
  [ring anchor seals]
  (let [entries (anchor/read-all anchor)
        by-id (into {} (map (juxt :seal-id identity)) seals)
        fs (volatile! [])
        add! (fn [f] (vswap! fs conj f))]
    (loop [[{:keys [line record error]} & more :as es] entries, prev nil]
      (when (seq es)
        (when (= :line-chain error)
          (add! (finding :anchor-line-chain-broken :line line)))
        (if (or (nil? record) (and error (not= :line-chain error)))
          (do (add! (finding :anchor-unreadable :line line)) (recur more prev))
          (let [{:keys [seal-id last-event-id root prev-hash hash key-id signature]} record
                at (fn [type & kvs] (apply finding type :line line :seal-id seal-id kvs))
                dec* (fn [h] (try (anchor/hex-> h) (catch Exception _ nil)))
                rec {:seal-id seal-id :last-event-id last-event-id :root (dec* root)
                     :prev-hash (some-> prev-hash dec*)}
                h (dec* hash)
                sg (dec* signature)]
            (cond
              (or (nil? (:root rec)) (nil? h) (nil? sg) (and prev-hash (nil? (:prev-hash rec))))
              (add! (at :anchor-forged :reason :malformed))

              (not (same? h (seal/seal-hash rec)))
              (add! (at :anchor-forged :reason :hash))

              :else
              (let [r (keys/check ring key-id seal-id h sg)]
                (when (not= :ok r) (add! (at :anchor-forged :reason r :key-id key-id)))))
            (when (not= seal-id (inc (long (or (:seal-id prev) 0))))
              (add! (at :anchor-gap :expected (inc (long (or (:seal-id prev) 0))))))
            (when (and prev (not= prev-hash (:hash prev)))
              (add! (at :anchor-link-broken)))
            (if-let [db (by-id seal-id)]
              (when-not (and (= last-event-id (:last-event-id db))
                             (= hash (anchor/->hex (:hash db)))
                             (= root (anchor/->hex (:root db)))
                             (= key-id (:key-id db))
                             (= signature (anchor/->hex (:signature db))))
                (add! (at :anchor-mismatch)))
              (add! (at :seal-missing)))
            (recur more record)))))
    (let [anchored (into #{} (keep (comp :seal-id :record)) entries)
          lag (count (remove #(anchored (:seal-id %)) seals))]
      (cond-> @fs
        (pos? lag) (conj (warn (finding :anchor-lag :count lag)))))))

;;; Events

(defn seal-index
  "Index of the first seal whose bound is >= event-id, or nil."
  [^longs bounds ^long event-id]
  (let [n (alength bounds)]
    (when (and (pos? n) (<= event-id (aget bounds (dec n))))
      (loop [lo 0, hi (dec n)]
        (if (< lo hi)
          (let [mid (quot (+ lo hi) 2)]
            (if (>= (aget bounds mid) event-id) (recur lo mid) (recur (inc mid) hi)))
          lo)))))

(defn erasable?
  "May the event's data be gone, given what deletions allow for its stream? The deletion records
   themselves are never erased."
  [allowed {:keys [seq type]}]
  (and (not (#{:history/deleted :stream/purged} type))
       (or (= :all allowed) (contains? (or allowed #{}) seq))))

(defn- finish-stream
  "Checks one stream's events (in seq order) and folds its heads into acc."
  [{:keys [st ds bounds deletions partial?]} acc sid events]
  (let [first-seq (:seq (first events))
        pred (when (and partial? (> (long first-seq) 1))
               (store/event-before st ds sid (dec (long first-seq))))
        chain-opts (when (and partial? (> (long first-seq) 1))
                     {:start-seq first-seq :prev-hash (:hash pred)})
        chained (if (and partial? (> (long first-seq) 1) (nil? pred))
                  {:ok false :seq first-seq :reason :predecessor-missing}
                  (chain/verify-stream events chain-opts))
        fs (cond-> []
             (not (:ok chained))
             (conj (finding :chain-broken :stream-id sid :seq (:seq chained) :reason (:reason chained)))

             (some (fn [[a b]] (>= (long (:event-id a)) (long (:event-id b)))) (partition 2 1 events))
             (conj (finding :event-order :stream-id sid)))
        fs (into fs
                 (for [e events
                       :when (and (nil? (:data-json e))
                                  (not (erasable? (get deletions sid) e)))]
                   (finding :erased-without-deletion :stream-id sid :seq (:seq e))))
        acc (-> acc
                (update :findings into fs)
                (update :streams inc)
                (update :events + (count events))
                (update :seen assoc sid (:seq (peek events))))]
    (reduce (fn [acc e]
              (if-let [i (seal-index bounds (:event-id e))]
                (update acc :actual update [i sid]
                        (fn [cur] (if (and cur (>= (long (first cur)) (long (:seq e)))) cur [(:seq e) (:hash e)])))
                (update acc :unsealed inc)))
            acc events)))

(defn- scan-events
  [{:keys [st ds] :as ctx} scan-opts]
  (let [flush (fn [acc]
                (if-let [sid (:cur acc)]
                  (-> (finish-stream ctx acc sid (:buf acc)) (assoc :cur nil :buf []))
                  acc))
        done (store/reduce-events
              st ds scan-opts
              (fn [acc e]
                (let [acc (if (and (:cur acc) (not= (:cur acc) (:stream/id e))) (flush acc) acc)]
                  (-> acc (assoc :cur (:stream/id e)) (update :buf conj e))))
              {:cur nil :buf [] :findings [] :streams 0 :events 0 :seen {} :actual {} :unsealed 0})]
    (flush done)))

(defn- compare-heads
  [{:keys [st ds removal-ok?]} acc seals expected {:keys [stream-id from-index period?]}]
  (let [{:keys [actual seen]} acc
        in-scope? (fn [sid] (cond stream-id (= sid stream-id) period? (contains? seen sid) :else true))
        fs (volatile! [])
        add! (fn [f] (vswap! fs conj f))]
    (doseq [[i exp] (map-indexed vector expected)
            :when (and exp (>= i from-index))
            :let [seal-id (:seal-id (nth seals i))]
            [sid [sq h]] exp
            :when (in-scope? sid)]
      (let [a (get actual [i sid])]
        (cond
          (nil? a)
          (let [last-seq (get seen sid)]
            (cond
              (and (nil? last-seq) (not (store/stream-exists? st ds sid)))
              (when-not (and removal-ok? (removal-ok? sid sq h))
                (add! (finding :stream-removed :stream-id sid :seal-id seal-id :seq sq)))

              (and last-seq (< (long last-seq) (long sq)))
              (add! (finding :stream-truncated :stream-id sid :seal-id seal-id :expected-seq sq :last-seq last-seq))

              :else
              (add! (finding :seal-head-missing :stream-id sid :seal-id seal-id :seq sq))))

          (< (long (first a)) (long sq))
          (add! (finding :stream-truncated :stream-id sid :seal-id seal-id :expected-seq sq :last-seq (first a)))

          (> (long (first a)) (long sq))
          (add! (finding :event-added :stream-id sid :seal-id seal-id :seq (first a)))

          (not (same? (second a) h))
          (add! (finding :seal-head-mismatch :stream-id sid :seal-id seal-id :seq sq)))))
    (doseq [[[i sid] [sq]] actual
            :when (and (>= i from-index) (in-scope? sid) (not (some-> (nth expected i) (get sid))))]
      (add! (finding :event-added :stream-id sid :seal-id (:seal-id (nth seals i)) :seq sq)))
    @fs))

(defn verify
  "Verifies the log. deps: :ds :kind :ring (verifying key ring), :anchor (optional sink),
   :removal-ok? (fn [stream-id seq hash] -> true) accepting a missing stream backed by a tombstone
   or an archive export; :extra-findings (fn [] -> findings), such as the state of the exports.
   opts: :stream-id, :period (LocalDate), :from-seal (check only events sealed from that seal on),
   :anchor? (default true)."
  [{:keys [ds kind ring anchor removal-ok? extra-findings]}
   {:keys [stream-id period from-seal anchor?] :or {anchor? true}}]
  (let [st (events/store kind)
        seals (store/list-seals st ds)
        [seal-findings expected] (check-seals ring seals)
        bounds (long-array (map :last-event-id seals))
        from-index (max 0 (dec (long (or from-seal 1))))
        from-event (when (pos? from-index) (aget bounds (dec from-index)))
        partial? (some? from-event)
        deletions (store/deletions st ds #(codec/decode-data :history/deleted 1 % :json))
        ctx {:st st :ds ds :bounds bounds :deletions deletions :partial? partial? :removal-ok? removal-ok?}
        acc (scan-events ctx (cond-> {}
                               stream-id (assoc :stream-id stream-id)
                               period (assoc :period period)
                               from-event (assoc :from-event-id from-event)))
        head-findings (compare-heads ctx acc seals expected
                                     {:stream-id stream-id :from-index from-index :period? (some? period)})
        anchor-findings (when (and anchor anchor?) (check-anchor ring anchor seals))
        findings (-> []
                     (into seal-findings)
                     (into (:findings acc))
                     (into head-findings)
                     (into anchor-findings)
                     (into (when (and extra-findings (not stream-id)) (extra-findings))))]
    {:ok (not-any? #(= :error (:severity %)) findings)
     :findings findings
     :seals (count seals)
     :streams (:streams acc)
     :events (:events acc)
     :unsealed-events (:unsealed acc)
     :through-seal (:seal-id (peek seals))}))
