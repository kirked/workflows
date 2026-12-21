;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.generative.migration-test
  "Generated models with command sequences that include a migration to another generated model
   (or to itself) by the plan Camunda would generate, sometimes with an instruction dropped or the
   event triggers updated. A migration the engine refuses must change nothing; an accepted one must
   keep every core invariant against the target model, and the run continues on it. Join quiescence
   is not checked: a migration may leave a join waiting for tokens that never come."
  (:require [clojure.pprint :as pp]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [unit.wf.engine.generative.invariants :as inv]
            [unit.wf.engine.generative.models :as models]
            [unit.wf.engine.generative.runner :as runner]
            [wf.engine.driver :as d]
            [wf.engine.migrate :as migrate]))

(def ^:private apply-op! @#'runner/apply-op!)
(def ^:private vars-for @#'runner/vars-for)

(def ^:private gen-script
  (gen/fmap (fn [[tree other same? vs choices]]
              (let [target (if same? tree other)]
                {:tree tree
                 :target-tree target
                 :model (models/build tree)
                 :target (models/build target)
                 :vars (zipmap models/var-names vs)
                 :choices choices}))
            (gen/tuple models/gen-tree
                       models/gen-tree
                       (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                       (gen/vector gen/boolean (count models/var-names))
                       (gen/vector (gen/tuple (gen/choose 0 100000) (gen/choose 0 100000)) 5 40))))

(defn- plan
  "The generated plan; b picks a variant: all triggers updated, or one instruction dropped."
  [model target b]
  (let [src (migrate/expand model)
        tgt (migrate/expand target)
        ins (migrate/generate src tgt (odd? (quot b 3)) {})]
    (case (mod b 4)
      0 (vec (rest ins))
      1 (mapv #(assoc % :update-event-trigger? true) (filter #(or (:update-event-trigger? %) true) ins))
      (vec ins))))

(defn- migrate!
  [model target drv b]
  (let [ins (plan model target b)
        before (count (d/events drv))]
    (try
      (d/migrate! drv target ins)
      nil
      (catch clojure.lang.ExceptionInfo e
        (if (= :engine/modification (:type (ex-data e)))
          (when (not= before (count (d/events drv)))
            {:invariant :refused-migration-changed-events})
          (throw e))))))

(defn- step
  [{:keys [model target]} drv trace snaps [a b] n]
  (let [m (if (:migrated? @trace) target model)]
    (or (inv/check-all m drv)
        (let [s (d/state drv)
              cands (when (= :active (:run/status s)) (runner/candidates m drv))]
          (cond
            (not= :active (:run/status s)) (or (inv/prefix-replay @snaps (d/events drv)) :done)
            (and (not (:migrated? @trace)) (zero? (mod a 4)))
            (do (vswap! trace update :ops conj [:migrate b])
                (or (migrate! model target drv b)
                    (do (when (some #(= :run/migrated (:type %)) (d/events drv))
                          (vswap! trace assoc :migrated? true))
                        (vswap! snaps conj [(count (d/events drv)) (d/state drv)])
                        :continue)))
            (empty? cands) :done
            :else
            (let [c (nth cands (mod a (count cands)))]
              (vswap! trace update :ops conj c)
              (apply-op! drv c (vars-for b n) b)
              (vswap! snaps conj [(count (d/events drv)) (d/state drv)])
              :continue))))))

(defn run-script
  [{:keys [model vars choices] :as script}]
  (let [drv (d/driver model)
        trace (volatile! {:ops [] :migrated? false})
        snaps (volatile! [])
        v (try
            (d/start! drv vars)
            (vswap! snaps conj [(count (d/events drv)) (d/state drv)])
            (loop [[ch & more] choices n 0]
              (let [r (step script drv trace snaps ch n)]
                (cond (and (= :continue r) more) (recur more (inc n))
                      (map? r) r)))
            (catch Throwable t
              {:invariant :exception :message (ex-message t) :data (ex-data t)}))]
    {:violation v :trace (:ops @trace) :migrated? (:migrated? @trace) :drv drv}))

(deftest invariants-hold-after-migrations
  (let [seed (or (some-> (System/getProperty "wf.gen.seed") parse-long) 20261218)
        n (parse-long (str (or (System/getProperty "wf.gen.tests") (System/getenv "WF_GEN_TESTS") 300)))
        r (tc/quick-check n (prop/for-all [s gen-script] (nil? (:violation (run-script s)))) :seed seed)]
    (is (:pass? r)
        (with-out-str
          (println "seed" seed)
          (when-let [s (get-in r [:shrunk :smallest 0])]
            (pp/pprint (:tree s))
            (pp/pprint (:target-tree s))
            (pp/pprint (dissoc (run-script s) :drv)))))))

(deftest migrations-are-exercised
  (let [results (map run-script (gen/sample gen-script 150))]
    (is (< 30 (count (filter :migrated? results))) (pr-str (frequencies (map :migrated? results))))))
