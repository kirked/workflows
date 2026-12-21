;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.bpmn.validate-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.bpmn.validate :as v]
            [wf.feel :as feel]
            [wf.lang :as lang]))

(defn- run
  [dir n]
  (v/validate-source (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models" dir n)))))

(defn- codes
  [r k]
  (set (map (juxt :code :id) (k r))))
(defn- has?
  [r k code id]
  (contains? (codes r k) [code id]))

(deftest valid-fixtures
  (doseq [n ["simple.bpmn" "activiti-ns.bpmn" "tasks.bpmn"]]
    (testing n (is (empty? (:errors (run "" n)))))))

(deftest findings-carry-id-line-code-message
  (let [r (run "invalid" "dangling-flows.bpmn")
        f (first (filter #(= "f1" (:id %)) (:errors r)))]
    (is (= :flow/dangling-target (:code f)))
    (is (= 8 (first (:loc f))))
    (is (str/includes? (:message f) "ghost"))
    (is (= "p" (:process f)))))

(deftest flows
  (let [r (run "invalid" "dangling-flows.bpmn")]
    (is (has? r :errors :flow/dangling-target "f1"))
    (is (has? r :errors :flow/dangling-source "f2"))
    (is (has? r :errors :flow/crosses-scope "f3"))
    (is (has? r :errors :flow/invalid-default "t"))
    (is (not-any? #(= "f4" (:id %)) (:errors r)))))

(deftest scopes
  (let [r (run "invalid" "no-start-end.bpmn")]
    (is (has? r :errors :scope/multiple-none-start "p"))
    (is (has? r :errors :scope/no-start-event "sub"))
    (is (has? r :errors :scope/event-subprocess-start "es"))
    (is (has? r :warnings :scope/no-end-event "p"))))

(deftest gateways
  (let [r (run "invalid" "gateways.bpmn")]
    (is (has? r :errors :gateway/invalid-event-target "par"))
    (is (has? r :errors :gateway/invalid-event-target "t3"))
    (is (has? r :errors :flow/invalid-default "qx"))
    (is (has? r :warnings :gateway/missing-condition "fn"))
    (is (has? r :warnings :gateway/ignored-condition "fp"))
    (is (not (has? r :warnings :gateway/missing-condition "fd")))))

(deftest events
  (let [r (run "invalid" "bad-events.bpmn")]
    (doseq [[code id] [[:event/invalid-definition "serr"]
                       [:event/message-ref "smsg"]
                       [:event/no-definition "none"]
                       [:event/timer-incomplete "timer"]
                       [:event/signal-ref "sig"]
                       [:event/condition-missing "cond"]
                       [:event/invalid-definition "term"]
                       [:event/link-unmatched "lthrow"]
                       [:event/compensation-activity "comp"]
                       [:event/error-ref "eerr"]
                       [:event/escalation-ref "eesc"]
                       [:event/cancel-scope "ecancel"]]]
      (is (has? r :errors code id) (str code " " id)))
    (is (not-any? #(= "s" (:id %)) (:errors r)))))

(deftest boundary-events
  (let [r (run "invalid" "bad-boundary.bpmn")]
    (is (has? r :errors :boundary/missing-host "missing"))
    (is (has? r :errors :boundary/not-activity "ongw"))
    (is (has? r :errors :event/cancel-scope "cancel"))
    (is (has? r :errors :event/no-definition "nodef"))
    (is (has? r :errors :boundary/incoming "inc"))
    (is (has? r :warnings :boundary/non-interrupting-ignored "nonint"))))

(deftest tasks
  (let [r (run "invalid" "bad-tasks.bpmn")]
    (is (has? r :errors :task/no-implementation "noimpl"))
    (is (has? r :errors :task/no-implementation "nosend"))
    (is (has? r :errors :call/no-called-element "nocall"))
    (is (has? r :errors :event/message-ref "rcv"))))

(deftest unsupported-constructs-are-named
  (let [r (run "" "unsupported.bpmn")
        by (group-by :code (:errors r))]
    (is (= #{"groovy" "f" nil} (set (map :id (by :unsupported/non-feel-script)))))
    (is (has? r :errors :unsupported/complex-gateway "cx"))
    (is (has? r :errors :unsupported/cmmn-call "cmmn"))
    (is (has? r :errors :unsupported/zeebe-extension "z"))
    (is (has? r :errors :unsupported/ad-hoc-sub-process "adhoc"))
    (is (some #(str/includes? (:message %) "groovy") (by :unsupported/non-feel-script)))
    (is (every? :loc (:errors r)))))

(deftest expressions
  (let [r (run "invalid" "bad-expressions.bpmn")
        io (filter #(= "io" (:id %)) (:errors r))]
    (is (has? r :errors :expr/juel-parse "badjuel"))
    (is (has? r :errors :expr/juel-unknown-function "badfn"))
    (is (has? r :errors :expr/juel-parse "cj"))
    (is (has? r :errors :expr/feel-parse "feelbad"))
    (is (has? r :errors :expr/feel-leading-equals "cf"))
    (is (has? r :errors :script/empty "noscript"))
    (testing "mapping scripts: parse error, leading =, java call; valid one passes"
      (is (= #{:expr/feel-parse :expr/feel-leading-equals :expr/feel-external-function}
             (set (map :code io)))))
    (testing "unknown bean method arities are not errors here"
      (is (not-any? #(= "okbean" (:id %)) (concat (:errors r) (:warnings r)))))
    (is (not-any? #(#{"feelok"} (:id %)) (:errors r)))))

(deftest non-executable-process-is-ignored
  (let [r (run "" "multi-process.bpmn")]
    (is (empty? (:errors r)))
    (is (has? r :warnings :model/not-executable "p2"))))

(deftest never-throws
  (testing "hostile or malformed input becomes an error finding"
    (doseq [n ["xxe.xml" "billion-laughs.xml" "external-dtd.xml"]]
      (let [r (run "hostile" n)]
        (is (= [:xml/rejected] (mapv :code (:errors r)))))))
  (testing "not BPMN"
    (is (= [:xml/rejected] (mapv :code (:errors (run "" "not-bpmn.xml"))))))
  (testing "garbage model"
    (is (= [:validate/internal] (mapv :code (v/findings {:model/key "x" :model/executable? true
                                                         :elements 5}))))))

(deftest qualified-calls-are-rejected
  (let [call lang/external-java-call
        parse (fn [s] (:ok (feel/parse-expression s)))]
    (doseq [s ["java.lang.Math.abs(-1)" "acme.util.Foo.bar(1)" "Foo.bar(1)"]]
      (is (some? (call (parse s))) s))
    (doseq [s ["abs(-1)" "date and time(\"2026-01-01T00:00:00\")" "x.y + 1"]]
      (is (nil? (call (parse s))) s))))

(deftest phase1-defects
  (let [r (run "" "phase1-defects.bpmn")]
    (testing "multi-instance sub-process and no-op scripts"
      (is (not-any? #(= :unsupported/unknown-element (:code %)) (:errors r)))
      (is (has? r :warnings :script/noop "noop"))
      (is (has? r :warnings :script/noop "blank"))
      (is (has? r :errors :unsupported/non-feel-script "real"))
      (is (not (has? r :errors :unsupported/non-feel-script "noop"))))
    (testing "exclusive gateway with all-bare flows is an error; one bare flow is a warning"
      (is (has? r :errors :gateway/no-conditions "g2"))
      (is (not-any? #(= :gateway/missing-condition (:code %)) (filter #(= "bare2" (:process %)) (:warnings r))))
      (is (has? r :warnings :gateway/missing-condition "c2"))
      (is (not (has? r :errors :gateway/no-conditions "g4"))))))

(deftest call-activities
  (let [r (v/validate-source
           (.getBytes (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                           " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
                           "<process id=\"p\" isExecutable=\"true\">"
                           "<callActivity id=\"none\"/>"
                           "<callActivity id=\"version\" calledElement=\"c\" camunda:calledElementBinding=\"version\"/>"
                           "<callActivity id=\"case\" camunda:caseRef=\"c\"/>"
                           "</process></definitions>")))]
    (is (has? r :errors :call/no-called-element "none"))
    (is (has? r :errors :call/binding "version"))
    (is (has? r :errors :call/unsupported "case"))))

(defn- process-codes
  [body]
  (codes (v/validate-source
          (.getBytes (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                          " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
                          "<process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))
         :errors))

(deftest boundary-on-compensation-handler
  (is (contains? (process-codes (str "<startEvent id=\"s\"/><userTask id=\"u\" isForCompensation=\"true\"/>"
                                     "<boundaryEvent id=\"b\" attachedToRef=\"u\"><timerEventDefinition>"
                                     "<timeDuration>PT1H</timeDuration></timerEventDefinition></boundaryEvent>"))
                 [:boundary/compensation-host "b"])))

(deftest none-and-timer-start
  (is (contains? (process-codes (str "<startEvent id=\"s\"/><startEvent id=\"t\"><timerEventDefinition>"
                                     "<timeDuration>PT1H</timeDuration></timerEventDefinition></startEvent>"))
                 [:scope/multiple-none-start "p"])))
