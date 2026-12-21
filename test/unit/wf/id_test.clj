;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.id-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [wf.id :as id])
  (:import (java.util UUID)))

(def gen-number (gen/fmap #(bigint %) (gen/large-integer* {:min 0 :max (dec (bit-shift-left 1 62))})))
(def gen-uuid
  (gen/fmap (fn [[a b]] (UUID. a b)) (gen/tuple gen/large-integer gen/large-integer)))
(def gen-api-uuid
  (gen/such-that #(not= 8 (id/version %)) gen-uuid))

(defn- bytes-cmp
  [a b]
  (java.util.Arrays/compareUnsigned ^bytes (id/uuid->bytes a) ^bytes (id/uuid->bytes b)))

(defspec number-round-trip 300
  (prop/for-all [n gen-number]
                (let [u (id/text->uuid (str n))]
                  (and (= 8 (id/version u))
                       (= (str n) (id/uuid->text u))))))

(defspec uuid-round-trip 300
  (prop/for-all [u gen-api-uuid]
                (let [t (str u)]
                  (and (= u (id/text->uuid t))
                       (= t (id/uuid->text u))))))

(defspec any-string-total-and-deterministic 500
  (prop/for-all [s (gen/one-of [gen/string gen/string-alphanumeric (gen/fmap str gen-uuid)])]
                (let [u (id/text->uuid s)]
                  (and (instance? UUID u) (= u (id/text->uuid s))))))

(defspec hashed-ids-are-v8 300
  (prop/for-all [s gen/string-alphanumeric]
                (let [u (id/text->uuid s)
                      t (id/uuid->text u)]
                  (or (= 8 (id/version u)) (= s t)))))

(defspec orderings-agree 500
  (prop/for-all [a gen-uuid b gen-uuid]
                (let [c (Integer/signum (id/compare-uuid a b))]
                  (and (= c (Integer/signum (compare (str a) (str b))))
                       (= c (Integer/signum (bytes-cmp a b)))))))

(defspec bytes-round-trip 100
  (prop/for-all [u gen-uuid] (= u (id/bytes->uuid (id/uuid->bytes u)))))

(deftest edge-cases
  (is (= "0" (id/uuid->text (id/text->uuid "0"))))
  (is (= "4611686018427387903" (id/uuid->text (id/text->uuid "4611686018427387903"))))
  (testing "non-canonical or oversized numbers are hashed"
    (doseq [s ["007" "-1" "4611686018427387904" "99999999999999999999" " 1" ""]]
      (is (= s (str s)))
      (is (not= s (id/uuid->text (id/text->uuid s))))))
  (testing "v8 and upper case UUID text are other text"
    (let [v8 (str (id/text->uuid "abc"))]
      (is (not= v8 (id/uuid->text (id/text->uuid v8)))))
    (let [u (str (id/uuid7))]
      (is (not= u (id/uuid->text (id/text->uuid (str/upper-case u)))))))
  (testing "nil"
    (is (nil? (id/text->uuid nil)))
    (is (nil? (id/uuid->text nil)))))

(deftest prefixed
  (let [u (id/text->uuid "12345")]
    (is (= "proc:3:12345" (id/definition-text "proc" 3 u)))
    (is (= "task1:12345" (id/activity-text "task1" u)))
    (is (= {:id u :key "proc" :version 3} (id/parse-definition "proc:3:12345")))
    (is (= {:id u :activity "task1"} (id/parse-activity "task1:12345")))
    (is (= {:id u} (id/parse-definition "12345")))
    (is (= "12345" (id/definition-text (apply str (repeat 70 "k")) 1 u)))
    (is (id/prefix-ok? (id/parse-definition "proc:3:12345") {:key "proc" :version 3}))
    (is (not (id/prefix-ok? (id/parse-definition "proc:3:12345") {:key "other" :version 3})))
    (is (id/prefix-ok? (id/parse-definition "12345") {:key "other" :version 9}))
    (is (not (id/prefix-ok? (id/parse-activity "a:1") {:activity "b"})))
    (is (= (id/text->uuid "weird") (:id (id/parse-definition "k:1:weird"))))))

(defspec prefixed-round-trip 200
  (prop/for-all [k gen/string-alphanumeric v gen/nat u gen-api-uuid]
                (let [k (str "k" k)
                      t (id/definition-text k v u)
                      p (id/parse-definition t)]
                  (and (= u (id/text->uuid (id/uuid->text u)))
                       (or (not (str/includes? t ":")) (= {:id u :key k :version v} p))))))

(deftest uuid7-layout-and-order
  (let [xs (repeatedly 5000 id/uuid7)]
    (is (every? #(= 7 (id/version %)) xs))
    (is (every? #(= 2 (bit-and 3 (bit-shift-right (.getLeastSignificantBits ^UUID %) 62))) xs))
    (is (every? neg? (map id/compare-uuid xs (rest xs))) "strictly ascending")
    (is (= xs (sort id/compare-uuid xs)))
    (is (= (map str xs) (sort (map str xs))))))

(deftest uuid7-frozen-and-backward-clock
  (let [t   (atom 1000)
        g   (id/make-generator #(deref t) (constantly 0))
        a   (vec (repeatedly 5000 g))]
    (is (= a (sort id/compare-uuid a)))
    (is (= (count a) (count (set a))))
    (reset! t 10)
    (is (pos? (id/compare-uuid (g) (peek a))))))

(deftest uuid7-concurrent-unique
  (let [xs (apply concat (pmap (fn [_] (repeatedly 2000 id/uuid7)) (range 8)))]
    (is (= (count xs) (count (set xs))))))

(defspec uuid7-timestamp 50
  (prop/for-all [ms (gen/large-integer* {:min 0 :max (dec (bit-shift-left 1 47))})]
                (let [u ((id/make-generator (constantly ms) #(rand-int 1000)))]
                  (= ms (bit-shift-right (.getMostSignificantBits ^UUID u) 16)))))
