;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.generative.generative-test
  "Generated models and command sequences checked against the core invariants (DESIGN 12).
   Larger or reseeded runs:
     WF_GEN_TESTS=2000 WF_GEN_SEED=random clojure -M:dev:local:test -m kaocha.runner unit
   (or -Dwf.gen.tests / -Dwf.gen.seed). A failure prints the seed and the shrunk script."
  (:require [clojure.pprint :as pp]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [unit.wf.engine.generative.models :as models]
            [unit.wf.engine.generative.runner :as runner]
            [wf.bpmn.validate :as validate]
            [wf.engine.driver :as d]
            [wf.schema.model :as model]))

(defn- setting
  [prop env default]
  (or (System/getProperty prop) (System/getenv env) default))

(def num-tests (parse-long (str (setting "wf.gen.tests" "WF_GEN_TESTS" 300))))

(def seed
  (let [s (str (setting "wf.gen.seed" "WF_GEN_SEED" 20261216))]
    (if (= "random" s) (System/nanoTime) (parse-long s))))

(defn- check
  [n property]
  (let [r (tc/quick-check n property :seed seed)]
    r))

(defn- report
  [r f]
  (let [smallest (get-in r [:shrunk :smallest 0])]
    (with-out-str
      (println "seed" seed "num-tests" (:num-tests r) "shrunk in" (get-in r [:shrunk :total-nodes-visited]))
      (when smallest
        (pp/pprint (:tree smallest))
        (pp/pprint (select-keys smallest [:vars]))
        (let [v (f smallest)]
          (pp/pprint (dissoc v :drv))))
      (when-let [e (:result r)] (when (instance? Throwable e) (println (ex-message e)))))))

(deftest models-are-valid
  (let [p (prop/for-all [m models/gen-model]
                        (and (nil? (model/explain m))
                             (empty? (:errors (validate/validate m)))))
        r (check (* 2 num-tests) p)]
    (is (:pass? r) (pr-str (dissoc r :shrunk)))))

(defn- run
  [s]
  (runner/run-script s))

(deftest invariants-hold
  (let [p (prop/for-all [s runner/gen-script]
                        (nil? (:violation (run s))))
        r (check num-tests p)]
    (is (:pass? r) (report r #(select-keys (run %) [:violation :trace])))))

(deftest runs-are-deterministic
  (let [p (prop/for-all [s runner/gen-script]
                        (= (d/events (:drv (run s))) (d/events (:drv (run s)))))
        r (check (max 10 (quot num-tests 3)) p)]
    (is (:pass? r) (report r #(select-keys (run %) [:trace])))))

(deftest generators-cover-the-constructs
  (let [ms (gen/sample models/gen-model 400)
        types (into #{} (mapcat #(map :type (vals (:elements %)))) ms)
        kinds (into #{} (comp (mapcat #(vals (:elements %))) (keep #(get-in % [:event :kind]))) ms)]
    (is (every? types [:user-task :service-task :receive-task :exclusive-gateway :parallel-gateway
                       :inclusive-gateway :event-based-gateway :sub-process :boundary-event]))
    (is (every? kinds [:message :signal :timer :error :terminate]))
    (is (some #(some :interrupting? (vals (:elements %))) ms))
    (is (some #(some (comp false? :interrupting?) (vals (:elements %))) ms))))
