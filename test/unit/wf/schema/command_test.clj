;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.command-test
  (:require [clojure.test :refer [deftest is]]
            [malli.core :as m]
            [malli.generator :as mg]
            [wf.el :as el]
            [wf.id :as id]
            [wf.schema.command :as c]
            [wf.schema.event :as e])
  (:import (java.time Instant)))

(deftest commands
  (is (= 36 (count c/types)))
  (let [step (id/uuid7)]
    (doseq [x [{:type :run/start :definition-id (id/uuid7)
                :variables {"a" {:type :long :value 1}}}
               {:type :step/complete :step-id step}
               {:type :step/bpmn-error :step-id step :error-code "E1"}
               {:type :step/fail :step-id step :message "boom" :retries 2}
               {:type :message/correlate :name "m" :correlation-key "k"}
               {:type :signal/deliver :name "s"}
               {:type :timer/fire :job-id (id/uuid7)}
               {:type :variables/set :variables {}}
               {:type :conditions/evaluate}
               {:type :task/claim :task-id (id/uuid7) :user-id "u"}
               {:type :task/complete :task-id (id/uuid7)}
               {:type :run/suspend} {:type :run/activate} {:type :run/cancel}
               {:type :incident/resolve :incident-id step}
               {:type :incident/annotate :incident-id step :annotation nil}
               {:type :incident/resolve :incident-id step}
               {:type :incident/annotate :incident-id step :annotation nil}
               {:type :run/modify :instructions [{:kind :cancel :step-id step}]}
               {:type :run/migrate :target-definition-id (id/uuid7) :mapping {"a" "b"}}]]
      (is (c/valid? x) (pr-str (c/explain x))))
    (is (not (c/valid? {:type :step/complete})))
    (is (not (c/valid? {:type :bogus})))))

(deftest invoke-and-result
  (let [bean {:kind :bean :bean "pricing" :method "discount" :args [1 "x"]}
        ev (e/decided :run/ended {:status :completed})]
    (is (c/invoke-validator bean))
    (is (c/invoke-validator {:kind :handler :step-id (id/uuid7) :name "h"}))
    (is (c/invoke-validator {:kind :connector :step-id (id/uuid7) :id "http"}))
    (is (c/result-validator {:events [ev] :invoke nil}))
    (is (c/result-validator {:events [] :invoke bean}))
    (is (not (c/result-validator {:events []})))))

(deftest ctx-matches-el
  (let [ctx {:now (Instant/now) :new-id id/uuid7 :vars {"n" 2}
             :beans {"pricing" {"discount" nil}}
             :invoked {["pricing" "discount" [1 "x"]] 5}}]
    (is (c/ctx-validator ctx) (pr-str (c/explain-ctx ctx)))
    (is (= {:value 5} (el/run "${pricing.discount(1, 'x')}" ctx)))
    (let [req (:invoke (el/run "${pricing.discount(1, 'x')}" (dissoc ctx :invoked)))]
      (is (c/invoke-validator (assoc req :kind :bean))))
    (is (not (c/ctx-validator (dissoc ctx :now))))))

(deftest generated-valid
  (doseq [x (mg/sample (c/generator) {:size 60 :seed 5})]
    (is (c/valid? x) (pr-str (c/explain x))))
  (doseq [x (mg/sample (m/schema c/Result) {:size 20 :seed 6})]
    (is (c/result-validator x))))
