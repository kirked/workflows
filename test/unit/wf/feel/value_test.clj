;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.feel.value-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.feel.value :as v])
  (:import (java.time Duration Instant LocalDate LocalDateTime LocalTime
                      OffsetTime Period ZoneId ZoneOffset ZonedDateTime)))

(defn- rt
  [x]
  (v/<-feel (v/->feel x)))

(deftest numbers
  (is (= 42 (rt 42)))
  (is (instance? Long (rt (int 42))))
  (is (== 1.5M (rt 1.5)))
  (is (= 1.5M (rt 1.5M)))
  (is (instance? Long (rt 3M)))
  (is (= 3 (rt 3.0)))
  (is (= 0.1M (rt 0.1)) "doubles go through shortest decimal, no binary noise")
  (is (= 12345678901234567890M (rt 12345678901234567890N)))
  (is (== 0.5M (rt 1/2)))
  (is (= 0 (rt 0.0M)))
  (is (thrown? clojure.lang.ExceptionInfo (v/->feel Double/NaN))))

(deftest scalars
  (is (= [nil true false "s"] (mapv rt [nil true false "s"])))
  (is (= "k" (rt :k)))
  (is (= "ns/k" (rt :ns/k)))
  (let [u (random-uuid)] (is (= (str u) (rt u)))))

(deftest temporal
  (doseq [x [(LocalDate/of 2020 1 2)
             (LocalTime/of 3 4 5)
             (LocalDateTime/of 2020 1 2 3 4 5)
             (OffsetTime/of 3 4 5 0 (ZoneOffset/ofHours 2))
             (ZonedDateTime/of 2020 1 2 3 4 5 0 (ZoneId/of "Europe/Paris"))
             (Duration/ofHours 26)
             (Period/of 1 2 0)]]
    (is (= x (rt x)) (str x)))
  (testing "Instant is a UTC ZonedDateTime in the engine and returns as Instant"
    (let [i (Instant/parse "2020-01-02T03:04:05.678Z")]
      (is (instance? ZonedDateTime (v/->feel i)))
      (is (= i (rt i)))))
  (testing "periods"
    (is (= (Duration/ofDays 3) (rt (Period/ofDays 3))))
    (is (= (Period/of 1 2 0) (rt (Period/ofMonths 14))) "normalized")
    (is (thrown? clojure.lang.ExceptionInfo (v/->feel (Period/of 0 1 1))))))

(deftest collections
  (is (= [1 "a" nil [2 3]] (rt [1 "a" nil '(2 3)])))
  (is (= [1] (rt #{1})))
  (is (= {"a" 1 "b" {"c" [1 {"d" true}]}}
         (rt {:a 1 "b" {:c [1 {:d true}]}})))
  (is (= {} (rt {})))
  (is (instance? java.util.Map (v/->feel {:a 1})))
  (is (instance? java.util.List (v/->feel [1])))
  (is (thrown? clojure.lang.ExceptionInfo (v/->feel {1 2})))
  (is (thrown? clojure.lang.ExceptionInfo (v/->feel (Object.)))))
