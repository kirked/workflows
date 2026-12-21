;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.chain-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [malli.generator :as mg]
            [wf.audit.chain :as chain]
            [wf.id :as id]
            [wf.schema.event :as e])
  (:import (java.time Instant)
           (java.util HexFormat UUID)))

(defn- hex
  ^String [bs]
  (.formatHex (HexFormat/of) ^bytes bs))
(defn- unhex
  ^bytes [s]
  (.parseHex (HexFormat/of) ^String s))

(def u1 (parse-uuid "00000000-0000-7000-8000-000000000001"))
(def u2 (parse-uuid "00000000-0000-7000-8000-000000000002"))
(def fixed-at (Instant/parse "2020-01-02T03:04:05.123456789Z"))
(def salt (unhex "000102030405060708090a0b0c0d0e0f"))

(def ev1
  {:type :job/completed :version 1 :data {:job-id u2}
   :stream/kind :run :stream/id u1 :seq 1 :op-id u2
   :subject-id u2 :actor "alice" :at fixed-at :tenant-id nil})

(def ev2
  {:type :run/ended :version 1 :data {:status :completed}
   :stream/kind :run :stream/id u1 :seq 2 :op-id u2
   :subject-id nil :actor nil :at fixed-at :tenant-id nil})

(deftest known-answer-header-bytes
  (is (= (str "01"
              "00000003" "72756e"                       ; "run"
              "00000000000070008000000000000001"        ; stream id
              "00000001"                                ; seq
              "01" "00000000000070008000000000000002"   ; subject id
              "00"                                      ; tenant id null
              "0000000d" "6a6f622f636f6d706c65746564"   ; "job/completed"
              "00000001"                                ; version
              "00059b1f7228d580"                        ; micros
              "01" "00000005" "616c696365"              ; "alice"
              "00000000000070008000000000000002"
              "00" "00")                                ; root-id, recorded-at null
         (hex (chain/header-bytes ev1))))
  (testing "root-id and recorded-at"
    (let [ev (assoc ev1 :root-id u1 :recorded-at (.plusNanos fixed-at 1000))]
      (is (= "acef0ff9b16dc632184d6855122753d4b870301c6fcd180c0ecf1ab17f0cb910"
             (hex (:hash (chain/chain-event nil ev {:salt salt})))))
      (is (.endsWith (hex (chain/header-bytes ev)) "01000000000000700080000000000000010100059b1f7228d581"))))
  (testing "null differs from empty string"
    (is (not= (hex (chain/header-bytes (assoc ev1 :actor nil)))
              (hex (chain/header-bytes (assoc ev1 :actor "")))))))

(deftest known-answer-hashes
  (let [c1 (chain/chain-event nil ev1 {:salt salt})
        c2 (chain/chain-event (:hash c1) ev2 {:salt salt})]
    (is (= "{\"job-id\":\"00000000-0000-7000-8000-000000000002\"}" (:data-json c1)))
    (is (= "1749a3cf769acf15f67676d1db527e949544bf1c81a5a86632c70ef7ce05a36b" (hex (:data-hash c1))))
    (is (= "971eec3fc50423b30701e6213071c341d69dd1fbf6a45b70a962e8cdf1b58960" (hex (:hash c1))))
    (is (= "62dcd840e76db23deb833664acd90191a864832e05a33211a3f51ea530beb67e" (hex (:hash c2))))
    (is (= (hex (:hash c1)) (hex (:prev-hash c2))))
    (is (nil? (:prev-hash c1)))))

(deftest known-answer-merkle
  (let [h1 (chain/sha256 (.getBytes "a")) h2 (chain/sha256 (.getBytes "b"))
        h3 (chain/sha256 (.getBytes "c"))]
    (is (= (hex (byte-array 32)) (hex (chain/merkle-root []))))
    (is (= "1ffb5a1b069dd6714b732dc58a054e86afe4a79eb7a76f7d2d82834bd21af4f0" (hex (chain/merkle-root [[u1 h1]]))))
    (is (= "1cc46003c283d11f6da6cf3c36f6df6cdcd2135b77c403c92a43aee5cdf4c1ae" (hex (chain/merkle-root [[u2 h2] [u1 h1] [(parse-uuid "ffffffff-0000-7000-8000-000000000003") h3]]))))
    (testing "order independent, content dependent"
      (is (= (hex (chain/merkle-root [[u1 h1] [u2 h2]])) (hex (chain/merkle-root [[u2 h2] [u1 h1]]))))
      (is (not= (hex (chain/merkle-root [[u1 h1] [u2 h2]])) (hex (chain/merkle-root [[u1 h2] [u2 h1]]))))
      (is (not= (hex (chain/merkle-root [[u1 h1]])) (hex (chain/merkle-root [[u1 2 h1]])))))))

;; a chained stream of n generated events
(defn- stream
  [evs]
  (let [sid (id/uuid7)]
    (loop [[x & more] evs, n 1, prev nil, out []]
      (if-not x
        out
        (let [c (chain/chain-event prev (assoc x :stream/id sid :seq n))]
          (recur more (inc n) (:hash c) (conj out c)))))))

(defspec generated-streams-verify 100
  (prop/for-all [evs (mg/generator [:vector {:min 1 :max 6} e/Event])]
                (:ok (chain/verify-stream (stream evs)))))

(defn- flip
  [^bytes b]
  (let [c (aclone b)] (aset-byte c 0 (unchecked-byte (bit-xor (aget c 0) 1))) c))

(def base (stream [ev1 ev2 (assoc ev1 :actor "bob") (assoc ev2 :actor nil)]))

(deftest verify-ok
  (let [r (chain/verify-stream base)]
    (is (:ok r))
    (is (= 4 (:count r)))
    (is (= 4 (get-in r [:head :seq])))
    (is (:ok (chain/verify-stream [])))))

(defn- bad
  [evs seq-no reason]
  (is (= {:ok false :seq seq-no :reason reason} (chain/verify-stream evs))))

(deftest tamper-every-hashed-field
  (let [at-field (Instant/parse "2020-01-02T03:04:05.123457Z")
        mutations {:stream/kind :task
                   :subject-id (UUID. 1 1)
                   :tenant-id "t"
                   :type :job/failed
                   :version 2
                   :at at-field
                   :actor "mallory"
                   :op-id (UUID. 2 2)
                   :root-id u1
                   :recorded-at at-field}]
    (doseq [[k val] mutations
            i [0 1 2 3]]
      (testing (str k " at " i)
        (bad (assoc-in (vec base) [i k] val) (inc i) :hash-mismatch)))
    (testing "stream id and seq"
      (bad (assoc-in (vec base) [2 :stream/id] (UUID. 3 3)) 3 :stream-mismatch)
      (bad (assoc-in (vec base) [2 :seq] 9) 9 :seq-gap))))

(deftest tamper-data-and-hashes
  (bad (assoc-in (vec base) [1 :data-json] "{\"status\":\"failed\"}") 2 :data-hash-mismatch)
  (bad (update-in (vec base) [1 :data-salt] flip) 2 :data-hash-mismatch)
  (bad (update-in (vec base) [1 :data-hash] flip) 2 :data-hash-mismatch)
  (bad (update-in (vec base) [1 :hash] flip) 2 :hash-mismatch)
  (bad (update-in (vec base) [2 :prev-hash] flip) 3 :prev-hash-mismatch)
  (bad (assoc-in (vec base) [0 :prev-hash] (byte-array 32 (byte 1))) 1 :prev-hash-mismatch)
  (testing "flip any byte of the data text"
    (let [js (:data-json (first base))]
      (doseq [i (range (count js))]
        (let [m (str (subs js 0 i) (char (inc (int (.charAt js i)))) (subs js (inc i)))]
          (is (not (:ok (chain/verify-stream (assoc-in (vec base) [0 :data-json] m))))))))))

(deftest reorder-drop-insert
  (let [[a b c d] base]
    (bad [b a c d] 2 :seq-gap)
    (bad [a c d] 3 :seq-gap)
    (bad [b c d] 2 :seq-gap)
    (bad [a b a c d] 1 :seq-gap)
    (testing "renumbered insert still breaks the chain"
      (let [x (assoc ev1 :seq 2 :stream/id (:stream/id a))
            x (chain/chain-event (:hash a) x)]
        (bad [a x (assoc b :seq 3) (assoc c :seq 4) (assoc d :seq 5)] 3 :prev-hash-mismatch)))
    (testing "renumbered drop"
      (bad [a (assoc c :seq 2) (assoc d :seq 3)] 2 :prev-hash-mismatch))
    (testing "tail truncation is valid here (sealing detects it)"
      (is (:ok (chain/verify-stream [a b]))))))

(deftest erased-data
  (let [erased (mapv #(assoc % :data-json nil :data-salt nil) base)]
    (is (:ok (chain/verify-stream erased)))
    (bad (assoc-in erased [1 :hash] (:hash (first base))) 2 :hash-mismatch)))

(deftest partial-verification
  (let [tail (subvec base 2)]
    (is (:ok (chain/verify-stream tail {:start-seq 3 :prev-hash (:hash (nth base 1))})))
    (bad tail 3 :seq-gap)))

(deftest microsecond-precision
  (let [a (chain/chain-event nil (assoc ev1 :at (Instant/parse "2020-01-02T03:04:05.123456000Z")))
        b (assoc a :at (Instant/parse "2020-01-02T03:04:05.123456999Z"))]
    (is (:ok (chain/verify-stream [b])))))
