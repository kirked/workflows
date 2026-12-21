;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.engine.delivery-target-test
  "The :step-id of :message/correlate and :signal/deliver picks the token."
  (:require [clojure.test :refer [deftest is]]
            [unit.wf.engine.support :as s]
            [wf.engine.driver :as d]))

(deftest correlate-one-of-two
  (let [drv (s/start "msg-two")
        [b] (d/waiting drv "b")]
    (d/execute! drv {:type :message/correlate :name "wfx-two" :step-id b})
    (s/check! drv)
    (is (empty? (d/waiting drv "b")))
    (is (= 1 (count (d/waiting drv "a"))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (d/execute! drv {:type :message/correlate :name "wfx-two" :step-id b})))))

(deftest signal-one-step-only
  (let [drv (s/start "sig-catch")]
    (d/execute! drv {:type :signal/deliver :name "wfx-sig" :step-id (random-uuid)})
    (is (= 1 (count (d/waiting drv "wait"))))
    (d/execute! drv {:type :signal/deliver :name "wfx-sig" :step-id (first (d/waiting drv "wait"))})
    (is (empty? (d/waiting drv "wait")))))
