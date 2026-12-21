;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.generative.invariants
  "Invariants over a driver and the model it runs. Each check returns nil or a violation map
   {:invariant kw ...}; `check-all` returns the first violation."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [wf.engine.driver :as d]
            [wf.engine.evolve :as evo]
            [wf.schema.event :as ev]
            [wf.schema.state :as state]))

(defn- elem
  [model s id]
  (get-in model [:elements (get-in s [:tokens id :process-step])]))

(defn open-steps
  "Step ids started and neither completed nor cancelled, from the log."
  [events]
  (reduce (fn [open {:keys [type data]}]
            (case type
              :step/started (conj open (:step-id data))
              (:step/completed :step/cancelled) (disj open (:step-id data))
              :run/migrated (-> (into open (map :step-id) (:added data))
                                (as-> o (reduce disj o (:removed data))))
              open))
          #{} events))

(defn open-incidents
  "Incidents raised and not resolved, whose step is still open (they close with their step)."
  [events]
  (let [open (open-steps events)]
    (->> events
         (reduce (fn [m {:keys [type data]}]
                   (case type
                     :incident/raised (assoc m (:incident-id data) data)
                     :incident/resolved (dissoc m (:incident-id data))
                     m))
                 {})
         vals (filter #(open (:step-id %))))))

(defn- holder-element-scope
  "Model scope key that elements of the token's state scope belong to."
  [model s tok]
  (let [holder (:scope tok)
        he (when-let [h (get-in s [:tokens holder])] (get-in model [:elements (:process-step h)]))]
    (if he (:id he) (:model/key model))))

(defn- structure
  [model s]
  (let [{:keys [scopes tokens joins]} s
        root (:run/id s)
        scope-ok (fn [id] (contains? scopes id))]
    (or
     (when-not (= root (:run/id s)) {:invariant :scopes :why :root})
     (when-let [id (first (remove #(or (= root %) (contains? tokens %)) (keys scopes)))]
       {:invariant :scopes :why :scope-without-token :scope id})
     (when-let [[id sc] (first (remove (fn [[id sc]]
                                         (or (nil? (:parent sc)) (scope-ok (:parent sc))))
                                       scopes))]
       {:invariant :scopes :why :parent-missing :scope id})
     (when-let [[id t] (first (remove (fn [[_ t]] (scope-ok (:scope t))) tokens))]
       {:invariant :scopes :why :token-scope-missing :token id :step (:process-step t)})
     (when-let [id (first (remove #(contains? tokens %) (keys joins)))]
       {:invariant :scopes :why :join-without-token :join id})
     ;; scope parent is the scope of the holder token; no cycles
     (when-let [[id sc] (first (remove (fn [[id sc]]
                                         (or (= id root)
                                             (= (:parent sc) (get-in tokens [id :scope]))))
                                       scopes))]
       {:invariant :scopes :why :parent-not-holder-scope :scope id})
     (when-let [[id t] (first (filter (fn [[_ t]]
                                        (let [e (get-in model [:elements (:process-step t)])
                                              he (get-in model [:elements (:process-step (get tokens (:scope t)))])
                                              expected (if (or (= :boundary-event (:type e))
                                                               (= :event-based-gateway (:type he)))
                                                         (:scope he)
                                                         (holder-element-scope model s t))]
                                          (not= expected (:scope e))))
                                      tokens))]
       {:invariant :scopes :why :element-scope-mismatch :token id :step (:process-step t)}))))

(defn- idle-ok?
  "A token that is not waiting is still legitimate."
  [model s id t]
  (let [e (elem model s id)
        inside? (some (fn [[oid o]] (and (not= oid id) (= id (:scope o))
                                         (not= :boundary-event (:type (elem model s oid)))))
                      (:tokens s))]
    (or (not= :none (get-in t [:waiting :kind] :none))
        (contains? (:joins s) id)
        (and (#{:sub-process :transaction :event-based-gateway} (:type e)) inside?)
        (and (= :boundary-event (:type e)) (#{:error :escalation} (get-in e [:event :kind]))
             (contains? (:tokens s) (:scope t))))))

(defn no-lost-tokens
  [model s]
  (or (when-let [[id t] (first (remove (fn [[_ t]] (contains? (:elements model) (:process-step t))) (:tokens s)))]
        {:invariant :lost-token :why :unknown-step :token id :step (:process-step t)})
      (when-let [[id t] (first (remove (fn [[id t]] (idle-ok? model s id t)) (:tokens s)))]
        {:invariant :lost-token :why :idle :token id :step (:process-step t) :state (:tokens s)})))

(defn waits-consistent
  "Open jobs and subscriptions in the log are exactly those the tokens wait on."
  [drv]
  (let [s (d/state drv)
        {:keys [subscriptions jobs]} (d/open-waits drv)
        ws (map :waiting (vals (:tokens s)))
        sub-ids (set (keep :subscription-id ws))
        job-ids (set (keep :job-id ws))]
    (or (when-not (= (set (keys subscriptions)) sub-ids)
          {:invariant :waits :why :subscriptions :open (keys subscriptions) :waiting sub-ids})
        (when-not (= (set (keys jobs)) job-ids)
          {:invariant :waits :why :jobs :open (keys jobs) :waiting job-ids})
        (when-let [x (seq (remove #(contains? (:tokens s) (:step-id %)) (concat (vals subscriptions) (vals jobs))))]
          {:invariant :waits :why :open-wait-without-token :waits (vec x)}))))

(defn ended-clean
  [drv]
  (let [s (d/state drv)
        evs (d/events drv)
        {:keys [subscriptions jobs]} (d/open-waits drv)]
    (when (not= :active (:run/status s))
      (or (when (seq (:tokens s)) {:invariant :ended :why :tokens})
          (when (seq (:joins s)) {:invariant :ended :why :joins})
          (when (not= #{(:run/id s)} (set (keys (:scopes s)))) {:invariant :ended :why :scopes})
          (when (or (seq subscriptions) (seq jobs)) {:invariant :ended :why :open-waits})
          (when (seq (open-incidents evs)) {:invariant :ended :why :incidents})
          (when (seq (open-steps evs)) {:invariant :ended :why :open-steps})
          (when-not (= 1 (count (filter #(= :run/ended (:type %)) evs)))
            {:invariant :ended :why :end-events})
          (when-not (= :run/ended (:type (last evs))) {:invariant :ended :why :not-last})
          (when (seq (dissoc (d/variable-store drv) (:run/id s)))
            {:invariant :ended :why :scoped-variables :scopes (keys (d/variable-store drv))})))))

(defn variables-consistent
  [drv]
  (let [s (d/state drv)
        vs (d/variable-store drv)]
    (or (when-not (= vs (d/replay-variables drv)) {:invariant :variables :why :replay})
        (when-let [x (seq (d/dangling-references drv))] {:invariant :variables :why :dangling :seqs x})
        (when-let [sc (first (remove #(contains? (:scopes s) %) (keys vs)))]
          {:invariant :variables :why :scope-missing :scope sc})
        ;; each stored value is the one set by the event it points at
        (let [by-seq (into {} (map (juxt :seq identity)) (d/events drv))]
          (when-let [[sc n] (first (for [[sc m] vs [n {:keys [value seq]}] m
                                         :when (not= value (get-in by-seq [seq :data :value]))]
                                     [sc n]))]
            {:invariant :variables :why :stale :scope sc :name n})))))

(defn- marker?
  [x]
  (and (string? x) (str/starts-with? x "val-")))

(defn no-value-leaks
  "Only :variable/set (and decision inputs/outputs) carry variable values: no other event may
   contain a typed value or one of the unique marker strings the runner puts in variables."
  [events]
  (first
   (for [e events
         :when (not (#{:variable/set :decision/evaluated} (:type e)))
         :let [txt (pr-str (:data e))]
         :when (or (re-find #"val-\d+" txt) (re-find #":type :(string|boolean|integer|long|json|null)" txt))]
     {:invariant :value-leak :event e})))

(defn event-checks
  [events]
  (or (first (for [e events :when (not (ev/valid? e))]
               {:invariant :event-schema :event e :explain (ev/explain e)}))
      (first (for [e events :when (not (ev/decided-validator (select-keys e [:type :version :data])))]
               {:invariant :decided-schema :event e}))
      (when-not (= (map :seq events) (range 1 (inc (count events))))
        {:invariant :seq :seqs (map :seq events)})
      (no-value-leaks events)))

(defn state-checks
  [drv]
  (let [s (d/state drv)]
    (or (when-let [x (state/explain s)] {:invariant :state-schema :explain x})
        (when-not (= s (edn/read-string {:readers {'uuid #(java.util.UUID/fromString %)}} (pr-str s)))
          {:invariant :state-roundtrip})
        (when-not (= s (d/replay drv)) {:invariant :replay :why :state})
        (when-not (= (set (keys (:tokens s))) (open-steps (d/events drv)))
          {:invariant :open-steps :tokens (keys (:tokens s)) :open (open-steps (d/events drv))}))))

(defn check-all
  "First violation for the driver and model, or nil."
  [model drv]
  (let [s (d/state drv)]
    (or (event-checks (d/events drv))
        (state-checks drv)
        (structure model s)
        (variables-consistent drv)
        (waits-consistent drv)
        (ended-clean drv)
        (when (= :active (:run/status s)) (no-lost-tokens model s)))))

(defn prefix-replay
  "Replay equals the stored state at every event prefix is implied by the fold; this checks the
   fold gives the same final state when started from every command boundary snapshot."
  [snapshots events]
  (let [init (state/initial (:run/id (second (first snapshots))) (:definition/id (second (first snapshots))))]
    (loop [s init n 0 [[k snap] & more :as all] snapshots evs events]
      (cond (empty? all) nil
            (< n k) (recur (evo/evolve s (first evs)) (inc n) all (rest evs))
            (not= s snap) {:invariant :replay :why :prefix :at k}
            :else (recur s n more evs)))))

;;; join semantics, restated independently of decide

(defn- reaches?
  [model from to]
  (loop [todo (list from) seen #{}]
    (cond (empty? todo) false
          (= (first todo) to) true
          (seen (first todo)) (recur (rest todo) seen)
          :else (recur (into (rest todo)
                             (map #(get-in model [:flows % :to]) (:out (get-in model [:elements (first todo)]))))
                       (conj seen (first todo))))))

(defn- others-can-reach?
  "Some token in the join's scope, not parked at a join, can still reach the gateway."
  [model s jid]
  (let [jt (get-in s [:tokens jid])]
    (some (fn [[id t]]
            (and (not= id jid) (= (:scope t) (:scope jt)) (not (contains? (:joins s) id))
                 (some #(reaches? model (get-in model [:flows % :to]) (:process-step jt))
                       (:out (get-in model [:elements (:process-step t)])))))
          (:tokens s))))

(defn join-safety
  "Replays the command's events from the state before it: a join token must not complete before
   the join rule holds (parallel: all incoming flows arrived; inclusive: nothing else can arrive).
   A cancelled join token is fine."
  [model before events]
  (loop [s before [e & more] events]
    (when e
      (or (when (= :step/completed (:type e))
            (let [id (get-in e [:data :step-id])
                  j (get-in s [:joins id])
                  el (get-in model [:elements (get-in e [:data :process-step])])]
              (when j
                (case (:type el)
                  :parallel-gateway (when (< (count (:arrived j)) (count (:in el)))
                                      {:invariant :join :why :parallel-early :step (:id el)})
                  :inclusive-gateway (when (others-can-reach? model s id)
                                       {:invariant :join :why :inclusive-early :step (:id el)})
                  nil))))
          (recur (evo/evolve s e) more)))))

(defn join-quiescence
  "After a command no parked join is ready to fire."
  [model s]
  (first
   (for [[id j] (:joins s)
         :let [el (get-in model [:elements (:process-step j)])]
         :when (case (:type el)
                 :parallel-gateway (>= (count (:arrived j)) (count (:in el)))
                 :inclusive-gateway (not (others-can-reach? model s id))
                 false)]
     {:invariant :join :why :ready-but-parked :step (:id el)})))
