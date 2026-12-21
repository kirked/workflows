;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.coverage-test
  "Behaviour found by the Camunda coverage comparison (differential.coverage-test)."
  (:require [clojure.test :refer [deftest is]]
            [unit.wf.engine.support :refer [check! ended? finish-at start-model]]
            [wf.bpmn.parse :as p]
            [wf.engine.driver :as d]))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                                  " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
                                  "<signal id=\"S\" name=\"sig\"/><error id=\"E\" errorCode=\"bad\"/>"
                                  "<process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(defn- flows
  [& paths]
  (apply str (for [path paths
                   [a b] (partition 2 1 path)]
               (str "<sequenceFlow id=\"" a "-" b "\" sourceRef=\"" a "\" targetRef=\"" b "\"/>"))))

(defn- task
  [id & [attrs]]
  (str "<userTask id=\"" id "\" " attrs "/>"))

(defn- handler
  [host]
  (str "<boundaryEvent id=\"c-" host "\" attachedToRef=\"" host "\"><compensateEventDefinition/></boundaryEvent>"
       "<userTask id=\"undo-" host "\" isForCompensation=\"true\"/>"))

(defn- association
  [host]
  (str "<association id=\"a-" host "\" associationDirection=\"One\" sourceRef=\"c-" host "\" targetRef=\"undo-" host "\"/>"))

(def ^:private signal-def "<signalEventDefinition signalRef=\"S\"/>")

(deftest signal-throw-wakes-the-same-run
  (let [drv (start-model
             (model (str "<startEvent id=\"s\"/><parallelGateway id=\"f\"/>"
                         "<intermediateCatchEvent id=\"w\">" signal-def "</intermediateCatchEvent>"
                         (task "x")
                         "<intermediateThrowEvent id=\"t\">" signal-def "</intermediateThrowEvent>"
                         (task "after") (task "caught")
                         "<endEvent id=\"e\"/>"
                         (flows ["s" "f" "w" "caught" "e"] ["f" "x" "t" "after" "e"]))))]
    (finish-at drv "x")
    (is (= ["after" "caught"] (d/steps-at drv)))))

(deftest event-subprocess-compensates-its-own-activities
  (let [drv (start-model
             (model (str "<startEvent id=\"s\"/>" (task "a") (handler "a")
                         "<endEvent id=\"e\"/>"
                         "<subProcess id=\"esp\" triggeredByEvent=\"true\">"
                         "<startEvent id=\"es\">" signal-def "</startEvent>"
                         (task "h") (handler "h")
                         "<intermediateThrowEvent id=\"th\"><compensateEventDefinition/></intermediateThrowEvent>"
                         (task "z")
                         (flows ["es" "h" "th" "z"]) (association "h")
                         "</subProcess>"
                         (task "b")
                         (flows ["s" "a" "b" "e"]) (association "a"))))]
    (finish-at drv "a")
    (d/signal! drv "sig")
    (check! drv)
    (finish-at drv "h")
    (is (= ["esp" "th" "undo-a" "undo-h"] (d/steps-at drv)))))

(deftest async-after-has-a-job-per-flow
  (let [drv (start-model
             (model (str "<startEvent id=\"s\"/><parallelGateway id=\"f\" camunda:asyncAfter=\"true\"/>"
                         (task "a") (task "b") "<endEvent id=\"e\"/>"
                         (flows ["s" "f" "a" "e"] ["f" "b" "e"]))))]
    (is (= ["f" "f"] (d/steps-at drv)))))

(deftest external-task-getters-in-error-event-definitions
  (let [drv (start-model
             (model (str "<startEvent id=\"s\"/>"
                         "<serviceTask id=\"x\" camunda:type=\"external\" camunda:topic=\"t\"><extensionElements>"
                         "<camunda:errorEventDefinition id=\"d\" errorRef=\"E\""
                         " expression=\"${externalTask.getErrorMessage() == 'biz'}\"/>"
                         "</extensionElements></serviceTask><endEvent id=\"e\"/>"
                         (flows ["s" "x" "e"]))))]
    (finish-at drv "x")
    (is (ended? drv))))

(deftest start-by-key-takes-the-only-start-event
  (let [drv (start-model
             (model (str "<startEvent id=\"t\"><timerEventDefinition><timeDuration>PT1H</timeDuration>"
                         "</timerEventDefinition></startEvent>" (task "a") (flows ["t" "a"]))))]
    (is (= ["a"] (d/steps-at drv)))))

(deftest conditional-boundary-sees-multi-instance-counters
  (let [drv (start-model
             (model (str "<startEvent id=\"s\"/><userTask id=\"m\"><multiInstanceLoopCharacteristics>"
                         "<loopCardinality>2</loopCardinality></multiInstanceLoopCharacteristics></userTask>"
                         "<boundaryEvent id=\"c\" attachedToRef=\"m\" cancelActivity=\"false\">"
                         "<conditionalEventDefinition><condition>${true}</condition></conditionalEventDefinition>"
                         "</boundaryEvent>" (task "n") "<endEvent id=\"e\"/>"
                         (flows ["s" "m" "e"] ["c" "n"]))))
        before (count (d/waiting drv "n"))]
    (d/complete! drv (first (d/waiting drv "m")))
    (check! drv)
    (is (< before (count (d/waiting drv "n"))))))
