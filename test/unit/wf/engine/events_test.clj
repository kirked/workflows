;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.events-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :as s]
            [wf.engine.driver :as d])
  (:import (java.time Instant)))

(defn- i
  [x]
  (Instant/parse x))
(defn- tok
  [drv id]
  (first (d/waiting drv id)))
(defn- job
  [drv id]
  (:job-id (first (d/timer-jobs drv id))))
(defn- thrown-type
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
(defn- no-waits?
  [drv]
  (= {:subscriptions {} :jobs {}} (d/open-waits drv)))
(defn- cancelled
  [drv]
  (into {} (map (juxt #(get-in % [:data :process-step]) #(get-in % [:data :reason])))
        (filter #(= :step/cancelled (:type %)) (d/events drv))))

(deftest catch-with-expressions
  (let [drv (s/start "catch-expr" {"orderId" "A1" "deadline" "2026-01-02T00:00:00Z" "delay" "PT2H"})
        sub (get-in (first (filter #(= :subscription/opened (:type %)) (d/events drv))) [:data])]
    (is (= "pay-A1" (:name sub)))
    (is (= :message (s/wait-kind drv "msg")))
    (testing "wrong name fails, nothing changes"
      (is (= :engine/no-such-subscription (thrown-type #(d/correlate! drv "pay-B2"))))
      (is (= :message (s/wait-kind drv "msg"))))
    (d/correlate! drv "pay-A1" {:variables {"paid" true}})
    (s/check! drv)
    (is (true? (get (d/variables drv) "paid")))
    (is (= [(i "2026-01-02T00:00:00Z")] (map :due (d/timer-jobs drv "date"))) "date from expression")
    (d/fire-timer! drv (job drv "date"))
    (s/check! drv)
    (is (= [(i "2026-01-01T02:00:00Z")] (map :due (d/timer-jobs drv "dur"))) "duration from expression")
    (d/fire-timer! drv (job drv "dur"))
    (testing "signal name from expression; other names are a no-op"
      (is (= "go-A1" (get-in (last (filter #(= :subscription/opened (:type %)) (d/events drv))) [:data :name])))
      (d/signal! drv "go-B2")
      (is (= :signal (s/wait-kind drv "sig")))
      (d/signal! drv "go-A1")
      (s/check! drv))
    (is (s/ended? drv))
    (is (no-waits? drv))))

(deftest correlation-key
  (let [m (-> (s/load-model "catch-expr")
              (assoc-in [:elements "msg" :event :correlation-key] [:el/raw :juel "${orderId}"]))
        drv (s/start-model m {"orderId" "A1" "deadline" "2026-01-02T00:00:00Z" "delay" "PT2H"} nil)]
    (is (= "A1" (get-in (first (filter #(= :subscription/opened (:type %)) (d/events drv))) [:data :correlation-key])))
    (is (= :engine/no-such-subscription (thrown-type #(d/correlate! drv "pay-A1" {:correlation-key "other"}))))
    (d/correlate! drv "pay-A1" {:correlation-key "A1"})
    (s/check! drv)
    (is (= ["date"] (d/steps-at drv)))))

(deftest bad-timer-expression-is-an-incident
  (let [drv (s/start "catch-expr" {"orderId" "A1" "deadline" "whenever" "delay" "PT2H"})]
    (d/correlate! drv "pay-A1")
    (s/check! drv)
    (is (= :incident/raised (:type (last (d/events drv)))))
    (is (empty? (d/timer-jobs drv)))))

(deftest conditional-catch
  (testing "already true on arrival passes through"
    (is (s/ended? (s/start "cond-catch" {"go" true}))))
  (let [drv (s/start "cond-catch" {"go" false})]
    (is (= :conditional (s/wait-kind drv "cond")))
    (d/evaluate-conditions! drv)
    (is (= :conditional (s/wait-kind drv "cond")))
    (d/evaluate-conditions! drv {"go" true})
    (s/check! drv)
    (is (s/ended? drv))
    (is (no-waits? drv))))

(deftest event-based-gateway
  (let [start #(s/start "event-gateway")]
    (testing "all branches are open and the gateway token is only a holder"
      (let [drv (start)]
        (is (= ["cmsg" "csig" "ctimer" "gw"] (d/steps-at drv)))
        (is (= 2 (count (:subscriptions (d/open-waits drv)))))
        (is (= 1 (count (d/timer-jobs drv))))
        (is (= :engine/not-completable (thrown-type #(d/complete! drv (tok drv "cmsg")))))
        (is (= :engine/not-completable (thrown-type #(d/complete! drv (tok drv "gw")))))))
    (testing "message wins"
      (let [drv (start)]
        (d/correlate! drv "reply")
        (s/check! drv)
        (is (= ["gotmsg"] (d/steps-at drv)))
        (is (= {"csig" :interrupted "ctimer" :interrupted} (cancelled drv)))
        (is (no-waits? drv))
        (s/finish-at drv "gotmsg")
        (is (s/ended? drv))))
    (testing "timer wins"
      (let [drv (start)]
        (d/advance! drv 3600000)
        (d/fire-timer! drv (job drv "ctimer"))
        (s/check! drv)
        (is (= ["timedout"] (d/steps-at drv)))
        (is (no-waits? drv))))
    (testing "signal wins; the message is then unknown"
      (let [drv (start)]
        (d/signal! drv "stop")
        (s/check! drv)
        (is (= ["gotsig"] (d/steps-at drv)))
        (is (= :engine/no-such-subscription (thrown-type #(d/correlate! drv "reply"))))
        (is (no-waits? drv))))
    (testing "a stale timer job cannot fire"
      (let [drv (start) j (job drv "ctimer")]
        (d/correlate! drv "reply")
        (is (= :engine/no-such-step (thrown-type #(d/fire-timer! drv j))))))))

(deftest boundary-normal-completion-closes-boundaries
  (let [drv (s/start "boundary-task")]
    (is (= ["bc" "bm" "bs" "bt" "work"] (d/steps-at drv)))
    (is (= [:message :signal] (sort (map :kind (vals (:subscriptions (d/open-waits drv)))))))
    (is (= [(i "2026-01-01T00:10:00Z") (i "2026-01-01T01:00:00Z")] (map :due (d/timer-jobs drv))))
    (is (= :engine/not-completable (thrown-type #(d/complete! drv (tok drv "bt")))))
    (s/finish-at drv "work")
    (is (= ["done"] (d/steps-at drv)))
    (is (= {"bc" :canceled "bm" :canceled "bs" :canceled "bt" :canceled} (cancelled drv)))
    (is (no-waits? drv))
    (s/finish-at drv "done")
    (is (s/ended? drv))))

(deftest boundary-interrupting
  (testing "timer"
    (let [drv (s/start "boundary-task")]
      (d/advance! drv 3600000)
      (d/fire-timer! drv (job drv "bt"))
      (s/check! drv)
      (is (= ["late"] (d/steps-at drv)))
      (is (= {"work" :interrupted "bc" :interrupted "bm" :interrupted "bs" :interrupted} (cancelled drv)))
      (is (no-waits? drv))
      (s/finish-at drv "late")
      (is (s/ended? drv))))
  (testing "signal"
    (let [drv (s/start "boundary-task")]
      (d/signal! drv "abort")
      (s/check! drv)
      (is (= ["aborted"] (d/steps-at drv)))
      (is (no-waits? drv))))
  (testing "after a non-interrupting one fired, its branch survives"
    (let [drv (s/start "boundary-task")]
      (d/correlate! drv "ping")
      (d/signal! drv "abort")
      (s/check! drv)
      (is (= ["aborted" "notify"] (d/steps-at drv)))
      (s/finish-at drv "aborted")
      (s/finish-at drv "notify")
      (is (s/ended? drv))
      (is (no-waits? drv)))))

(deftest boundary-non-interrupting
  (testing "message keeps its subscription and may fire again"
    (let [drv (s/start "boundary-task")
          before (:subscriptions (d/open-waits drv))]
      (d/correlate! drv "ping" {:variables {"n" 1}})
      (d/correlate! drv "ping")
      (s/check! drv)
      (is (= ["bc" "bm" "bs" "bt" "notify" "notify" "work"] (d/steps-at drv)))
      (is (= before (:subscriptions (d/open-waits drv))) "no new subscription")
      (testing "ending the attached step ends the rest"
        (s/finish-at drv "work")
        (is (= ["done" "notify" "notify"] (d/steps-at drv)))
        (is (no-waits? drv)))))
  (testing "cycle timer re-arms from the remainder, R3 fires three times"
    (let [drv (s/start "boundary-task")]
      (let [jc (:data (first (filter #(= "R2/PT10M" (get-in % [:data :repeat])) (d/events drv))))]
        (is (some? jc) "remainder is in :repeat")
        (is (nil? (:topic jc))))
      (dotimes [n 3]
        (is (= (i (str "2026-01-01T00:" (+ 10 (* 10 n)) ":00Z")) (:due (first (d/timer-jobs drv "bc")))) (str n))
        (d/advance! drv 600000)
        (d/fire-timer! drv (job drv "bc"))
        (s/check! drv))
      (is (= 3 (count (d/waiting drv "remind"))))
      (is (empty? (d/waiting drv "bc")) "exhausted cycle retires the boundary token")
      (is (= ["bm" "bs" "bt" "remind" "remind" "remind" "work"] (d/steps-at drv)))
      (testing "the other boundaries and the task are intact; interrupting closes all"
        (d/signal! drv "abort")
        (is (= ["aborted" "remind" "remind" "remind"] (d/steps-at drv)))
        (is (no-waits? drv))))))

(deftest boundary-on-subprocess
  (testing "interrupting message cancels the subprocess content and its subscriptions"
    (let [drv (s/start "boundary-sub")]
      (is (= ["bc" "bm" "inner" "isig" "sp"] (d/steps-at drv)))
      (is (= 3 (count (:subscriptions (d/open-waits drv)))))
      (d/correlate! drv "cancel")
      (s/check! drv)
      (is (= ["cleanup"] (d/steps-at drv)))
      (is (no-waits? drv))
      (is (= #{"sp" "inner" "isig" "bc"} (set (keys (cancelled drv)))))))
  (testing "non-interrupting conditional spawns and stays"
    (let [drv (s/start "boundary-sub" {"alert" false})]
      (d/evaluate-conditions! drv)
      (is (= ["bc" "bm" "inner" "isig" "sp"] (d/steps-at drv)))
      (d/evaluate-conditions! drv {"alert" true})
      (s/check! drv)
      (is (= ["alerted" "bc" "bm" "inner" "isig" "sp"] (d/steps-at drv)))))
  (testing "normal completion closes the boundaries of the subprocess"
    (let [drv (s/start "boundary-sub" {"alert" false})]
      (s/finish-at drv "inner")
      (is (= ["bc" "bm" "isig" "sp"] (d/steps-at drv)))
      (d/signal! drv "inner-go")
      (s/check! drv)
      (is (= ["after"] (d/steps-at drv)))
      (is (no-waits? drv))
      (s/finish-at drv "after")
      (is (s/ended? drv)))))

(deftest boundary-on-call-activity-placeholder
  (let [drv (s/start "boundary-call")]
    (is (= ["bt" "call"] (d/steps-at drv)))
    (d/advance! drv 1800000)
    (d/fire-timer! drv (job drv "bt"))
    (s/check! drv)
    (is (= ["timeout"] (d/steps-at drv)))
    (is (= {"call" :interrupted} (cancelled drv)))
    (is (no-waits? drv))))

(deftest cancel-closes-everything
  (doseq [m ["boundary-task" "boundary-sub" "event-gateway" "catch-expr"]]
    (let [drv (s/start m {"orderId" "A1" "deadline" "2026-01-02T00:00:00Z" "delay" "PT2H" "alert" false})]
      (d/execute! drv {:type :run/cancel})
      (s/check! drv)
      (is (= :canceled (s/status drv)) m)
      (is (no-waits? drv) m))))

(defn- random-run
  [model seed]
  (let [rnd (java.util.Random. seed)
        pick (fn [xs] (nth xs (.nextInt rnd (count xs))))
        drv (d/driver model)]
    (d/start! drv {"alert" false})
    (loop [n 0]
      (when (and (< n 25) (= :active (s/status drv)))
        (let [jobs (d/timer-jobs drv)
              users (->> (d/state drv) :tokens
                         (filter (fn [[_ t]] (= :user-task (get-in t [:waiting :kind]))))
                         (map key))]
          (case (.nextInt rnd 6)
            0 (when (seq users) (d/complete! drv (pick users)))
            1 (try (d/correlate! drv (pick ["ping" "cancel"])) (catch clojure.lang.ExceptionInfo _))
            2 (d/signal! drv (pick ["abort" "inner-go" "stop"]))
            3 (when (seq jobs) (d/fire-timer! drv (:job-id (pick jobs))))
            4 (d/advance! drv 300000)
            5 (d/evaluate-conditions! drv {"alert" (.nextBoolean rnd)}))
          (s/check! drv)
          (recur (inc n)))))
    (when (= :active (s/status drv)) (d/execute! drv {:type :run/cancel}))
    (s/check! drv)
    drv))

(deftest random-command-sequences
  (doseq [m ["boundary-task" "boundary-sub" "event-gateway"] seed (range 40)]
    (let [drv (random-run (s/load-model m) seed)]
      (is (no-waits? drv) (str m " seed " seed))
      (is (empty? (:tokens (d/state drv))) (str m " seed " seed)))))
