;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.generative.runner
  "Command-sequence generator and runner. A script is {:model :vars :choices}; choices is a vector
   of [a b] integers. At each step the runner lists the valid commands for the current state in a
   deterministic order and picks (nth cmds (mod a n)); b chooses the variables sent with it. The
   same script always gives the same events."
  (:require [clojure.test.check.generators :as gen]
            [clojure.string :as str]
            [unit.wf.engine.generative.invariants :as inv]
            [unit.wf.engine.generative.models :as models]
            [wf.engine.driver :as d]
            [wf.engine.evolve :as evo]
            [wf.schema.state :as state]))

(def gen-script
  (gen/fmap (fn [[tree vs choices]]
              {:tree tree
               :model (models/build tree)
               :vars (zipmap models/var-names vs)
               :choices choices})
            (gen/tuple models/gen-tree
                       (gen/vector gen/boolean (count models/var-names))
                       (gen/vector (gen/tuple (gen/choose 0 100000) (gen/choose 0 100000)) 5 80))))

(defn- caught?
  "An armed error boundary on the token or an enclosing scope would catch the code."
  [model s tid code]
  (loop [h tid]
    (when-let [t (get-in s [:tokens h])]
      (or (some (fn [[_ bt]]
                  (let [e (get-in model [:elements (:process-step bt)])]
                    (and (= h (:scope bt)) (= :boundary-event (:type e))
                         (= :error (get-in e [:event :kind]))
                         (let [c (get-in e [:event :code])] (or (str/blank? c) (= c code))))))
                (:tokens s))
          (recur (:scope t))))))

(defn candidates
  "Valid progress commands in a deterministic order, as maps with :op."
  [model drv]
  (let [s (d/state drv)
        toks (sort-by (comp str key) (:tokens s))
        waiting (fn [kind] (filter #(= kind (get-in (val %) [:waiting :kind])) toks))
        by-name (fn [kind] (->> (waiting kind) (map #(get-in (val %) [:waiting :name])) distinct sort))]
    (vec
     (concat
      (for [[id t] (waiting :user-task)] {:op :complete :step id})
      (for [[id t] (waiting :user-task)] {:op :task-complete :task (get-in t [:waiting :task-id])})
      (for [[id t] (waiting :external-task)] {:op :complete :step id})
      (for [[id t] (waiting :external-task)] {:op :fail :step id})
      (for [kind [:user-task :external-task] [id t] (waiting kind) c models/error-codes
            :when (caught? model s id c)]
        {:op :error :step id :code c})
      (for [n (by-name :message)] {:op :correlate :name n})
      (for [n (by-name :signal)] {:op :signal :name n})
      (for [[id t] (waiting :timer)] {:op :timer :job (get-in t [:waiting :job-id])})))))

(defn- vars-for
  [b n]
  (let [m {"d0" (str "val-" n)}]
    (case (mod b 3)
      0 nil
      1 m
      2 (assoc m (nth models/var-names (mod (quot b 3) 4)) (odd? (quot b 12))))))

(defn- apply-op!
  [drv {:keys [op] :as c} vars b]
  (case op
    :complete (d/complete! drv (:step c) vars)
    :task-complete (d/execute! drv (cond-> {:type :task/complete :task-id (:task c)}
                                     (seq vars) (assoc :variables (d/->values vars))))
    :fail (d/fail! drv (:step c) {:message "boom" :retries (mod (or b 0) 2)})
    :error (d/bpmn-error! drv (:step c) (:code c) {:variables vars})
    :correlate (d/correlate! drv (:name c) {:variables vars})
    :signal (d/signal! drv (:name c) vars)
    :timer (d/fire-timer! drv (:job c))
    :setvars (d/execute! drv {:type :variables/set :variables (d/->values vars)})
    :cancel (d/execute! drv {:type :run/cancel :reason "gen"})))

(defn- step!
  "Check invariants, then run the next command. Returns a violation, :done, or :continue."
  [model drv trace snaps [a b] n]
  (or
   (inv/check-all model drv)
   (inv/join-quiescence model (d/state drv))
   (let [s (d/state drv)
         active? (= :active (:run/status s))
         cands (when active? (candidates model drv))]
     (cond
       (and active? (empty? cands)) {:invariant :stuck :tokens (:tokens s)}
       (or (not active?) (nil? a))
       (let [before (count (d/events drv))]
         (when-not active? (d/signal! drv "s0") (d/complete! drv (java.util.UUID. 0 1)))
         (or (when (not= before (count (d/events drv))) {:invariant :ended-accepts-commands})
             (inv/prefix-replay @snaps (d/events drv))
             :done))
       :else
       (let [c (cond (zero? (mod a 97)) {:op :cancel}
                     (zero? (mod a 7)) {:op :setvars}
                     :else (nth cands (mod a (count cands))))
             vs (case (:op c)
                  :setvars {(nth models/var-names (mod b 4)) (odd? (quot b 4))}
                  (vars-for b n))
             before (d/state drv)
             k (count (d/events drv))]
         (vswap! trace conj (assoc c :vars vs))
         (apply-op! drv c vs b)
         (vswap! snaps conj [(count (d/events drv)) (d/state drv)])
         (or (inv/join-safety model before (drop k (d/events drv))) :continue))))))

(defn run-script
  "Run the script, checking every invariant after each command. Returns
   {:violation nil-or-map :trace [commands] :drv driver}."
  [{:keys [model vars choices]}]
  (let [drv (d/driver model)
        trace (volatile! [])
        snaps (volatile! [])
        v (try
            (d/start! drv vars)
            (vswap! snaps conj [(count (d/events drv)) (d/state drv)])
            (loop [[ch & more] choices n 0]
              (let [r (step! model drv trace snaps ch n)]
                (if (= :continue r) (recur more (inc n)) (when (map? r) r))))
            (catch Throwable t
              {:invariant :exception :message (ex-message t) :data (ex-data t)
               :cause (some-> t .getCause ex-message)}))]
    {:violation v :trace @trace :drv drv}))
