;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.compensation-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [ended? finish-at start-model]]
            [wf.bpmn.parse :as p]
            [wf.bpmn.validate :as validate]
            [wf.engine.driver :as d]))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" targetNamespace=\"t\">
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(defn- flow
  [& ids]
  (apply str (for [[a b] (partition 2 1 ids)]
               (str "<sequenceFlow id=\"" a "-" b "\" sourceRef=\"" a "\" targetRef=\"" b "\"/>"))))

(defn- task
  [id]
  (str "<userTask id=\"" id "\"/>"))

(defn- compensated
  "A task with its compensation handler undo-<id>."
  [id]
  (str (task id)
       "<boundaryEvent id=\"c-" id "\" attachedToRef=\"" id "\"><compensateEventDefinition/></boundaryEvent>"
       "<userTask id=\"undo-" id "\" isForCompensation=\"true\"/>"
       "<association id=\"as-" id "\" sourceRef=\"c-" id "\" targetRef=\"undo-" id "\"/>"))

(def ^:private throw-t
  "<intermediateThrowEvent id=\"t\"><compensateEventDefinition/></intermediateThrowEvent>")

(def ^:private cancel "<cancelEventDefinition/>")

(defn- transaction
  [body]
  (model (str "<startEvent id=\"s\"/><transaction id=\"tx\"><startEvent id=\"is\"/>" body
              "</transaction><endEvent id=\"e\"/>" (task "bad")
              "<boundaryEvent id=\"cb\" attachedToRef=\"tx\">" cancel "</boundaryEvent>"
              (flow "s" "tx" "e") (flow "cb" "bad" "e"))))

(defn- start
  [m]
  (start-model m nil nil))

(deftest throw-runs-handlers-at-once-and-waits
  (let [drv (start (model (str "<startEvent id=\"s\"/>" (compensated "a") (compensated "b") throw-t
                               (task "w") "<endEvent id=\"e\"/>" (flow "s" "a" "b" "t" "w" "e"))))]
    (finish-at drv "a")
    (finish-at drv "b")
    (is (every? seq [(d/waiting drv "undo-a") (d/waiting drv "undo-b")]))
    (is (empty? (:compensations (d/state drv))))
    (finish-at drv "undo-a")
    (is (empty? (d/waiting drv "w")))
    (finish-at drv "undo-b")
    (finish-at drv "w")
    (is (ended? drv))))

(deftest completed-subprocess-is-compensated-as-a-whole
  (let [drv (start (model (str "<startEvent id=\"s\"/><subProcess id=\"sub\"><startEvent id=\"is\"/>"
                               (compensated "a") "<endEvent id=\"ie\"/>" (flow "is" "a" "ie")
                               "</subProcess>" throw-t "<endEvent id=\"e\"/>"
                               (flow "s" "sub" "t" "e"))))]
    (finish-at drv "a")
    (finish-at drv "undo-a")
    (is (ended? drv))))

(deftest cancel-end-compensates-and-leaves-by-the-cancel-boundary
  (let [drv (start (transaction (str (compensated "a") "<endEvent id=\"no\">" cancel "</endEvent>"
                                     (flow "is" "a" "no"))))]
    (finish-at drv "a")
    (is (seq (d/waiting drv "undo-a")))
    (finish-at drv "undo-a")
    (is (seq (d/waiting drv "bad")))
    (finish-at drv "bad")
    (is (ended? drv))))

(deftest cancel-end-with-nothing-to-compensate
  (let [drv (start (transaction (str "<endEvent id=\"no\">" cancel "</endEvent>" (flow "is" "no"))))]
    (is (seq (d/waiting drv "bad")))))

(deftest rejected-compensation-models
  (let [codes (fn [body] (set (map :code (:errors (validate/validate (model body))))))
        line (str "<startEvent id=\"s\"/><endEvent id=\"e\"/>" (flow "s" "a" "e"))]
    (testing "handler without isForCompensation"
      (is (contains? (codes (str line (task "a") (task "h")
                                 "<boundaryEvent id=\"c\" attachedToRef=\"a\"><compensateEventDefinition/></boundaryEvent>"
                                 "<association id=\"as\" sourceRef=\"c\" targetRef=\"h\"/>"))
                     :boundary/compensation-handler)))
    (testing "two compensation boundaries"
      (is (contains? (codes (str line (compensated "a")
                                 "<boundaryEvent id=\"c2\" attachedToRef=\"a\"><compensateEventDefinition/></boundaryEvent>"))
                     :boundary/duplicate)))))
