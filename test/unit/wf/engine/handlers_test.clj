;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.handlers-test
  "Delegates, beans, listeners, field injection and execution.setVariable."
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [check! ended? start-model]]
            [wf.bpmn.parse :as p]
            [wf.engine.driver :as d]))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <message id=\"M\" name=\"m\"/><error id=\"E\" errorCode=\"bad\"/>
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(defn- flow
  [from to]
  (str "<sequenceFlow id=\"" from "-" to "\" sourceRef=\"" from "\" targetRef=\"" to "\"/>"))

(defn- ext
  [& body]
  (str "<extensionElements>" (apply str body) "</extensionElements>"))

(defn- listener
  [tag event attrs]
  (str "<camunda:" tag " event=\"" event "\" " attrs "/>"))

(defn- line
  [& elements]
  (str "<startEvent id=\"s\"/>" (apply str elements) "<endEvent id=\"e\"/>"))

(deftest delegates-and-fields
  (let [seen (atom [])
        record (fn [r] (fn [in] (swap! seen conj in) r))
        m (model (str (line (str "<serviceTask id=\"a\" camunda:class=\"a.B\">"
                                 (ext "<camunda:field name=\"url\" stringValue=\"u\"/>"
                                      "<camunda:field name=\"twice\"><camunda:expression>${n * 2}</camunda:expression></camunda:field>")
                                 "</serviceTask>")
                            "<sendTask id=\"b\" camunda:delegateExpression=\"${ship}\"/>"
                            "<serviceTask id=\"c\" camunda:expression=\"${calc.add(n, x)}\" camunda:resultVariable=\"sum\"/>")
                      (flow "s" "a") (flow "a" "b") (flow "b" "c") (flow "c" "e")))
        drv (start-model m {:n 2} {:delegates {"a.B" {:fn (record {:variables {:x 5}})}
                                               "ship" {:fn (record nil)}}
                                   :beans {"calc" {"add" +}}})]
    (is (ended? drv))
    (is (= {"n" 2 "x" 5 "sum" 7} (d/variables drv)))
    (is (= {:url "u" :twice 4} (:fields (first @seen))))
    (is (= {:n 2 :x 5} (:variables (second @seen))))
    (is (= "b" (:current-activity-id (:execution (second @seen)))))))

(deftest bpmn-errors-from-handlers-and-beans
  (let [body (fn [attrs]
               (model (str "<startEvent id=\"s\"/><serviceTask id=\"a\" " attrs "/>"
                           "<boundaryEvent id=\"b\" attachedToRef=\"a\"><errorEventDefinition errorRef=\"E\"/></boundaryEvent>"
                           "<endEvent id=\"e\"/><userTask id=\"u\"/>" (flow "s" "a") (flow "a" "e") (flow "b" "u"))))
        thrown {:bpmn-error {:code "bad"}}]
    (doseq [[attrs opts] [["camunda:class=\"a.B\"" {:delegates {"a.B" {:fn (fn [_] thrown)}}}]
                          ["camunda:expression=\"${svc.go()}\"" {:beans {"svc" {"go" (fn [] thrown)}}}]]]
      (is (= ["u"] (d/steps-at (start-model (body attrs) nil opts)))))))

(deftest variables-set-by-expressions
  (let [m (model (str (line "<serviceTask id=\"a\" camunda:expression=\"${execution.setVariable('n', n + 1)}\"/>"
                            "<serviceTask id=\"b\" camunda:expression=\"${svc.tag(execution)}\" camunda:resultVariable=\"r\"/>")
                      (flow "s" "a") (flow "a" "b") (flow "b" "e")))
        drv (start-model m {:n 1} {:beans {"svc" {"tag" (fn [x] {:result (:current-activity-id x)
                                                                 :variables {:tagged true}})}}})]
    (is (ended? drv))
    (is (= {"n" 2 "tagged" true "r" "b"} (d/variables drv)))))

(deftest a-handler-in-a-loop-runs-each-time
  (let [calls (atom 0)
        m (model (str "<startEvent id=\"s\"/><serviceTask id=\"a\" camunda:class=\"a.B\"/>
                       <exclusiveGateway id=\"g\" default=\"g-e\"/><endEvent id=\"e\"/>"
                      (flow "s" "a") (flow "a" "g") (flow "g" "e")
                      "<sequenceFlow id=\"again\" sourceRef=\"g\" targetRef=\"a\">
                         <conditionExpression>${n &lt; 3}</conditionExpression></sequenceFlow>"))
        drv (start-model m nil {:delegates {"a.B" {:fn (fn [_] {:variables {:n (swap! calls inc)}})}}})]
    (is (ended? drv))
    (is (= 3 @calls))))

(deftest execution-listeners
  (let [seen (atom [])
        note (fn [n] (str "expression=\"${log.note('" n "', execution)}\""))
        l (fn [event n] (listener "executionListener" event (note n)))
        m (model (str (ext (l "start" "process-start") (l "end" "process-end"))
                      "<startEvent id=\"s\"/>
                       <userTask id=\"u\">" (ext (l "start" "u-start") (l "end" "u-end")) "</userTask>"
                      "<boundaryEvent id=\"b\" attachedToRef=\"u\">"
                      (ext (l "start" "b-start"))
                      "<messageEventDefinition messageRef=\"M\"/></boundaryEvent>"
                      "<endEvent id=\"e\"/><endEvent id=\"f\"/>"
                      "<sequenceFlow id=\"s-u\" sourceRef=\"s\" targetRef=\"u\">" (ext (l "take" "take")) "</sequenceFlow>"
                      (flow "u" "e") (flow "b" "f")))
        opts {:beans {"log" {"note" (fn [n x] (swap! seen conj [n (:event-name x)]) nil)}}}]
    (testing "completion"
      (let [drv (start-model m nil opts)]
        (d/complete! drv (first (d/waiting drv "u")))
        (check! drv)
        (is (= [["process-start" "start"] ["take" "take"] ["u-start" "start"] ["u-end" "end"]
                ["process-end" "end"]]
               @seen))))
    (testing "interruption"
      (reset! seen [])
      (let [drv (start-model m nil opts)]
        (d/correlate! drv "m")
        (check! drv)
        (is (= ["process-start" "take" "u-start" "u-end" "b-start" "process-end"] (map first @seen)))))))

(deftest listener-delegates-and-task-listeners
  (let [seen (atom [])
        opts {:delegates {"L" {:fn (fn [in]
                                     (swap! seen conj [(get-in in [:task :event-name]) (:fields in)])
                                     {:variables {:touched true}})}}}
        tl (fn [event] (str "<camunda:taskListener event=\"" event "\" class=\"L\">"
                            "<camunda:field name=\"k\" stringValue=\"v\"/></camunda:taskListener>"))
        m (model (str (line "<userTask id=\"u\">" (ext (tl "create") (tl "complete") (tl "delete")) "</userTask>")
                      (flow "s" "u") (flow "u" "e")))]
    (let [drv (start-model m nil opts)]
      (is (= {"touched" true} (d/variables drv)))
      (d/complete! drv (first (d/waiting drv "u")))
      (check! drv)
      (is (= [["create" {:k "v"}] ["complete" {:k "v"}]] @seen)))
    (reset! seen [])
    (let [drv (start-model m nil opts)]
      (d/execute! drv {:type :run/cancel})
      (is (= ["create" "delete"] (map first @seen))))))

(deftest message-throws-behave-as-service-tasks
  (testing "external"
    (let [m (model (str (line "<intermediateThrowEvent id=\"t\"><messageEventDefinition camunda:type=\"external\" camunda:topic=\"x\"/></intermediateThrowEvent>")
                        (flow "s" "t") (flow "t" "e")))
          drv (start-model m)]
      (is (= [["x" "intermediateMessageThrowEvent"]]
             (map (juxt :topic :activity-type) (vals (:jobs (d/open-waits drv))))))
      (d/complete! drv (first (d/waiting drv "t")))
      (check! drv)
      (is (ended? drv))))
  (testing "class on an end event"
    (let [calls (atom 0)
          m (model (str "<startEvent id=\"s\"/><endEvent id=\"e\"><messageEventDefinition camunda:class=\"a.B\"/></endEvent>"
                        (flow "s" "e")))]
      (is (ended? (start-model m nil {:delegates {"a.B" {:fn (fn [_] (swap! calls inc) nil)}}})))
      (is (= 1 @calls)))))
