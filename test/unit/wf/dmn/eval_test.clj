;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.dmn.eval-test
  "Smoke tests; parity with Camunda is in differential.decision-test."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [wf.bpmn.parse :as bpmn]
            [wf.bpmn.validate :as validate]
            [wf.dmn.eval :as dmn-eval]
            [wf.dmn.parse :as dmn]
            [wf.engine.driver :as driver]))

(def ^:private discount
  (dmn/parse (.readAllBytes (io/input-stream "test/models/dmn/discount.dmn"))))

(deftest evaluation-returns-history-data
  (let [{:keys [result decisions]} (dmn-eval/evaluate discount "discount" {"amount" 2000})
        [tier table] decisions]
    (is (= [{"pct" {:type :long :value 20}}] result))
    (is (= "tier" (:decision-key tier)))
    (is (= ["i1" "i2"] (map :id (:inputs table))))
    (is (= [["r1" 1]] (map (juxt :rule-id :rule-order) (:matched-rules table))))))

(deftest result-mapping
  (let [rows [{"a" {:type :long :value 1}}]]
    (is (= {:type :long :value 1} (dmn-eval/map-result "singleEntry" rows)))
    (is (= [{"a" 1}] (:value (dmn-eval/map-result nil rows))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (dmn-eval/map-result "singleResult" (into rows rows))))))

(defn- process
  [attrs]
  (first
   (bpmn/parse
    (.getBytes
     (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
          " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"d\" targetNamespace=\"n\">"
          "<process id=\"p\" isExecutable=\"true\"><startEvent id=\"s\"/>"
          "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"rule\"/>"
          "<businessRuleTask id=\"rule\" " attrs "/>"
          "<sequenceFlow id=\"f2\" sourceRef=\"rule\" targetRef=\"wait\"/>"
          "<receiveTask id=\"wait\"/></process></definitions>")
     "UTF-8"))))

(deftest business-rule-task
  (let [model (process (str "camunda:decisionRef=\"discount\" camunda:resultVariable=\"pct\""
                            " camunda:mapDecisionResult=\"singleEntry\""))
        d (driver/driver model {:decisions {"discount" discount}})]
    (driver/start! d {"amount" 2000})
    (is (= 20 (get (driver/variables d) "pct")))))

(deftest bad-references-fail-validation
  (doseq [attrs ["camunda:decisionRefBinding=\"nope\""
                 "camunda:decisionRefBinding=\"version\""
                 "camunda:decisionRefBinding=\"versionTag\""
                 "camunda:mapDecisionResult=\"nope\""]]
    (testing attrs
      (is (seq (:errors (validate/validate (process (str "camunda:decisionRef=\"k\" " attrs)))))))))
