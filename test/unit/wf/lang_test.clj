;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.lang-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.bpmn.validate :as v]
            [wf.engine.driver :as d]
            [wf.engine.expr :as expr]
            [wf.lang :as lang]
            [wf.schema.config :as config]))

(defn- model
  [cond-lang]
  (v/validate-source
   (.getBytes
    (str "<definitions xmlns='http://www.omg.org/spec/BPMN/20100524/MODEL' targetNamespace='t'>"
         "<process id='p' isExecutable='true'><startEvent id='s'/>"
         "<userTask id='w'/><exclusiveGateway id='g' default='no'/><endEvent id='a'/><endEvent id='b'/>"
         "<sequenceFlow id='f0' sourceRef='s' targetRef='w'/>"
         "<sequenceFlow id='f1' sourceRef='w' targetRef='g'/>"
         "<sequenceFlow id='yes' sourceRef='g' targetRef='a'>"
         (if (= :feel cond-lang)
           "<conditionExpression language='feel'>x &gt; 1</conditionExpression>"
           "<conditionExpression>${x &gt; 1}</conditionExpression>")
         "</sequenceFlow><sequenceFlow id='no' sourceRef='g' targetRef='b'/></process></definitions>")
    "UTF-8")))

(defn- messages
  [src settings]
  (mapv :message (:errors (v/validate (:models (model src)) settings))))

(deftest deployment-rejects-disabled
  (is (empty? (messages :juel nil)))
  (is (empty? (messages :feel nil)))
  (let [[m] (messages :juel {:juel {:enabled false}})]
    (is (str/includes? m "language juel is disabled (setting :languages :juel :enabled) in yes")))
  (let [[m] (messages :feel {:feel {:contexts #{:mapping}}})]
    (is (str/includes? m "not allowed in context :condition (setting :languages :feel :contexts) in yes"))))

(deftest disabled-at-run-time-raises-incident
  (let [drv (d/driver (first (:models (model :juel))))]
    (d/start! drv {"x" 5})
    (reset! (:languages drv) {:juel {:enabled false}})
    (d/complete! drv (first (d/waiting drv "w")))
    (let [e (first (filter #(= :incident/raised (:type %)) (d/events drv)))]
      (is (str/includes? (get-in e [:data :message]) "language juel is disabled"))
      (is (= {:name "juel" :version "1"} (get-in e [:data :language]))))
    (d/assert-replay! drv)))

(deftest evaluations-record-language
  (doseq [l [:juel :feel]]
    (let [drv (d/driver (first (:models (model l))))]
      (d/start! drv {"x" 5})
      (d/complete! drv (first (d/waiting drv "w")))
      (is (= [(name l)] (keep #(get-in % [:data :language :name]) (d/events drv))))
      (d/assert-replay! drv))))

(deftest limits
  (let [run (fn [lang text limits & [vars]]
              (try (expr/evaluate [:el/raw lang text] {:vars (or vars {}) :languages {lang {:limits limits}}})
                   (catch clojure.lang.ExceptionInfo e (::expr/error (ex-data e)))))]
    (is (= 3 (run :feel "1 + 2" {})))
    (is (str/includes? (run :juel "${x}" {:max-result-size 3} {"x" "abcd"}) "larger than 3"))
    (is (str/includes? (run :juel "${((1))}" {:max-depth 1}) "nested deeper"))
    (is (str/includes? (run :juel (str "${" (str/join "+" (repeat 100000 "1")) "}") {}) "too deep"))
    (is (str/includes? (run :feel "for i in 1..3000000 return i * i" {:timeout-ms 1}) "exceeded 1 ms"))))

(deftest registry
  (is (lang/enabled? nil :juel))
  (is (not (lang/enabled? nil :groovy)))
  (is (= #{"x" "y"} (set (let [l (lang/lookup nil :feel)]
                           (lang/referenced-names l (:ok (lang/parse l "x + y")))))))
  (is (nil? (config/explain {:db/kind :h2 :db/url "jdbc:h2:mem:x" :auth/mode :direct
                             :http {:adapter 'a/b :host "h" :port 0}
                             :history/deletion {:mode :hide} :history/ttl {:enforce? false}
                             :languages {:juel {:enabled false :contexts #{:condition}
                                                :limits {:timeout-ms 1}}}}))))
