;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.external-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [check! start-model]]
            [wf.bpmn.parse :as p]
            [wf.engine.driver :as d]))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(def ^:private flow-ids (atom 0))

(defn- flow
  [from to]
  (str "<sequenceFlow id=\"f" (swap! flow-ids inc) "\" sourceRef=\"" from "\" targetRef=\"" to "\"/>"))

(deftest manual-and-undefined-tasks-pass-straight-through
  (let [drv (start-model (model (str "<startEvent id=\"s\"/><manualTask id=\"m\"/><task id=\"t\"/>
    <userTask id=\"u\"/>" (flow "s" "m") (flow "m" "t") (flow "t" "u"))))]
    (is (= 1 (count (d/waiting drv "u"))))
    (is (empty? (d/waiting drv "m")))
    (is (= 1 (count (:tokens (d/state drv)))) "only the user task remains")
    (check! drv)))

(deftest external-priority-and-failure
  (let [drv (start-model
             (model (str "<startEvent id=\"s\"/>
    <serviceTask id=\"w\" camunda:type=\"external\" camunda:topic=\"t\" camunda:taskPriority=\"5\"/>
    <endEvent id=\"e\"/>" (flow "s" "w") (flow "w" "e"))))
        step (first (d/waiting drv "w"))
        of (fn [t] (filter #(= t (:type %)) (d/events drv)))
        fail! (fn [m] (d/execute! drv (merge {:type :step/fail :step-id step} m)))]
    (is (= 5 (:priority (:data (first (of :job/created))))))
    (fail! {:retries 0 :message "boom" :details "trace" :worker-id "w1"})
    (fail! {:retries 0})
    (is (= "trace" (:details (:data (first (of :job/failed))))))
    (is (= 1 (count (of :incident/raised))))
    (testing "retries resolve the incident"
      (fail! {:retries 2})
      (is (= 1 (count (of :incident/resolved)))))
    (check! drv)))
