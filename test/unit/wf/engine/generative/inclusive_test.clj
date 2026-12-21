;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.generative.inclusive-test
  "Inclusive gateway fixture set (IMPL phase 2 exit): models in test/models/engine/inclusive with
   scenarios and expected paths in expectations.edn, confirmed against Camunda 7.24 (test/differential/inclusive.clj); :failing cases are known engine defects."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.generative.invariants :as inv]
            [unit.wf.engine.support :as s]
            [wf.bpmn.validate :as validate]
            [wf.engine.driver :as d]))

(def cases (:cases (edn/read-string (slurp "test/models/engine/inclusive/expectations.edn"))))

(defn- step!
  [drv _model [op x y]]
  (case op
    :start nil
    :complete (s/finish-at drv x y)
    :fire-timer (do (d/fire-timer! drv (:job-id (first (d/timer-jobs drv x)))) (s/check! drv))
    :correlate (do (d/correlate! drv x) (s/check! drv))
    :tokens (is (= x (d/steps-at drv)) (str "tokens after " (pr-str (d/path drv))))
    :status (is (= x (s/status drv)))
    :incident (is (some #(and (= :incident/raised (:type %))
                              (= x (get-in (d/state drv) [:tokens (get-in % [:data :step-id]) :process-step])))
                        (d/events drv)))))

(defn- run-case
  [{:keys [model scenario path divergence]}]
  (let [m (s/load-model (str "inclusive/" model))
        [_ vars] (first scenario)
        drv (s/start-model m vars nil)]
    (doseq [st (rest scenario)]
      (step! drv m st)
      (when-not divergence (is (nil? (inv/check-all m drv)))))
    (is (= (frequencies path) (frequencies (d/path drv))) "steps visited")))

(deftest fixtures-are-valid-models
  (doseq [f (.listFiles (io/file "test/models/engine/inclusive"))
          :when (.endsWith (.getName f) ".bpmn")]
    (let [r (validate/validate-source (java.nio.file.Files/readAllBytes (.toPath f)))]
      (is (empty? (:errors r)) (str (.getName f) " " (pr-str (:errors r)))))))

(deftest every-model-has-a-case
  (is (= (into #{} (map #(str % ".bpmn")) (map :model cases))
         (into #{} (comp (map #(.getName %)) (filter #(.endsWith % ".bpmn")))
               (.listFiles (io/file "test/models/engine/inclusive"))))))

(deftest cases-are-marked
  (is (every? #(and (:camunda-confirmed %) (#{:high :medium :low} (:confidence %))) cases))
  (is (every? #(or (not (:failing %)) (and (:camunda %) (:camunda-note %))) cases) "failing cases record Camunda's path")
  (is (apply distinct? (map :id cases))))

(deftest inclusive-fixtures
  (doseq [c cases
          :when (not (:failing c))]
    (testing (str (:id c) " (" (:model c) ")")
      (run-case c))))
