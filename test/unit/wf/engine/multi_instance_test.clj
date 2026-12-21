;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.multi-instance-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [check! complete ended? finish-at start-model]]
            [wf.bpmn.multi-instance :as mi]
            [wf.bpmn.parse :as p]
            [wf.bpmn.validate :as validate]
            [wf.engine.driver :as d]
            [wf.job-definition :as jobdef]))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <error id=\"E\" errorCode=\"bad\"/>
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(defn- flow
  [from to]
  (str "<sequenceFlow id=\"" from "-" to "\" sourceRef=\"" from "\" targetRef=\"" to "\"/>"))

(defn- loop-of
  ([attrs] (loop-of attrs ""))
  ([attrs inside]
   (str "<multiInstanceLoopCharacteristics " attrs ">" inside "</multiInstanceLoopCharacteristics>")))

(defn- cardinality
  [n]
  (str "<loopCardinality>" n "</loopCardinality>"))

(defn- line
  "s -> mi -> e"
  [activity]
  (model (str "<startEvent id=\"s\"/>" activity "<endEvent id=\"e\"/>" (flow "s" "mi") (flow "mi" "e"))))

(defn- task
  [attrs characteristics]
  (str "<userTask id=\"mi\" " attrs ">" characteristics "</userTask>"))

(def over-items "camunda:collection=\"items\" camunda:elementVariable=\"item\"")

(defn- body-id
  [drv]
  (first (d/waiting drv "mi#multiInstanceBody")))

(defn- counters
  [drv]
  (let [v (d/local-variables drv (body-id drv))]
    (mapv v ["nrOfInstances" "nrOfActiveInstances" "nrOfCompletedInstances"])))

(deftest parallel-over-a-collection
  (let [drv (start-model (line (task "" (loop-of over-items))) {:items ["a" "b" "c"]} nil)
        ids (d/waiting drv "mi")]
    (is (= 3 (count ids)))
    (is (= [3 3 0] (counters drv)))
    (is (= [[0 "a"] [1 "b"] [2 "c"]]
           (sort (map #((juxt (fn [v] (v "loopCounter")) (fn [v] (v "item"))) (d/local-variables drv %)) ids))))
    (complete drv (nth ids 1))
    (is (= [3 2 1] (counters drv)))
    (complete drv (nth ids 0))
    (complete drv (nth ids 2))
    (is (ended? drv))
    (is (= {"items" ["a" "b" "c"]} (d/variables drv)))))

(deftest sequential-runs-one-at-a-time
  (let [drv (start-model (line (task "" (loop-of (str "isSequential=\"true\" " over-items))))
                         {:items [7 8]} nil)]
    (doseq [[i item] [[0 7] [1 8]]]
      (let [ids (d/waiting drv "mi")]
        (is (= 1 (count ids)))
        (is (= [2 1 i] (counters drv)))
        (is (= [i item] (mapv (d/variables drv (first ids)) ["loopCounter" "item"])))
        (complete drv (first ids))))
    (is (ended? drv))))

(deftest completion-condition-cancels-the-rest
  (doseq [sequential? [false true]]
    (let [drv (start-model
               (line (task "" (loop-of (str "isSequential=\"" sequential? "\"")
                                       (str (cardinality 4)
                                            "<completionCondition>${nrOfCompletedInstances == 2}</completionCondition>")))))]
      (complete drv (first (d/waiting drv "mi")))
      (complete drv (first (d/waiting drv "mi")))
      (is (ended? drv) (str "sequential " sequential?)))))

(deftest no-instances-leaves-at-once
  (is (ended? (start-model (line (task "" (loop-of over-items))) {:items []} nil)))
  (is (ended? (start-model (line (task "" (loop-of "" (cardinality "${n}")))) {:n 0} nil))))

(deftest unusable-loop-input
  (doseq [[characteristics vars] [[(loop-of over-items) {:items 3}]
                                  [(loop-of "" (cardinality "${n}")) {:n -1}]]]
    (let [drv (start-model (line (task "" characteristics)) vars nil)]
      (is (= [] (d/waiting drv "mi")))
      (is (some #{:incident/raised} (map :type (d/events drv)))))))

(deftest boundary-events-cover-the-body
  (let [m (model (str "<startEvent id=\"s\"/><serviceTask id=\"mi\" camunda:type=\"external\" camunda:topic=\"t\">"
                      (loop-of "" (cardinality 3)) "</serviceTask>"
                      "<boundaryEvent id=\"b\" attachedToRef=\"mi\"><errorEventDefinition errorRef=\"E\"/></boundaryEvent>"
                      "<userTask id=\"u\"/><endEvent id=\"e\"/>"
                      (flow "s" "mi") (flow "mi" "e") (flow "b" "u")))
        drv (start-model m)]
    (d/bpmn-error! drv (second (d/waiting drv "mi")) "bad")
    (check! drv)
    (is (= ["u"] (d/steps-at drv)))
    (finish-at drv "u")
    (is (ended? drv))))

(deftest every-activity-type
  (testing "handlers and expressions run once per element, input mappings per instance"
    (let [seen (atom [])
          record (fn [in] (swap! seen conj in) nil)]
      (doseq [activity [(str "<serviceTask id=\"mi\" camunda:class=\"a.B\">" (loop-of over-items) "</serviceTask>")
                        (str "<sendTask id=\"mi\" camunda:delegateExpression=\"${a}\">"
                             (loop-of (str "isSequential=\"true\" " over-items)) "</sendTask>")
                        (str "<serviceTask id=\"mi\" camunda:expression=\"${svc.go(local)}\">
                                <extensionElements><camunda:inputOutput>
                                  <camunda:inputParameter name=\"local\">${item}</camunda:inputParameter>
                                </camunda:inputOutput></extensionElements>"
                             (loop-of over-items) "</serviceTask>")
                        (str "<serviceTask id=\"mi\"><extensionElements><camunda:connector>
                                <camunda:connectorId>c</camunda:connectorId></camunda:connector></extensionElements>"
                             (loop-of over-items) "</serviceTask>")
                        (str "<scriptTask id=\"mi\" scriptFormat=\"feel\">" (loop-of over-items)
                             "<script>item</script></scriptTask>")]]
        (reset! seen [])
        (let [drv (start-model (line activity) {:items [1 2]}
                               {:delegates {"a.B" {:fn record} "a" {:fn record}}
                                :beans {"svc" {"go" record}}
                                :connector (fn [in] (record in) {})})]
          (is (ended? drv) activity)
          (is (or (= 2 (count @seen)) (re-find #"scriptTask" activity)) activity)))))
  (testing "embedded subprocess"
    (let [drv (start-model
               (line (str "<subProcess id=\"mi\">" (loop-of over-items)
                          "<startEvent id=\"is\"/><userTask id=\"in\"/><endEvent id=\"ie\"/>"
                          (flow "is" "in") (flow "in" "ie") "</subProcess>"))
               {:items ["a" "b"]} nil)
          [x y] (d/waiting drv "in")]
      (is (= #{"a" "b"} (set (map #(get (d/variables drv %) "item") [x y]))))
      (complete drv x)
      (is (not (ended? drv)))
      (complete drv y)
      (is (ended? drv)))))

(def ^:private async-model
  (line (task (str "camunda:asyncBefore=\"true\" camunda:jobPriority=\"7\"")
              (loop-of "camunda:asyncAfter=\"true\"" (cardinality 2)))))

(deftest body-and-instance-job-definitions
  (is (= [["mi" "async-continuation" "async-before"]
          ["mi#multiInstanceBody" "async-continuation" "async-after"]]
         (sort (map (juxt :process-step :type :configuration) (jobdef/of-model async-model))))))

(deftest expansion
  (let [m (mi/expand async-model)]
    (is (= m (mi/expand m)))
    (is (= :multi-instance-body (get-in m [:elements "mi#multiInstanceBody" :type])))
    (is (= "mi#multiInstanceBody" (get-in m [:elements "mi" :scope])))))

(deftest validation
  (is (= [:activity/no-loop-size]
         (->> (validate/validate (line (task "" (loop-of "")))) :errors (map :code)
              (filter #{:activity/no-loop-size}))))
  (is (some #{:activity/loop-output}
            (->> (line (str "<serviceTask id=\"mi\" camunda:expression=\"${1}\">
                               <extensionElements><camunda:inputOutput>
                                 <camunda:outputParameter name=\"o\">1</camunda:outputParameter>
                               </camunda:inputOutput></extensionElements>"
                            (loop-of "" (cardinality 2)) "</serviceTask>"))
                 validate/validate :errors (map :code)))))
