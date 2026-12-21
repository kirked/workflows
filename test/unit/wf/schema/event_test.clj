;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.event-test
  (:require [clojure.test :refer [deftest is testing]]
            [malli.generator :as mg]
            [wf.id :as id]
            [wf.schema.event :as e])
  (:import (java.time Instant)))

(defn- hdr
  [t data]
  {:type t :version 1 :data data
   :stream/kind :run :stream/id (id/uuid7) :seq 1 :op-id (id/uuid7)
   :subject-id nil :actor "u" :at (Instant/now) :tenant-id nil})

(deftest every-type-has-schema
  (is (= 76 (count e/types)))
  (doseq [t e/types]
    (is (some? (e/data-schema t)) (str t))))

(deftest one-value-per-variable
  (let [ok (hdr :variable/set {:name "x" :scope (id/uuid7) :value {:type :integer :value 1}})]
    (is (e/valid? ok) (pr-str (e/explain ok)))
    (is (not (e/valid? (assoc-in ok [:data :value] [{:type :integer :value 1}]))))
    (is (not (e/valid? (assoc-in ok [:data :extra] 1))))
    (testing "removal refers by seq"
      (is (e/valid? (hdr :variable/removed {:name "x" :scope (id/uuid7) :set-seq 3})))
      (is (not (e/valid? (hdr :variable/removed
                              {:name "x" :scope (id/uuid7) :value {:type :null :value nil}})))))))

(deftest header-rules
  (let [ok (hdr :job/completed {:job-id (id/uuid7)})]
    (is (e/valid? ok))
    (is (not (e/valid? (assoc ok :tenant-id (id/uuid7))))) ; always nil
    (is (not (e/valid? (assoc ok :seq 0))))
    (is (not (e/valid? (assoc ok :version 2))))
    (is (not (e/valid? (assoc ok :stream/kind :nope))))))

(deftest decided-form
  (let [d (e/decided :job/completed {:job-id (id/uuid7)} (id/uuid7))]
    (is (nil? (e/decided-explain d)))
    (is (e/decided-validator (e/decided :run/ended {:status :completed})))
    (is (not (e/decided-validator (assoc d :seq 1))))))

(deftest generated-valid
  (doseq [x (mg/sample (e/generator) {:size 60 :seed 3})]
    (is (e/valid? x) (pr-str (e/explain x)))))

(deftest every-type-generates
  (doseq [t e/types
          x (mg/sample (e/data-schema t) {:size 10 :seed 4})]
    (is (e/valid? (hdr t x)) (str t))))

(deftest deployment-and-definition-events
  (let [dep (id/uuid7)
        sha (apply str (repeat 64 "a"))
        hdr (fn [kind t data] (assoc (hdr t data) :stream/kind kind))]
    (is (e/valid? (hdr :deployment :deployment/created
                       {:name "d" :source nil
                        :resources [{:file-id (id/uuid7) :name "a.bpmn" :size 3 :sha256 sha}]
                        :activation-time (Instant/now)})))
    (is (not (e/valid? (hdr :deployment :deployment/created
                            {:resources [{:file-id (id/uuid7) :name "a.bpmn" :size -1 :sha256 sha}]})))
        "negative size")
    (is (e/valid? (hdr :deployment :deployment/deleted {:cascade true :mode :hide})))
    (is (not (e/valid? (hdr :deployment :deployment/deleted {:cascade true :mode :bogus}))))
    (let [ok {:kind :decision :key "k" :version 1 :deployment-id dep :file-id (id/uuid7) :sha256 sha
              :parent-id (id/uuid7) :suspended false}]
      (is (e/valid? (hdr :definition :definition/created ok)))
      (is (not (e/valid? (hdr :definition :definition/created (assoc ok :version 0)))))
      (is (not (e/valid? (hdr :definition :definition/created (assoc ok :kind :case)))))
      (is (not (e/valid? (hdr :definition :definition/created (dissoc ok :file-id))))))
    (is (e/valid? (hdr :definition :definition/hidden {:deployment-id dep})))))
