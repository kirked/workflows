;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.history-log-test
  (:require [clojure.test :refer [deftest is]]
            [wf.history.log :as log])
  (:import (java.time Instant)))

(def ^:private run (random-uuid))
(def ^:private step (random-uuid))
(def ^:private job (random-uuid))

(defn- ev
  [n type data]
  {:event-id n :type type :data data :at (Instant/ofEpochSecond n) :op-id (random-uuid)})

(def ^:private ctx {:run-id run :root-id run :definition-id (random-uuid)})

(deftest job-log-follows-the-job
  (let [es [(ev 1 :step/started {:step-id step :process-step "t" :scope run})
            (ev 2 :job/created {:job-id job :step-id step})
            (ev 3 :job/failed {:job-id job :message "boom"})
            (ev 4 :job/completed {:job-id job})
            (ev 5 :step/completed {:step-id step})]
        jobs (filter #(= :job (:log %)) (log/entries ctx es))]
    (is (= [true false false] ((juxt :creationLog :failureLog :successLog) (first jobs))))
    (is (= 3 (count jobs)))
    (is (true? (:failureLog (second jobs))))
    (is (true? (:successLog (last jobs))))))

(deftest cancelled-open-job-is-deleted
  (let [es [(ev 1 :step/started {:step-id step :process-step "t" :scope run})
            (ev 2 :job/created {:job-id job :step-id step})
            (ev 3 :step/cancelled {:step-id step})]
        jobs (filter #(= :job (:log %)) (log/entries ctx es))]
    (is (true? (:deletionLog (last jobs))))))
