;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.value-test
  (:require [clojure.test :refer [deftest is testing]]
            [malli.generator :as mg]
            [wf.id :as id]
            [wf.schema.value :as v])
  (:import (java.time Instant)))

(deftest accepts-each-type
  (doseq [x [{:type :null :value nil}
             {:type :boolean :value true}
             {:type :short :value 12}
             {:type :integer :value 42}
             {:type :long :value 5000000000}
             {:type :double :value 1.5}
             {:type :string :value "x"}
             {:type :date :value (Instant/now)}
             {:type :bytes :value (byte-array [1 2])}
             {:type :file :filename "a.pdf" :mime "application/pdf" :ref (id/uuid7)}
             {:type :json :value {:a [1 2 {:b nil}]} :raw "{}"}
             {:type :xml :value "<a/>"}
             {:type :object :format "application/json" :class "com.acme.Order" :raw "{}"}]]
    (is (v/valid? x) (pr-str (v/explain x)))))

(deftest rejects
  (is (not (v/valid? {:type :short :value 40000})))
  (is (not (v/valid? {:type :integer :value 5000000000})))
  (is (not (v/valid? {:type :nope :value 1})))
  (is (not (v/valid? {:type :string :value 1})))
  (testing "java serialization refused"
    (doseq [f ["application/x-java-serialized-object"
               " Application/X-Java-Serialized-Object;value=com.a.B"]]
      (is (not (v/valid? {:type :object :format f :raw "x"})))
      (is (some? (v/explain {:type :object :format f :raw "x"}))))))

(deftest generated-values-valid
  (doseq [x (mg/sample (v/generator) {:size 50 :seed 1})]
    (is (v/valid? x) (pr-str x))))
