;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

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
    (is (= (let [p {:definition-id id :suspended true}]
             [[:set-definition-suspended p]
              [:set-definition-job-definitions-suspended p]
              [:set-start-jobs-suspended p]])
           (row/project-event {} {:type :definition/suspension-set :version 1 :stream/id id
                                  :data {:suspended true}})))))
