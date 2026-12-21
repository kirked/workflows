;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.modification-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [check! status]]
            [wf.bpmn.parse :as p]
            [wf.engine.driver :as d]))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(defn- flow
  ([from to] (flow (str from "-" to) from to))
  ([id from to] (str "<sequenceFlow id=\"" id "\" sourceRef=\"" from "\" targetRef=\"" to "\"/>")))

(defn- user
  [id & [attrs]]
  (str "<userTask id=\"" id "\" " attrs "/>"))

(defn- run
  [body vars]
  (let [drv (d/driver (model body))]
    (d/start! drv vars)
    (check! drv)))

(defn- mod!
  [drv instructions & [opts]]
  (d/modify! drv instructions opts)
  (check! drv))

(def ^:private line
  (str "<startEvent id=\"s\"/>" (user "A") (user "B") (user "C") "<endEvent id=\"e\"/>"
       (flow "s" "A") (flow "A" "B") (flow "B" "C") (flow "C" "e")))

(deftest start-before-and-cancel
  (let [drv (run line nil)]
    (is (= ["A"] (d/steps-at drv)))
    (mod! drv [{:kind :start-before :element-id "C" :variables {"x" 1}}])
    (is (= ["A" "C"] (d/steps-at drv)))
    (is (= 1 ((d/variables drv) "x")))
    (mod! drv [{:kind :cancel :step-id (first (d/waiting drv "A"))}])
    (is (= ["C"] (d/steps-at drv)))
    (is (= :active (status drv)))
    (mod! drv [{:kind :start-after :element-id "C"}])
    (is (= ["C"] (d/steps-at drv)))
    (let [d2 (run line nil)]
      (mod! d2 [{:kind :start-transition :flow-id "B-C"}
                {:kind :cancel-all :element-id "A"}])
      (is (= ["C"] (d/steps-at d2))))))

(deftest cancelling-everything-ends-the-run
  (let [drv (run line nil)]
    (mod! drv [{:kind :cancel :step-id (first (d/waiting drv "A"))}])
    (is (= :canceled (status drv)))
    (is (empty? (:tokens (d/state drv))))))

(deftest cancel-then-start-keeps-the-run
  (let [drv (run line nil)]
    (mod! drv [{:kind :cancel :step-id (first (d/waiting drv "A"))}
               {:kind :start-before :element-id "B"}])
    (is (= :active (status drv)))
    (is (= ["B"] (d/steps-at drv)))))

(deftest errors
  (let [drv (run line nil)
        fails (fn [instruction]
                (try (d/modify! drv [instruction]) nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (is (= :engine/modification (:type (fails {:kind :start-before :element-id "zz"}))))
    (is (= 400 (:status (fails {:kind :start-before :element-id "zz"}))))
    (is (= 500 (:status (fails {:kind :start-after :element-id "e"}))))
    (is (= 400 (:status (fails {:kind :cancel :step-id (java.util.UUID. 9 9)}))))
    (is (= ["A"] (d/steps-at drv)))))

(deftest subprocess-scopes-are-created
  (let [drv (run (str "<startEvent id=\"s\"/><subProcess id=\"S\"><startEvent id=\"ss\"/>"
                      (user "X") (user "Y") "<endEvent id=\"se\"/>"
                      (flow "ss" "X") (flow "X" "Y") (flow "Y" "se") "</subProcess>"
                      "<endEvent id=\"e\"/>" (flow "s" "S") (flow "S" "e"))
                 nil)]
    (mod! drv [{:kind :start-before :element-id "Y"}])
    (is (= ["S" "X" "Y"] (d/steps-at drv)))
    (let [s1 (first (d/waiting drv "S"))]
      (is (= s1 (get-in (d/state drv) [:tokens (first (d/waiting drv "Y")) :scope])))
      (mod! drv [{:kind :start-before :element-id "Y" :ancestor (:run-id drv)}])
      (is (= 2 (count (d/waiting drv "S"))))
      (testing "an ambiguous ancestor fails"
        (is (thrown? clojure.lang.ExceptionInfo (d/modify! drv [{:kind :start-before :element-id "X"}])))))
    (mod! drv (mapv (fn [id] {:kind :cancel :step-id id}) (d/waiting drv "X")))
    (is (= :active (status drv)))))

(defn- refused
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(def ^:private mi
  (str "<startEvent id=\"s\"/>" (user "A")
       "<userTask id=\"M\"><multiInstanceLoopCharacteristics isSequential=\"false\">
          <loopCardinality>2</loopCardinality></multiInstanceLoopCharacteristics></userTask>"
       "<userTask id=\"Q\"><multiInstanceLoopCharacteristics isSequential=\"true\">
          <loopCardinality>2</loopCardinality></multiInstanceLoopCharacteristics></userTask>"
       "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "e") (flow "M" "e") (flow "Q" "e")))

(deftest multi-instance-bodies-and-instances
  (let [drv (run mi nil)
        counter #(get-in (d/state drv) [:variables %])]
    (mod! drv [{:kind :start-before :element-id "M#multiInstanceBody"}])
    (is (= 2 (count (d/waiting drv "M"))))
    (mod! drv [{:kind :start-before :element-id "M"}])
    (is (= 3 (count (d/waiting drv "M"))))
    (mod! drv [{:kind :cancel :step-id (first (d/waiting drv "M"))}])
    (is (= 2 (count (d/waiting drv "M"))))
    (mod! drv [{:kind :start-before :element-id "Q"}])
    (is (= 1 (count (d/waiting drv "Q"))))
    (testing "a sequential body takes no concurrent instance"
      (is (= {:status 500 :error-type "ProcessEngineException"}
             (select-keys (refused #(d/modify! drv [{:kind :start-before :element-id "Q"}]))
                          [:status :error-type]))))))

(def ^:private boundary
  (str "<startEvent id=\"s\"/>" (user "A")
       "<boundaryEvent id=\"b\" attachedToRef=\"A\"><timerEventDefinition><timeDuration>PT1H</timeDuration>
          </timerEventDefinition></boundaryEvent>"
       (user "T") "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "e") (flow "b" "T") (flow "T" "e")))

(deftest starting-a-boundary-event-fires-it
  (let [drv (run boundary nil)]
    (mod! drv [{:kind :start-before :element-id "b"}])
    (is (= ["T"] (d/steps-at drv)))))

(deftest start-with-a-plain-task-as-ancestor
  (let [sub (str "<startEvent id=\"s\"/>" (user "A")
                 "<subProcess id=\"S\"><startEvent id=\"ss\"/>" (user "Y") "<endEvent id=\"se\"/>"
                 (flow "ss" "Y") (flow "Y" "se") "</subProcess>"
                 "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "S") (flow "S" "e"))
        drv (run sub nil)]
    (mod! drv [{:kind :start-before :element-id "Y" :ancestor (first (d/waiting drv "A"))}])
    (is (= ["A" "S" "Y"] (d/steps-at drv)))))

(def ^:private io
  (str "<startEvent id=\"s\"/>"
       "<userTask id=\"A\"><extensionElements><camunda:inputOutput>
          <camunda:inputParameter name=\"i\">in</camunda:inputParameter>
          <camunda:outputParameter name=\"o\">out</camunda:outputParameter>
        </camunda:inputOutput></extensionElements></userTask>"
       "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "e")))

(deftest io-mappings-run-on-start-and-cancel-unless-skipped
  (let [drv (run io nil)]
    (mod! drv [{:kind :start-before :element-id "A"}])
    (is (= 2 (count (d/waiting drv "A"))))
    (mod! drv [{:kind :cancel :step-id (first (d/waiting drv "A"))}])
    (is (= "out" ((d/variables drv) "o"))))
  (let [drv (run io nil)]
    (mod! drv [{:kind :start-before :element-id "A"}
               {:kind :cancel :step-id (first (d/waiting drv "A"))}]
          {:skip-io-mappings? true})
    (is (nil? ((d/variables drv) "o")))))

(deftest silent-modification-is-in-the-event
  (let [drv (run line nil)]
    (mod! drv [{:kind :start-before :element-id "C"}] {:silent? true :annotation "x"})
    (is (= {:silent? true :annotation "x"}
           (select-keys (:data (last (filter #(= :run/modified (:type %)) (d/events drv))))
                        [:silent? :annotation])))))
