;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.dry
  "Dry run (DESIGN 11.7): translated runs are advanced in memory with stub handlers, so that a run
   that cannot continue is found before the cutover. Nothing is written."
  (:require [wf.engine.driver :as d]
            [wf.engine.evolve :as evolve]
            [wf.schema.state :as state]))

(defn- seeded
  "A driver holding the run as translated."
  [model run-id definition-id events]
  (let [evs (vec (map-indexed (fn [i {:keys [event]}]
                                (assoc event :seq (inc i) :stream/kind :run :stream/id run-id))
                              events))
        dr (assoc (d/driver model {:definition-id definition-id :handler (fn [_] {})}) :run-id run-id)]
    (reset! (:a dr) {:state (reduce evolve/evolve nil evs) :events evs
                     :vs (reduce evolve/evolve-variables {} evs)})
    dr))

(defn- step-command
  "The command that gets a waiting token moving, or [:blocked why]."
  [[id t]]
  (let [w (:waiting t)]
    (case (:kind w)
      (:user-task :external-task) [:ok {:type :step/complete :step-id id}]
      :timer [:ok {:type :timer/fire :job-id (:job-id w)}]
      :async [:ok {:type :job/execute :job-id (:job-id w)}]
      :none [:none nil]
      [:blocked (name (:kind w))])))

(defn advance
  "{:status :completed|:stuck|:invalid|:error :steps n :blocked [kinds] :error text}."
  [{:keys [model run-id definition-id events]}]
  (try
    (let [dr (seeded model run-id definition-id events)]
      (if-not (state/valid? (d/state dr))
        {:status :invalid :steps 0}
        (loop [n 0]
          (let [s (d/state dr)
                cmds (map step-command (sort-by (comp str key) (:tokens s)))
                go (first (filter (comp #{:ok} first) cmds))]
            (cond
              (not= :active (:run/status s)) {:status (if (= :completed (:run/status s)) :completed :ended)
                                              :steps n}
              (>= n 200) {:status :stuck :steps n :blocked ["step limit"]}
              go (do (d/execute! dr (second go)) (recur (inc n)))
              :else {:status :stuck :steps n :blocked (vec (distinct (keep (fn [[k v]] (when (= :blocked k) v)) cmds)))})))))
    (catch Exception e
      {:status :error :steps 0 :error (ex-message e)})))
