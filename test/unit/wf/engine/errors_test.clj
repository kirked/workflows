;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.errors-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :as s]
            [wf.engine.driver :as d]
            [wf.schema.command :as cmd]))

(defn- tok
  [drv id]
  (first (d/waiting drv id)))
(defn- thrown-type
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
(defn- reasons
  [drv]
  (into {} (map (juxt #(get-in % [:data :process-step]) #(get-in % [:data :reason])))
        (filter #(= :step/cancelled (:type %)) (d/events drv))))
(defn- throw!
  [drv id code & [opts]]
  (d/bpmn-error! drv (tok drv id) code opts)
  (s/check! drv))

(deftest command-is-valid
  (is (cmd/valid? {:type :step/bpmn-error :step-id (random-uuid) :error-code "X"
                   :error-message "m" :variables {"a" {:type :integer :value 1}}})))

(deftest error-boundary-on-task
  (testing "code match wins over catch-all; code, message and thrown variables are stored"
    (let [drv (s/start "err-task")]
      (is (= ["ball" "bspecific" "svc"] (d/steps-at drv)))
      (throw! drv "svc" "PAYMENT_FAILED" {:message "no funds" :variables {"why" "limit"}})
      (is (= ["handled"] (d/steps-at drv)))
      (is (= {"code" "PAYMENT_FAILED" "msg" "no funds" "why" "limit"} (d/variables drv)))
      (is (= {"svc" :error "ball" :error} (select-keys (reasons drv) ["svc" "ball"])))
      (is (= 1 (count (filter #(= :job/completed (:type %)) (d/events drv))))
          "the reported job is consumed")
      (s/finish-at drv "handled")
      (is (s/ended? drv))))
  (testing "other codes, and a blank code, reach the catch-all"
    (doseq [code ["OTHER" nil]]
      (let [drv (s/start "err-task")]
        (throw! drv "svc" code)
        (is (= ["handledAny"] (d/steps-at drv)))
        (is (= code (get (d/variables drv) "anyCode")))
        (s/finish-at drv "handledAny")
        (is (s/ended? drv)))))
  (testing "normal completion disarms the boundaries"
    (let [drv (s/start "err-task")]
      (s/finish-at drv "svc")
      (is (= ["next"] (d/steps-at drv)))
      (s/finish-at drv "next")
      (is (s/ended? drv)))))

(deftest propagation-through-scopes
  (testing "caught by the nearest enclosing boundary; siblings in that scope survive"
    (let [drv (s/start "err-nested")]
      (is (= ["binner" "bouter" "inner" "outer" "sibling" "work"] (d/steps-at drv)))
      (throw! drv "work" "A")
      (is (= ["bouter" "innerHandled" "outer" "sibling"] (d/steps-at drv)))
      (is (= :error (get (reasons drv) "inner")))
      (s/finish-at drv "sibling")
      (s/finish-at drv "innerHandled")
      (is (= ["after"] (d/steps-at drv)))
      (s/finish-at drv "after")
      (is (s/ended? drv))))
  (testing "no match in the inner scope: caught by the outer one, which cancels everything in it"
    (let [drv (s/start "err-nested")]
      (throw! drv "work" "B")
      (is (= ["outerHandled"] (d/steps-at drv)))
      (is (= :error (get (reasons drv) "work")))
      (is (= :error (get (reasons drv) "sibling")))
      (is (= :error (get (reasons drv) "outer")))
      (is (= "B" (get (d/variables drv) "code")))
      (s/finish-at drv "outerHandled")
      (is (s/ended? drv))))
  (testing "no match anywhere: the thrower's path ends and the enclosing scope carries on"
    (let [drv (s/start "err-nested")]
      (throw! drv "work" "C")
      (is (= ["bouter" "outer" "sibling"] (d/steps-at drv)) "inner completed as its last path ended")
      (s/finish-at drv "sibling")
      (is (= ["after"] (d/steps-at drv)))
      (s/finish-at drv "after")
      (is (s/ended? drv)))))

(deftest error-end-event
  (testing "caught by the boundary of the enclosing subprocess, siblings cancelled"
    (let [drv (s/start "err-end")]
      (s/finish-at drv "decide")
      (is (= ["recover"] (d/steps-at drv)))
      (is (= :error (get (reasons drv) "slow")))
      (is (= "BOOM" (get (d/variables drv) "code")))
      (s/finish-at drv "recover")
      (is (s/ended? drv))))
  (testing "no throw, no catch"
    (let [drv (s/start "err-end")]
      (s/finish-at drv "slow")
      (is (= ["berr" "decide" "sp"] (d/steps-at drv))))))

(deftest uncaught
  (let [drv (s/start "err-uncaught")]
    (is (= ["bwrong" "other" "svc"] (d/steps-at drv)))
    (throw! drv "svc" "X")
    (is (= :active (s/status drv)))
    (is (= ["other"] (d/steps-at drv)) "task path ended, no flow taken, no incident")
    (is (not-any? #(= :incident/raised (:type %)) (d/events drv)))
    (is (= :canceled (get (reasons drv) "bwrong")))
    (testing "an uncaught error end event at the top level ends like a none end event"
      (s/finish-at drv "other")
      (is (s/ended? drv))
      (is (= ["start" "fork" "svc" "other" "bwrong" "eerr"] (d/path drv))))))

(deftest not-throwable
  (let [drv (s/start "err-nested")]
    (is (= :engine/not-completable (thrown-type #(d/bpmn-error! drv (tok drv "inner") "A"))))
    (is (= :engine/not-completable (thrown-type #(d/bpmn-error! drv (tok drv "binner") "A"))))
    (is (= :engine/no-such-step (thrown-type #(d/bpmn-error! drv (random-uuid) "A"))))
    (s/check! drv)))

(deftest escalation
  (testing "non-interrupting boundary: thrower continues, boundary stays armed"
    (let [drv (s/start "escalation")]
      (is (= ["bnon" "continue" "escalated" "sp"] (d/steps-at drv)))
      (is (= "ESC1" (get (d/variables drv) "ecode")))
      (s/finish-at drv "continue")
      (is (= ["after" "escalated"] (d/steps-at drv)))
      (s/finish-at drv "after")
      (s/finish-at drv "escalated")
      (is (s/ended? drv))))
  (testing "interrupting boundary on an escalation end event"
    (let [drv (s/start "escalation-int")]
      (s/finish-at drv "work")
      (is (= ["escalated"] (d/steps-at drv)))
      (s/finish-at drv "escalated")
      (is (s/ended? drv)))))

(deftest event-subprocess-does-not-block-start
  (let [drv (d/driver (s/load-model "event-subprocess"))]
    (d/start! drv)
    (is (= ["t"] (d/steps-at drv)))))

(deftest technical-failure
  (let [drv (s/start "err-task")
        job (get-in (first (filter #(= :job/created (:type %)) (d/events drv))) [:data :job-id])]
    (d/fail! drv (tok drv "svc") {:message "timeout" :retries 2 :retry-timeout-ms 1000})
    (s/check! drv)
    (is (= {:retries 2 :job-id job :message "timeout"}
           (select-keys (:data (last (d/events drv))) [:retries :job-id :message])))
    (is (not-any? #(= :incident/raised (:type %)) (d/events drv)))
    (d/fail! drv (tok drv "svc") {:message "dead"})
    (s/check! drv)
    (let [inc (last (d/events drv))]
      (is (= :incident/raised (:type inc)))
      (is (= {:kind :failed-external-task :job-id job :message "dead"}
             (select-keys (:data inc) [:kind :job-id :message]))))
    (is (= ["ball" "bspecific" "svc"] (d/steps-at drv)) "the token stays")
    (testing "a business error can still be thrown afterwards"
      (throw! drv "svc" "PAYMENT_FAILED")
      (is (= ["handled"] (d/steps-at drv))))))
