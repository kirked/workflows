;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.generative.modification-test
  "Generated models with command sequences that include random process instance modifications
   (start before, after, transition; cancel one instance or all of an element). A modification the
   engine refuses must change nothing; an accepted one must keep every core invariant. Join
   quiescence is not checked: a modification may leave a join waiting for tokens that never come."
  (:require [clojure.pprint :as pp]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [unit.wf.engine.generative.invariants :as inv]
            [unit.wf.engine.generative.models :as models]
            [unit.wf.engine.generative.runner :as runner]
            [wf.engine.driver :as d]))

(def ^:private apply-op! @#'runner/apply-op!)
(def ^:private vars-for @#'runner/vars-for)

(def ^:private gen-script
  (gen/fmap (fn [[tree vs choices]]
              {:tree tree
               :model (models/build tree)
               :vars (zipmap models/var-names vs)
               :choices choices})
            (gen/tuple models/gen-tree
                       (gen/vector gen/boolean (count models/var-names))
                       (gen/vector (gen/tuple (gen/choose 0 100000) (gen/choose 0 100000)) 5 40))))

(defn- pick
  [xs n]
  (when (seq xs) (nth xs (mod n (count xs)))))

(defn- instructions
  "A deterministic modification from the model and the live tokens."
  [model drv a b]
  (let [elements (sort (keys (:elements model)))
        flows (sort (keys (:flows model)))
        tokens (sort-by str (keys (:tokens (d/state drv))))
        element (pick elements (quot a 3))
        vars (when (odd? (quot b 7)) {:variables {"d0" (str "m" a)}})
        start #(merge {:kind % :element-id element} vars)]
    (case (mod b 6)
      0 [(start :start-before)]
      1 [(start :start-after)]
      2 [(merge {:kind :start-transition :flow-id (pick flows (quot a 3))} vars)]
      3 [{:kind :cancel :step-id (pick tokens (quot a 3))}]
      4 [{:kind :cancel-all :element-id element}]
      5 [{:kind :cancel :step-id (pick tokens (quot a 3))} (start :start-before)])))

(defn- modify!
  [model drv a b]
  (let [ins (instructions model drv a b)
        before (count (d/events drv))]
    (try
      (d/modify! drv ins)
      nil
      (catch clojure.lang.ExceptionInfo e
        (if (= :engine/modification (:type (ex-data e)))
          (when (not= before (count (d/events drv)))
            {:invariant :refused-modification-changed-events :instructions ins})
          (throw e))))))

(defn- step
  [model drv trace snaps [a b] n]
  (or (inv/check-all model drv)
      (let [s (d/state drv)
            cands (when (= :active (:run/status s)) (runner/candidates model drv))]
        (cond
          (not= :active (:run/status s)) (or (inv/prefix-replay @snaps (d/events drv)) :done)
          (or (zero? (mod a 3)) (empty? cands))
          (do (vswap! trace conj [:modify a b])
              (or (modify! model drv a b)
                  (do (vswap! snaps conj [(count (d/events drv)) (d/state drv)]) :continue)))
          :else
          (let [c (nth cands (mod a (count cands)))]
            (vswap! trace conj c)
            (apply-op! drv c (vars-for b n) b)
            (vswap! snaps conj [(count (d/events drv)) (d/state drv)])
            :continue)))))

(defn run-script
  [{:keys [model vars choices]}]
  (let [drv (d/driver model)
        trace (volatile! [])
        snaps (volatile! [])
        v (try
            (d/start! drv vars)
            (vswap! snaps conj [(count (d/events drv)) (d/state drv)])
            (loop [[ch & more] choices n 0]
              (let [r (step model drv trace snaps ch n)]
                (cond (and (= :continue r) more) (recur more (inc n))
                      (map? r) r)))
            (catch Throwable t
              {:invariant :exception :message (ex-message t) :data (ex-data t)}))]
    {:violation v :trace @trace :drv drv}))

(deftest invariants-hold-after-modifications
  (let [seed (or (some-> (System/getProperty "wf.gen.seed") parse-long) 20261218)
        n (parse-long (str (or (System/getProperty "wf.gen.tests") (System/getenv "WF_GEN_TESTS") 300)))
        r (tc/quick-check n (prop/for-all [s gen-script] (nil? (:violation (run-script s)))) :seed seed)]
    (is (:pass? r)
        (with-out-str
          (println "seed" seed)
          (when-let [s (get-in r [:shrunk :smallest 0])]
            (pp/pprint (:tree s))
            (pp/pprint (dissoc (run-script s) :drv)))))))

(deftest modifications-are-exercised
  (let [runs (gen/sample gen-script 150)
        results (map run-script runs)
        modified (map #(count (filter (comp #{:run/modified} :type) (d/events (:drv %)))) results)]
    (is (< 40 (count (filter pos? modified))) (pr-str (frequencies modified)))
    (is (some pos? (map #(count (filter (comp #{:step/cancelled} :type) (d/events (:drv %)))) results)))))
