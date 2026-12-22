;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.bpmn.parse-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [wf.bpmn.parse :as p]
            [wf.schema.model :as model]))

(defn- load-models
  [n]
  (p/parse (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models" n)))))
(defn- m1
  [n]
  (first (load-models n)))
(defn- el
  [m id]
  (get-in m [:elements id]))
(defn- kinds
  [m]
  (set (map :kind (:unsupported m))))

(deftest all-fixtures-validate
  (doseq [n ["simple.bpmn" "activiti-ns.bpmn" "tasks.bpmn" "events.bpmn" "structure.bpmn"
             "unsupported.bpmn" "multi-process.bpmn"]
          m (load-models n)]
    (testing n
      (is (nil? (model/explain m))))))

(deftest simple
  (let [m (m1 "simple.bpmn")
        c (el m "charge")]
    (is (= "invoice" (:model/key m)))
    (is (true? (:model/executable? m)))
    (is (= "P30D" (:model/history-ttl m)))
    (is (= {:kind :external :topic [:el/lit "charge-card"]} (:impl c)))
    (is (true? (:async-before? c)))
    (is (false? (:exclusive? c)))
    (is (= [:el/lit "5"] (:job-priority c)))
    (is (= [:el/lit "R3/PT10M"] (:retry-cycle c)))
    (is (= ["f1"] (:in c)))
    (is (= ["f2"] (:out c)))
    (is (= ["f3" "f4"] (:out (el m "gw"))))
    (is (= "f3" (:default (el m "gw"))))
    (is (= [:el/raw :juel "${amount > 100}"] (:condition (get-in m [:flows "f4"]))))
    (is (= {:id "f4" :from "gw" :to "done"} (select-keys (get-in m [:flows "f4"]) [:id :from :to])))
    (is (= [[:el/raw :juel "${amount * 2}"] [:el/lit "abc"]]
           (map :value (take 2 (:inputs c)))))
    (is (= [:el/list [[:el/lit "a"] [:el/raw :juel "${b}"]]] (:value (nth (:inputs c) 2))))
    (is (= [:el/map {"k" [:el/lit "v"]}] (:value (nth (:inputs c) 3))))
    (is (= [:el/raw :juel "${result}"] (:value (first (:outputs c)))))
    (is (= "Err1" (get-in c [:error-event-definitions 0 :error-ref])))
    (is (empty? (:unsupported m)))
    (is (= 4 (first (:loc (el m "start")))) "line numbers kept")))

(deftest activiti-namespace
  (let [m (m1 "activiti-ns.bpmn")
        t (el m "t")]
    (is (= {:kind :class :class "com.acme.Delegate"} (:impl t)))
    (is (true? (:async-before? t)))
    (is (= "rv" (:result-variable t)))))

(deftest tasks
  (let [m (m1 "tasks.bpmn")]
    (is (= {:key "app:start.html"} (:form (el m "s"))))
    (is (= "starter" (:initiator (el m "s"))))
    (is (= [{:name "f1" :value [:el/lit "x"]} {:name "f2" :value [:el/raw :juel "${y}"]}]
           (:fields (el m "cls"))))
    (is (= ["start" "end"] (map :event (:execution-listeners (el m "cls")))))
    (is (= {:kind :delegate-expression :expr [:el/raw :juel "${bean}"]} (:impl (el m "del"))))
    (is (true? (:async-after? (el m "del"))))
    (is (= {:kind :expression :expr [:el/raw :juel "${bean.go(a, 1)}"]} (:impl (el m "expr"))))
    (is (= "out" (:result-variable (el m "expr"))))
    (is (= {:kind :connector :connector-id "http-connector"} (select-keys (:impl (el m "conn")) [:kind :connector-id])))
    (is (= :send-task (:type (el m "send"))))
    (is (= {:ref "Msg1" :name [:el/raw :juel "order-${x}"]} (:message (el m "recv"))))
    (let [u (el m "user")]
      (is (= [:el/raw :juel "${who}"] (get-in u [:user :assignee])))
      (is (= [:el/lit "g1,g2"] (get-in u [:user :candidate-groups])))
      (is (= "create" (get-in u [:task-listeners 0 :event])))
      (is (= "form1" (get-in u [:form :key])))
      (is (= "n" (get-in u [:form :fields 0 :id])))
      (is (= {"p" "v"} (:properties u))))
    (is (= :dmn (get-in (el m "brt") [:impl :kind])))
    (is (= :manual-task (:type (el m "man"))))
    (is (= :task (:type (el m "undef"))))
    (is (= {:kind :script :language :feel :format "feel" :text "1 + 2"} (:impl (el m "feelscript"))))
    (is (empty? (:unsupported m)))
    (is (not (contains? (:elements m) "do1")) "data objects ignored")))

(deftest events
  (let [m (m1 "events.bpmn")
        ev #(:event (el m %))]
    (is (= {:kind :message :ref "M" :name [:el/lit "msg"]} (ev "smsg")))
    (is (= {:kind :timer :cycle [:el/lit "R3/PT1H"]} (ev "stimer")))
    (is (= :signal (:kind (ev "ssig"))))
    (is (= {:kind :conditional :variable-name "v" :variable-events ["create" "update"]}
           (dissoc (ev "scond") :condition)))
    (is (= {:kind :timer :duration [:el/lit "PT1H"]} (ev "tcatch")))
    (is (= {:kind :link :name [:el/lit "L"]} (ev "lcatch")))
    (is (= false (:wait-for-completion? (ev "comp"))))
    (is (= {:kind :class :class "a.B"} (:impl (el m "mthrow"))))
    (is (= {:kind :error :ref "E" :code "E1" :error-message-variable "em"} (ev "berr")))
    (is (= "task1" (:attached-to (el m "berr"))))
    (is (true? (:interrupting? (el m "berr"))))
    (is (false? (:interrupting? (el m "bt"))))
    (is (= "X" (:code (ev "besc"))))
    (is (= :terminate (:kind (ev "eterm"))))
    (is (= :cancel (:kind (ev "ecancel"))))
    (is (= [:message :signal] (map :kind (:defs (ev "multi")))))
    (is (= :multiple (:kind (ev "multi"))))))

(deftest structure
  (let [m (m1 "structure.bpmn")]
    (is (= :sub-process (:type (el m "sub"))))
    (is (= "sub" (:scope (el m "ss"))))
    (is (= "sub" (:scope (get-in m [:flows "sf"]))))
    (is (= "structure" (:scope (el m "sub"))))
    (is (= :event-sub-process (:type (el m "evsub"))))
    (is (false? (:interrupting? (el m "evs"))))
    (is (= :transaction (:type (el m "tx"))))
    (let [c (:call (el m "call"))]
      (is (= [:el/lit "other"] (:called-element c)))
      (is (= "version" (:binding c)))
      (is (= [{:source "a" :target "b"} {:all? true}] (:in c)))
      (is (= [:el/raw :juel "${bk}"] (:business-key c)))
      (is (= [{:source-expression [:el/raw :juel "${x}"] :target "y"}] (:out c))))
    (let [mi (:multi-instance (el m "mi"))]
      (is (true? (:sequential? mi)))
      (is (= [:el/lit "items"] (:collection mi)))
      (is (true? (:async-before? mi))))
    (is (= [:el/lit "3"] (get-in (el m "mip") [:multi-instance :cardinality])))
    (is (true? (:instantiate? (el m "ebg"))))
    (is (= #{:parallel-gateway :inclusive-gateway :event-based-gateway}
           (set (map #(:type (el m %)) ["par" "inc" "ebg"]))))))

(deftest unsupported-recorded-not-thrown
  (let [m (m1 "unsupported.bpmn")
        by (group-by :kind (:unsupported m))]
    (is (= #{:non-feel-script :complex-gateway :cmmn-call :zeebe-extension :ad-hoc-sub-process}
           (kinds m)))
    (is (= 3 (count (:non-feel-script by))) "script task, flow, mapping")
    (is (= #{"groovy" "f"} (set (keep :id (:non-feel-script by)))))
    (is (= "cx" (:id (first (:complex-gateway by)))))
    (is (= "cmmn" (:id (first (:cmmn-call by)))))
    (is (= "z" (:id (first (:zeebe-extension by)))))
    (is (every? :loc (:unsupported m)))
    (is (contains? (:elements m) "cx") "still modelled")))

(deftest multiple-processes
  (let [ms (load-models "multi-process.bpmn")]
    (is (= ["p1" "p2"] (map :model/key ms)))
    (is (= [true false] (map :model/executable? ms)))))

(deftest rejects
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not BPMN"
                        (p/parse (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models/not-bpmn.xml"))))))
  (doseq [n ["xxe.xml" "billion-laughs.xml" "external-dtd.xml" "parameter-entity.xml"]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (p/parse (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models/hostile" n))))))))

(deftest schema-rejects-bad-model
  (is (some? (model/explain {:model/key "x" :model/executable? true :elements {"a" {:id "a" :type :bogus}}
                             :flows {} :unsupported []}))))

(deftest multi-instance-sub-process
  (let [m (m1 "phase1-defects.bpmn")
        mi (get-in m [:elements "sub" :multi-instance])]
    (is (nil? (model/explain m)))
    (is (true? (:sequential? mi)))
    (is (= [:el/raw :juel "${items}"] (:collection mi)))
    (is (= "item" (:element-variable mi)))
    (is (not-any? #(= :unknown-element (:kind %)) (:unsupported m)))))

(deftest noop-and-real-scripts
  (let [m (m1 "phase1-defects.bpmn")
        flagged (set (map :id (filter #(= :non-feel-script (:kind %)) (:unsupported m))))]
    (is (true? (get-in m [:elements "noop" :impl :noop?])))
    (is (true? (get-in m [:elements "blank" :impl :noop?])))
    (is (nil? (get-in m [:elements "real" :impl :noop?])))
    (is (= #{"real"} flagged))))

(deftest diagram-interchange
  (let [xml (str "<definitions xmlns='http://www.omg.org/spec/BPMN/20100524/MODEL'"
                 " xmlns:di='http://www.omg.org/spec/DD/20100524/DI'"
                 " xmlns:dc='http://www.omg.org/spec/DD/20100524/DC'"
                 " xmlns:bpmndi='http://www.omg.org/spec/BPMN/20100524/DI' targetNamespace='t'>"
                 "<process id='p' isExecutable='true'><startEvent id='s'/><endEvent id='e'/>"
                 "<sequenceFlow id='f' sourceRef='s' targetRef='e'/></process>"
                 "<bpmndi:BPMNDiagram><bpmndi:BPMNPlane bpmnElement='p'>"
                 "<bpmndi:BPMNShape bpmnElement='s'><dc:Bounds x='1' y='2' width='3' height='4'/>"
                 "</bpmndi:BPMNShape>"
                 "<bpmndi:BPMNEdge bpmnElement='f'><di:waypoint x='4' y='4'/><di:waypoint x='9' y='4'/>"
                 "</bpmndi:BPMNEdge></bpmndi:BPMNPlane></bpmndi:BPMNDiagram></definitions>")
        m (first (p/parse (.getBytes xml "UTF-8")))
        layout (:model/layout m)]
    (is (nil? (model/explain m)))
    (is (= ["s"] (keys (:shapes layout))))
    (is (= [1.0 2.0 3.0 4.0]
           (map #(double (get-in layout [:shapes "s" :bounds %])) [:x :y :width :height])))
    (is (= 2 (count (get-in layout [:edges "f" :waypoints]))))
    (is (not (contains? (m1 "simple.bpmn") :model/layout)))))
