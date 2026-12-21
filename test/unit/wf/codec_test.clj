;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.codec-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [clojure.walk :as walk]
            [malli.generator :as mg]
            [wf.codec :as codec]
            [wf.id :as id]
            [wf.schema.event :as e]
            [wf.schema.state :as state]
            [wf.schema.value :as v])
  (:import (java.time Instant)))

;; bytes compare by content; free-form :json string keys come back as keywords
(defn- norm
  [x]
  (walk/postwalk
   (fn [y]
     (cond
       (bytes? y) (vec y)
       (map? y) (update-keys y #(if (string? %) (keyword %) %))
       :else y))
   x))

(defn- hdr
  [t data]
  {:type t :version 1 :data data
   :stream/kind :run :stream/id (id/uuid7) :seq 1 :op-id (id/uuid7)
   :subject-id nil :actor "u" :at (Instant/now) :tenant-id nil})

(defspec event-roundtrip-json 300
  (prop/for-all [ev (mg/generator e/Event)]
                (let [back (codec/decode-event (codec/encode-event ev :json) :json)]
                  (= (norm ev) (norm back)))))

(defspec event-roundtrip-edn 300
  (prop/for-all [ev (mg/generator e/Event)]
                (let [back (codec/decode-event (codec/encode-event ev :edn) :edn)]
                  (= (norm ev) (norm back)))))

(defspec data-roundtrip 300
  (prop/for-all [ev (mg/generator e/Event)
                 fmt (mg/generator [:enum :json :edn])]
                (let [{:keys [type version data]} ev
                      back (codec/decode-data type version (codec/encode-data type data fmt) fmt)]
                  (= (norm data) (norm back)))))

(defspec value-roundtrip 300
  (prop/for-all [x (mg/generator v/Value)
                 fmt (mg/generator [:enum :json :edn])]
                (= (norm x) (norm (codec/decode-value (codec/encode-value x fmt) fmt)))))

(defspec state-roundtrip 200
  (prop/for-all [s (mg/generator state/State)
                 fmt (mg/generator [:enum :json :edn])]
                (= s (codec/decode-state (codec/encode-state s fmt) fmt))))

(deftest every-type-roundtrips
  (doseq [t e/types
          d (mg/sample (e/data-schema t) {:size 15 :seed 5})
          fmt [:json :edn]]
    (is (= (norm d) (norm (codec/decode-data t 1 (codec/encode-data t d fmt) fmt)))
        (str t " " fmt))))

(deftest json-layout
  (let [u (parse-uuid "00000000-0000-7000-8000-000000000001")
        at (Instant/parse "2020-01-02T03:04:05.123456Z")]
    (is (= "{\"name\":\"x\",\"scope\":\"00000000-0000-7000-8000-000000000001\",\"value\":{\"type\":\"bytes\",\"value\":\"AQID\"}}"
           (codec/encode-data :variable/set
                              {:name "x" :scope u :value {:type :bytes :value (byte-array [1 2 3])}} :json)))
    (is (= "{\"job-id\":\"00000000-0000-7000-8000-000000000001\",\"retries\":2,\"retry-at\":\"2020-01-02T03:04:05.123456Z\"}"
           (codec/encode-data :job/failed {:job-id u :retries 2 :retry-at at} :json)))))

(deftest rejects-invalid
  (is (thrown? Exception (codec/encode-data :job/completed {:job-id "nope"} :json)))
  (is (thrown? Exception (codec/decode-data :job/completed 1 "{\"job-id\":\"nope\"}" :json)))
  (is (thrown? Exception (codec/decode-data :job/completed 1 "{\"job-id\":\"00000000-0000-7000-8000-000000000001\",\"x\":1}" :json))))

(deftest upgrade-hook
  (let [u "00000000-0000-7000-8000-000000000001"]
    (testing "current version is identity"
      (is (= {"a" 1} (codec/upgrade :job/completed 1 {"a" 1}))))
    (testing "newer or unknown refused"
      (is (thrown? Exception (codec/upgrade :job/completed 2 {})))
      (is (thrown? Exception (codec/upgrade :nope/x 1 {}))))
    (testing "missing step refused"
      (with-redefs [e/current-version (constantly 2)]
        (is (thrown? Exception (codec/upgrade :job/completed 1 {})))))
    (testing "registered step applied on read"
      (with-redefs [e/current-version (fn [t] (if (= t :job/completed) 2 1))]
        (codec/register-upgrade! :job/completed 1 (fn [raw] (assoc raw "job-id" (get raw "id"))))
        (is (= {"id" u "job-id" u} (codec/upgrade :job/completed 1 {"id" u})))))))

(deftest one-value-per-variable
  (let [val {:type :integer :value 1}
        id1 (id/uuid7)]
    (is (empty? (codec/embedded-values (hdr :variable/set {:name "x" :scope id1 :value val}))))
    (is (empty? (codec/embedded-values
                 (hdr :decision/evaluated {:decision-key "d" :definition-id id1
                                           :inputs [{:id "a" :value val}]
                                           :outputs [{:name "b" :value val}]}))))
    (testing "flags a value outside its home"
      (is (= [[:data :value]]
             (codec/embedded-values (hdr :variable/removed {:name "x" :scope id1 :value val}))))
      (is (= [[:data :extra :x]]
             (codec/embedded-values (hdr :variable/set {:name "x" :scope id1 :value val
                                                        :extra {:x val}}))))
      (is (= [[:data :extra 0]]
             (codec/embedded-values (hdr :decision/evaluated {:decision-key "d" :definition-id id1
                                                              :inputs [] :outputs []
                                                              :extra [val]}))))
      (is (= :step/started (:type (codec/check-no-embedded-values
                                   (hdr :step/started {:step-id id1 :process-step "p" :scope id1
                                                       :v val}))))))))

(defspec generated-events-hold-no-stray-values 300
  (prop/for-all [ev (mg/generator e/Event)]
                (nil? (codec/check-no-embedded-values ev))))
