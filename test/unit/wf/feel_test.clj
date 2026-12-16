(ns wf.feel-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.feel :as feel]))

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

(deftest evaluate-spike
  (testing "numbers, strings, booleans, collections"
    (is (= {:ok 3M} (feel/evaluate (:ok (feel/parse-expression "x + 1")) {:x 2})))
    (is (= {:ok [2M 4M]} (feel/evaluate (:ok (feel/parse-expression "for i in xs return i * 2")) {"xs" [1 2]})))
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
  (testing "type errors yield null, per FEEL"
    (is (= {:ok nil} (feel/evaluate (:ok (feel/parse-expression "1 + \"a\"")) {})))))

(deftest startup-time
  ;; first use builds the engine and loads the parser; informational
  (let [t0 (System/nanoTime)]
    (feel/parse-expression "x")
    (println "feel first-parse ms:" (/ (- (System/nanoTime) t0) 1e6))
    (is true)))
