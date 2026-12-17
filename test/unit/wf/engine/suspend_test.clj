(ns wf.engine.suspend-test
  (:require [clojure.test :refer [deftest is]]
            [unit.wf.engine.support :as s]
            [wf.engine.driver :as d]
            [wf.projection.row :as row]))

(deftest suspend-and-activate
  (let [drv (s/start "msg-two")
        [b] (d/waiting drv "b")]
    (d/execute! drv {:type :run/suspend})
    (s/check! drv)
    (is (= :suspended (s/status drv)))
    (d/execute! drv {:type :run/suspend})
    (is (= 1 (count (filter #{:run/suspension-set} (s/types drv)))))
    (is (= :engine/suspended
           (try (d/execute! drv {:type :message/correlate :name "wfx-two" :step-id b}) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (d/execute! drv {:type :run/activate})
    (s/check! drv)
    (is (= :active (s/status drv)))))

(deftest suspension-is-projected
  (let [id (random-uuid)]
    (is (= [[:set-definition-suspended {:definition-id id :suspended true}]]
           (row/project-event {} {:type :definition/suspension-set :version 1 :stream/id id
                                  :data {:suspended true}})))))
