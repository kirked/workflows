;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.feel-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.feel :as feel])
  (:import (java.time Duration Instant LocalDate LocalDateTime LocalTime
                      OffsetTime Period ZonedDateTime)))

(deftest parse-valid
  (is (:ok (feel/parse-expression "a + b.c * 2")))
  (is (:ok (feel/parse-expression "if x > 1 then \"a\" else \"b\"")))
  (is (:ok (feel/parse-expression "for i in 1..3 return i * 2"))))

(deftest parse-invalid
  (let [{:keys [error ok]} (feel/parse-expression "a +")]
    (is (nil? ok))
    (is (string? (:message error)))
    (is (= 1 (get-in error [:position :line])))
    (is (pos? (get-in error [:position :column])))))

(deftest parse-unary-tests
  (is (:ok (feel/parse-unary-tests "< 5, [1..3]")))
  (is (:ok (feel/parse-unary-tests "-")))
  (is (:error (feel/parse-unary-tests "< "))))

(deftest leading-equals-rejected
  (doseq [f [feel/parse-expression feel/parse-unary-tests]]
    (is (re-find #"Camunda 8" (get-in (f "= 1 + 1") [:error :message])))
    (is (:error (f "  =x")))))

(deftest non-string-rejected
  (is (:error (feel/parse-expression nil))))

(deftest referenced-names
  (is (= #{"a" "b"} (feel/referenced-names (:ok (feel/parse-expression "a + b.c")))))
  (is (= #{} (feel/referenced-names (:ok (feel/parse-expression "1 + 2"))))))

(deftest java-calls-disabled
  (let [ext "{f: function(x) external {java: {class: \"java.lang.Math\", method signature: \"abs(double)\"}}, r: f(-1)}.r"
        p   (feel/parse-expression ext)]
    (testing "plain dotted call fails at evaluation"
      (is (:error (feel/evaluate (:ok (feel/parse-expression "java.lang.Math.abs(-1)")) {}))))
    (testing "external function definition is rejected or fails"
      (is (or (:error p) (:error (feel/evaluate (:ok p) {})))))))

(deftest evaluate-basics
  (testing "numbers, strings, booleans, collections"
    (is (= {:ok 3} (feel/evaluate (:ok (feel/parse-expression "x + 1")) {:x 2})))
    (is (= {:ok [2 4]} (feel/evaluate (:ok (feel/parse-expression "for i in xs return i * 2")) {"xs" [1 2]})))
    (is (= {:ok {"a" 1.5M "s" "hi"}}
           (feel/evaluate (:ok (feel/parse-expression "{a: 1.5, s: \"hi\"}")) {}))))
  (testing "java.time"
    (is (= {:ok (java.time.LocalDate/of 2020 1 2)}
           (feel/evaluate (:ok (feel/parse-expression "date(\"2020-01-02\")")) {})))
    (is (= {:ok (java.time.LocalDate/of 2020 1 3)}
           (feel/evaluate (:ok (feel/parse-expression "d + duration(\"P1D\")"))
                          {:d (java.time.LocalDate/of 2020 1 2)}))))
  (testing "unary tests"
    (is (= {:ok true} (feel/evaluate-unary-tests "< 5" 3 {})))
    (is (= {:ok false} (feel/evaluate-unary-tests "< 5" 7 {}))))
  (testing "type errors are reported, not silently null"
    (is (= :evaluation (get-in (feel/evaluate (:ok (feel/parse-expression "1 + \"a\"")) {}) [:error :kind])))))

(deftest startup-time
  ;; first use builds the engine and loads the parser; informational
  (let [t0 (System/nanoTime)]
    (feel/parse-expression "x")
    (println "feel first-parse ms:" (/ (- (System/nanoTime) t0) 1e6))
    (is true)))

;; ---- evaluation ----

(defn- ev
  [s & [vars]]
  (feel/evaluate s (or vars {})))
(defn- ok
  [s & [vars]]
  (let [r (ev s vars)] (if (contains? r :ok) (:ok r) r)))

(deftest scalars-and-arithmetic
  (is (= {:ok 3} (ev "1 + 2")))
  (is (= {:ok 6} (ev "x * 2" {:x 3})))
  (is (= {:ok 0.3M} (ev "0.1 + 0.2")))
  (is (= {:ok "ab"} (ev "\"a\" + \"b\"")))
  (is (= {:ok nil} (ev "null")))
  (is (= {:ok 2} (ev "if x then 2 else 3" {"x" true})))
  (is (= {:ok [2 4 6]} (ev "for i in 1..3 return i * 2"))))

(deftest dates-and-times
  (is (= (LocalDate/of 2020 1 2) (ok "date(\"2020-01-01\") + duration(\"P1D\")")))
  (is (= (LocalDate/of 2020 1 2) (ok "x + duration(\"P1D\")" {:x (LocalDate/of 2020 1 1)})))
  (is (= (Instant/parse "2020-01-02T03:04:05Z") (ok "date and time(\"2020-01-02T03:04:05Z\")")))
  (is (= (Instant/parse "2020-01-02T04:04:05Z")
         (ok "x + duration(\"PT1H\")" {:x (Instant/parse "2020-01-02T03:04:05Z")})))
  (is (= 2020 (ok "x.year" {:x (Instant/parse "2020-01-02T03:04:05Z")})))
  (is (= (LocalTime/of 10 0) (ok "time(\"10:00:00\")")))
  (is (= (OffsetTime/of 10 0 0 0 (java.time.ZoneOffset/ofHours 1)) (ok "time(\"10:00:00+01:00\")")))
  (is (= (LocalDateTime/of 2020 1 2 3 4 5) (ok "date and time(\"2020-01-02T03:04:05\")")))
  (is (= (ZonedDateTime/of 2020 1 2 3 4 5 0 (java.time.ZoneId/of "Europe/Paris"))
         (ok "date and time(\"2020-01-02T03:04:05@Europe/Paris\")")))
  (is (= 3 (ok "x.month" {:x (LocalDate/of 2020 3 4)})))
  (is (= true (ok "x < date(\"2021-01-01\")" {:x (LocalDate/of 2020 3 4)})))
  (is (instance? LocalDate (ok "today()")))
  (is (instance? ZonedDateTime (ok "now()")))
  (is (= "Wednesday" (ok "day of week(date(\"2020-01-01\"))"))))

(deftest durations
  (is (= (Duration/ofHours 26) (ok "duration(\"P1DT2H\")")))
  (is (= (Period/of 1 2 0) (ok "duration(\"P1Y2M\")")))
  (is (= (Duration/ofHours 2) (ok "a - b" {:a (Instant/parse "2020-01-01T02:00:00Z")
                                           :b (Instant/parse "2020-01-01T00:00:00Z")})))
  (is (= (Duration/ofMinutes 90) (ok "d * 2" {:d (Duration/ofMinutes 45)})))
  (is (= 14 (ok "d.months + d.years * 12" {:d (Period/ofMonths 14)})))
  (is (= 3 (ok "d.days" {:d (Duration/ofDays 3)})))
  (is (= (Duration/ofDays 3) (ok "d" {:d (Period/ofDays 3)}))))

(deftest contexts-and-lists
  (is (= {:ok {"a" 1 "b" [1 2]}} (ev "{a: 1, b: [1, 2]}")))
  (is (= {:ok 3} (ev "o.a.b + 1" {:o {:a {:b 2}}})))
  (is (= {:ok [2 3]} (ev "[1,2,3][item > 1]")))
  (is (= {:ok [1 2]} (ev "x" {:x '(1 2)})))
  (is (= {:ok ["a" "b"]} (ev "x.names" {:x {:names ["a" "b"]}})))
  (is (= {:ok [{"n" 1} {"n" 2}]} (ev "xs" {:xs [{:n 1} {:n 2}]})))
  (is (= {:ok [1 2]} (ev "xs.n" {:xs [{:n 1} {:n 2}]})))
  (is (= {:ok [{"a" 1}]} (ev "xs[a = 1]" {:xs [{:a 1} {:a 2}]})))
  (is (= {:ok {"a" 1 "b" 2}} (ev "context merge([{a: 1}, {b: 2}])"))))

(deftest builtin-functions
  (testing "string"
    (is (= "ABC" (ok "upper case(\"abc\")")))
    (is (= "b" (ok "substring(\"abc\", 2, 1)")))
    (is (= true (ok "contains(\"abc\", \"bc\")")))
    (is (= ["a" "b"] (ok "split(\"a,b\", \",\")")))
    (is (= 3 (ok "string length(\"abc\")")))
    (is (= "1" (ok "string(1)")))
    (is (= true (ok "matches(x, \"^a.*\")" {:x "abc"}))))
  (testing "numeric"
    (is (= 1 (ok "abs(-1)")))
    (is (= 3 (ok "floor(3.7)")))
    (is (= 4 (ok "ceiling(3.2)")))
    (is (= 1 (ok "modulo(10, 3)")))
    (is (= 3.14M (ok "round half up(3.14159, 2)")))
    (is (= 3 (ok "decimal(3.14, 0)")))
    (is (= 1.5M (ok "number(\"1.5\")"))))
  (testing "list"
    (is (= 3 (ok "count(x)" {:x [1 2 3]})))
    (is (= 6 (ok "sum(x)" {:x [1 2 3]})))
    (is (= 1 (ok "min(x)" {:x [3 1 2]})))
    (is (= 3 (ok "max(x)" {:x [3 1 2]})))
    (is (= 2 (ok "mean(x)" {:x [1 2 3]})))
    (is (= [1 2 3] (ok "sort(x, function(a, b) a < b)" {:x [3 1 2]})))
    (is (= [1 2 3] (ok "distinct values(x)" {:x [1 2 2 3]})))
    (is (= [1 2 3 4] (ok "concatenate(a, b)" {:a [1 2] :b [3 4]})))
    (is (= [3 2 1] (ok "reverse(x)" {:x [1 2 3]})))
    (is (= true (ok "list contains(x, 2)" {:x [1 2 3]})))
    (is (= 1 (ok "x[1]" {:x [1 2 3]})))
    (is (= 3 (ok "x[-1]" {:x [1 2 3]})))
    (is (= true (ok "some i in x satisfies i > 2" {:x [1 2 3]})))
    (is (= false (ok "every i in x satisfies i > 2" {:x [1 2 3]}))))
  (testing "context"
    (is (= {"a" 1 "b" 2} (ok "put(x, \"b\", 2)" {:x {:a 1}})))
    (is (= ["a" "b"] (ok "get entries(x).key" {:x {:a 1 :b 2}})))
    (is (= 1 (ok "get value(x, \"a\")" {:x {:a 1}})))
    (is (= {"a" 1} (ok "context([{key: \"a\", value: 1}])"))))
  (testing "boolean and misc"
    (is (= true (ok "not(false)")))
    (is (= true (ok "is defined(x)" {:x 1})))
    (is (= 5 (ok "if x = null then 5 else x" {:x nil})))))

(deftest null-handling
  (is (= {:ok nil} (ev "x" {:x nil})))
  (is (= {:ok true} (ev "x = null" {:x nil})))
  (is (= {:ok true} (ev "null = null")))
  (is (= {:ok false} (ev "null = 1")))
  (is (= {:ok 1} (ev "x" {"x" 1.0}))))

(deftest suppressed-failures-are-errors
  (testing "default policy: engine null on failure surfaces as an error"
    (doseq [[s vars kind] [["x + 1" {:x "a"} :invalid-type]
                           ["y" {} :no-variable-found]
                           ["{a: 1}.b" {} :no-context-entry-found]
                           ["1 < \"a\"" {} :not-comparable]
                           ["nofunc(1)" {} :no-function-found]
                           ["count(1)" {} :function-invocation-failure]
                           ["x > 1" {:x nil} :not-comparable]
                           ["10 / 0" {} :invalid-type]]]
      (let [{:keys [error ok]} (ev s vars)]
        (is (nil? ok) s)
        (is (= :evaluation (:kind error)) s)
        (is (string? (:message error)) s)
        (is (= kind (get-in error [:failures 0 :type])) s))))
  (testing "a recovered failure in an untaken branch is still reported"
    (is (= :invalid-type (get-in (ev "if x then 1 else 2" {:x "s"}) [:error :failures 0 :type]))))
  (testing "lenient mode returns the value and the failures"
    (let [r (feel/evaluate "x + 1" {:x "a"} {:lenient true})]
      (is (nil? (:error r)))
      (is (contains? r :ok))
      (is (nil? (:ok r)))
      (is (= :invalid-type (get-in r [:suppressed 0 :type])))))
  (testing "plain null is not a failure"
    (is (= {:ok nil} (ev "null")))))

(deftest error-cases
  (is (= :parse (get-in (ev "a +") [:error :kind])))
  (is (pos? (get-in (ev "a +") [:error :position :line])))
  (is (= :parse (get-in (ev "= 1") [:error :kind])))
  (is (= :value (get-in (ev "x" {:x (Object.)}) [:error :kind])))
  (is (= :value (get-in (ev "x" {:x {1 2}}) [:error :kind])))
  (is (= :value (get-in (ev "x" {:x Double/NaN}) [:error :kind]))))

(deftest handles-and-cache
  (let [p (:ok (feel/compile-expression "a + 1"))]
    (is (identical? p (:ok (feel/compile-expression "a + 1"))))
    (is (= {:ok 2} (feel/evaluate p {:a 1})))
    (is (= {:ok 3} (feel/evaluate p {:a 2}))))
  (is (:error (feel/compile-expression "a +")))
  (testing "thread safety"
    (let [p (:ok (feel/compile-expression "a * 2"))
          rs (doall (pmap #(:ok (feel/evaluate p {:a %})) (range 500)))]
      (is (= (map #(* 2 %) (range 500)) rs)))))

(deftest conditions
  (is (= {:ok true} (feel/evaluate-condition "x > 1" {:x 2})))
  (is (= {:ok false} (feel/evaluate-condition "x > 1" {:x 0})))
  (is (= {:ok true} (feel/evaluate-condition "x = \"a\" and y" {:x "a" :y true})))
  (is (= :not-boolean (get-in (feel/evaluate-condition "1 + 1" {}) [:error :kind])))
  (is (= :not-boolean (get-in (feel/evaluate-condition "null" {}) [:error :kind])))
  (is (= :not-boolean (get-in (feel/evaluate-condition "\"true\"" {}) [:error :kind])))
  (is (= :evaluation (get-in (feel/evaluate-condition "x > 1" {:x "s"}) [:error :kind])))
  (is (= :evaluation (get-in (feel/evaluate-condition "missing" {}) [:error :kind])))
  (is (= :parse (get-in (feel/evaluate-condition "x >" {}) [:error :kind]))))

(deftest unary-tests
  (let [t (fn [s in & [vars]] (feel/evaluate-unary-tests s in (or vars {})))]
    (testing "comparison and ranges"
      (is (= {:ok true} (t "< 5" 3)))
      (is (= {:ok false} (t "< 5" 7)))
      (is (= {:ok true} (t "[1..3]" 3)))
      (is (= {:ok false} (t "(1..3)" 3)))
      (is (= {:ok true} (t "(1..3]" 3)))
      (is (= {:ok true} (t "< 5, > 10" 12)))
      (is (= {:ok false} (t "< 5, > 10" 7))))
    (testing "negation and wildcard"
      (is (= {:ok true} (t "not(1, 2)" 3)))
      (is (= {:ok false} (t "not(1, 2)" 2)))
      (is (= {:ok true} (t "-" nil)))
      (is (= {:ok true} (t "-" "anything"))))
    (testing "lists, strings, dates, variables"
      (is (= {:ok true} (t "\"a\", \"b\"" "b")))
      (is (= {:ok false} (t "\"a\", \"b\"" "c")))
      (is (= {:ok true} (t "[date(\"2020-01-01\")..date(\"2021-01-01\")]" (LocalDate/of 2020 5 5))))
      (is (= {:ok true} (t "< limit" 2 {:limit 5})))
      (is (= {:ok true} (t "null" nil)))
      (is (= {:ok true} (t "> 1" 2.5)))
      (is (= {:ok true} (t "x.a" 1 {:x {:a 1}}))))
    (testing "handles"
      (is (= {:ok true} (feel/evaluate-unary-tests (:ok (feel/parse-unary-tests "< 5")) 1 {}))))
    (testing "failures"
      (is (= :evaluation (get-in (t "1" "b") [:error :kind])))
      (is (= :parse (get-in (t "< " 1) [:error :kind])))
      (is (false? (:ok (feel/evaluate-unary-tests "1" "b" {} {:lenient true})))))))

(deftest external-functions-cannot-run
  (let [bodies ["java.lang.Math.abs(-1)"
                "{f: function(x) external {java: {class: \"java.lang.Math\", method signature: \"abs(double)\"}}, r: f(-1)}.r"
                "{f: function(x) external {java: {class: \"java.lang.System\", method signature: \"getProperty(java.lang.String)\"}}, r: f(\"user.dir\")}.r"
                "{f: function() external {java: {class: \"java.lang.Runtime\", method signature: \"getRuntime()\"}}, r: f()}.r"]]
    (doseq [s bodies]
      (let [r (ev s)]
        (is (:error r) s)
        (is (nil? (:ok r)) s)))))
