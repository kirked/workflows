;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.jobs-test
  "Async continuations, job failure and retry cycles."
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [check! ended? start-model]]
            [wf.bpmn.parse :as p]
            [wf.engine.driver :as d]
            [wf.engine.timer :as timer])
  (:import (java.time Duration Instant)))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(defn- flow
  [from to]
  (str "<sequenceFlow id=\"" from "-" to "\" sourceRef=\"" from "\" targetRef=\"" to "\"/>"))

(defn- jobs
  [drv]
  (->> (vals (:jobs (d/open-waits drv)))
       (sort-by #(str (:job-id %)))
       (map #(assoc % :at (get-in (d/state drv) [:tokens (:step-id %) :process-step])))))

(defn- execute!
  [drv at]
  (let [[j] (filter #(= at (:at %)) (jobs drv))]
    (d/execute! drv {:type :job/execute :job-id (:job-id j)})
    (check! drv)))

(deftest async-before-and-after
  (let [drv (start-model (model (str "<startEvent id=\"s\"/>
    <userTask id=\"u\" camunda:asyncBefore=\"true\" camunda:asyncAfter=\"true\" camunda:jobPriority=\"7\"/>
    <endEvent id=\"e\" camunda:asyncAfter=\"true\"/>" (flow "s" "u") (flow "u" "e"))))]
    (is (= [["u" :before 7]] (map (juxt :at :phase :priority) (jobs drv))))
    (execute! drv "u")
    (d/complete! drv (first (d/waiting drv "u")))
    (is (= [["u" :after]] (map (juxt :at :phase) (jobs drv))))
    (execute! drv "u")
    (is (= [["e" :after]] (map (juxt :at :phase) (jobs drv))))
    (execute! drv "e")
    (is (ended? drv))))

(deftest async-join-waits-for-all-branches
  (let [drv (start-model (model (str "<startEvent id=\"s\"/><parallelGateway id=\"f\"/>
    <userTask id=\"a\" camunda:asyncAfter=\"true\"/><userTask id=\"b\" camunda:asyncAfter=\"true\"/>
    <parallelGateway id=\"j\" camunda:asyncBefore=\"true\"/><endEvent id=\"e\"/>"
                                     (flow "s" "f") (flow "f" "a") (flow "f" "b") (flow "a" "j")
                                     (flow "b" "j") (flow "j" "e"))))]
    (d/complete! drv (first (d/waiting drv "a")))
    (d/complete! drv (first (d/waiting drv "b")))
    (execute! drv "a")
    (is (empty? (filter #(= "j" (:at %)) (jobs drv))))
    (execute! drv "b")
    (execute! drv "j")
    (is (ended? drv))))

(defn- boundary
  [interrupting? async]
  (model (str "<startEvent id=\"s\"/><userTask id=\"u\"/>
    <boundaryEvent id=\"t\" attachedToRef=\"u\" cancelActivity=\"" interrupting? "\" " async "=\"true\">
      <timerEventDefinition><timeDuration>PT1H</timeDuration></timerEventDefinition></boundaryEvent>
    <userTask id=\"v\"/><endEvent id=\"e\"/><endEvent id=\"e2\"/>"
              (flow "s" "u") (flow "u" "e") (flow "t" "v") (flow "v" "e2"))))

(deftest async-boundary
  (doseq [interrupting? [true false]
          async ["camunda:asyncBefore" "camunda:asyncAfter"]]
    (testing [interrupting? async]
      (let [drv (start-model (boundary interrupting? async))]
        (d/fire-timer! drv (:job-id (first (jobs drv))))
        (check! drv)
        (is (= 1 (count (jobs drv))))
        (is (= (if interrupting? 0 1) (count (d/waiting drv "u"))))
        (execute! drv "t")
        (is (= 1 (count (d/waiting drv "v"))))
        (d/complete! drv (first (d/waiting drv "v")))
        (when-not interrupting? (d/complete! drv (first (d/waiting drv "u"))))
        (is (ended? (check! drv)))))))

(deftest failure-retry-and-incident
  (let [drv (start-model (model (str "<startEvent id=\"s\"/>
    <userTask id=\"a\" camunda:asyncBefore=\"true\">
      <extensionElements><camunda:failedJobRetryTimeCycle>PT1M,PT2M</camunda:failedJobRetryTimeCycle></extensionElements>
    </userTask><endEvent id=\"e\"/>" (flow "s" "a") (flow "a" "e"))))
        id (:job-id (first (jobs drv)))
        fail! (fn [retries first?]
                (d/execute! drv {:type :job/fail :job-id id :message "boom" :retries retries :first? first?})
                (:data (last (filter #(= :job/failed (:type %)) (d/events drv)))))
        now @(:clock drv)]
    (is (= [2 (.plusSeconds ^Instant now 60)] ((juxt :retries :retry-at) (fail! 3 true))))
    (is (= [1 (.plusSeconds ^Instant now 120)] ((juxt :retries :retry-at) (fail! 2 false))))
    (is (= 0 (:retries (fail! 1 false))))
    (is (= :failed-job (:kind (:data (last (d/events drv))))))
    (d/execute! drv {:type :job/update :job-id id :retries 1})
    (is (= :incident/resolved (:type (last (d/events drv)))))
    (check! drv)))

(deftest retry-plan
  (let [now (Instant/parse "2026-01-01T00:00:00Z")
        plan (fn [c r f] (let [{:keys [retries due]} (timer/retry-plan c r f now)]
                           [retries (some-> due (->> (Duration/between now)) str)]))]
    (is (= [2 nil] (plan nil 3 true)))
    (is (= [4 "PT5M"] (plan "R5/PT5M" 3 true)))
    (is (= [3 "PT5M"] (plan "R5/PT5M" 4 false)))
    (is (= [0 "PT5M"] (plan "R1/PT5M" 3 true)))
    (is (= [1 "PT7M"] (plan "PT7M" 3 true)))
    (is (= [2 nil] (plan "junk" 3 true)))))
