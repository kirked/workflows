;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.engine.driver
  "In-memory driver for tests and the REPL: decide/invoke/evolve loop to quiescence over a
   fake clock and a deterministic id generator.

     (def d (driver model {:beans {\"pricing\" {\"discount\" (fn [& args] ...)}}}))
     (start! d {\"amount\" 5})
     (waiting d \"approve\") ;=> token ids
     (complete! d (first (waiting d \"approve\")) {\"ok\" true})
     (state d) (events d) (assert-replay! d)"
  (:require [wf.dmn.eval :as dmn-eval]
            [wf.engine.decide :as decide]
            [wf.engine.evolve :as evolve]
            [wf.engine.expr :as expr]
            [wf.handlers :as handlers]
            [wf.schema.state :as state])
  (:import (java.time Instant)
           (java.util UUID)))

(defn id-generator
  "Deterministic UUIDs: (UUID. tag n) for n = 1, 2, ..."
  ([] (id-generator 1))
  ([tag]
   (let [n (atom 0)]
     (fn [] (UUID. (long tag) (long (swap! n inc)))))))

(def ->value
  "Plain Clojure value to a typed variable value."
  expr/->value)

(defn ->values
  [m]
  (into {} (map (fn [[k v]] [(name k) (->value v)])) m))

(defn driver
  "opts: :beans {bean {method fn}} (called with evaluated args), :delegates (as in wf.handlers),
   :connector (fn [invoke] response),
   :handler (fn [invoke] result) taking precedence, :decisions {key parsed-dmn-model}, :now Instant, :ids generator fn, :definition-id, :languages (settings)."
  ([model] (driver model nil))
  ([model {:keys [beans delegates decisions connector handler now ids definition-id languages]}]
   (let [ids (or ids (id-generator))]
     {:model model
      :beans beans
      :delegates delegates
      :decisions decisions
      :connector connector
      :handler handler
      :languages (atom languages)
      :ids ids
      :clock (atom (or now (Instant/parse "2026-01-01T00:00:00Z")))
      :definition-id (or definition-id (ids))
      :run-id (ids)
      :a (atom {:state nil :events [] :vs {}})})))

(defn state
  [d]
  (:state @(:a d)))
(defn events
  [d]
  (:events @(:a d)))
(defn variable-store
  "{scope-id {name {:value typed :seq n}}} for the whole run."
  [d]
  (:vs @(:a d)))

(defn- chain
  [s scope]
  (take-while some? (iterate #(get-in s [:scopes % :parent]) scope)))

(defn variables
  "Plain variable values visible from a scope or step id (default: the root scope), nearest
   scope winning."
  ([d] (variables d (:run-id d)))
  ([d id]
   (let [s (state d)
         sc (cond (contains? (:scopes s) id) id
                  (contains? (:tokens s) id) (get-in s [:tokens id :scope])
                  :else id)]
     (into {} (mapcat (fn [x] (map (fn [[k v]] [k (expr/value->plain (:value v))])
                                   (get-in (variable-store d) [x]))))
           (reverse (chain s sc))))))

(defn local-variables
  "Plain variables held by exactly this scope."
  [d scope]
  (into {} (map (fn [[k v]] [k (expr/value->plain (:value v))])) (get-in (variable-store d) [scope])))

(defn advance!
  [d millis]
  (swap! (:clock d) #(.plusMillis ^Instant % millis)))

(defn- invoke
  [d req]
  (cond
    (:handler d) ((:handler d) req)
    (= :decision (:kind req)) (let [k (get-in req [:decision :key])]
                                (try (dmn-eval/evaluate (get (:decisions d) k) k (:variables req))
                                     (catch clojure.lang.ExceptionInfo e {:error (ex-message e)})))
    (= :connector (:kind req)) ((:connector d) req)
    :else (handlers/call d req)))

(defn- header
  [d run-id op-id n e]
  (assoc e :stream/kind :run :stream/id run-id :seq n :op-id op-id :subject-id (:subject-id e)
         :actor nil :at @(:clock d) :tenant-id nil))

(defn- append!
  [d evs]
  (let [run-id (:run-id d) op-id ((:ids d))]
    (swap! (:a d)
           (fn [m]
             (reduce (fn [m e]
                       (let [n (inc (count (:events m)))
                             h (header d run-id op-id n e)]
                         (-> m (update :events conj h) (update :state evolve/evolve h)
                             (update :vs evolve/evolve-variables h))))
                     m evs)))))

(defn execute!
  "Run one command to quiescence; returns the new state."
  [d command]
  (let [a (:a d)
        s (:state @a)
        ctx {:now @(:clock d) :new-id (:ids d)
             :vars (variables d)
             :scoped-vars (:vs @a)
             :next-seq (inc (count (:events @a)))
             :languages @(:languages d)
             :beans (update-vals (:beans d) #(zipmap (keys %) (keys %)))}]
    (append! d (decide/decide-invoking (or (:model @a) (:model d)) s command ctx #(invoke d %) nil))
    (:state @a)))

(defn start!
  "Start the run (once). vars: plain map, converted with ->values."
  ([d] (start! d nil))
  ([d vars]
   (swap! (:a d) assoc :state (state/initial (:run-id d) (:definition-id d)))
   (execute! d (cond-> {:type :run/start :definition-id (:definition-id d)}
                 (seq vars) (assoc :variables (->values vars))))))

(defn complete!
  ([d step-id] (complete! d step-id nil))
  ([d step-id vars]
   (execute! d (cond-> {:type :step/complete :step-id step-id}
                 (seq vars) (assoc :variables (->values vars))))))

(defn bpmn-error!
  "Throw a BPMN error from a task step; opts {:message :variables} (plain variables)."
  ([d step-id code] (bpmn-error! d step-id code nil))
  ([d step-id code {:keys [message variables]}]
   (execute! d (cond-> {:type :step/bpmn-error :step-id step-id :error-code code}
                 message (assoc :error-message message)
                 (seq variables) (assoc :variables (->values variables))))))

(defn fail!
  "Technical failure of a step; opts {:message :retries :retry-timeout-ms}."
  ([d step-id] (fail! d step-id nil))
  ([d step-id opts]
   (execute! d (merge {:type :step/fail :step-id step-id} opts))))

(defn correlate!
  "Deliver a message; opts {:correlation-key :variables} (plain variables)."
  ([d name] (correlate! d name nil))
  ([d name {:keys [correlation-key variables]}]
   (execute! d (cond-> {:type :message/correlate :name name}
                 correlation-key (assoc :correlation-key correlation-key)
                 (seq variables) (assoc :variables (->values variables))))))

(defn signal!
  ([d name] (signal! d name nil))
  ([d name variables]
   (execute! d (cond-> {:type :signal/deliver :name name}
                 (seq variables) (assoc :variables (->values variables))))))

(defn modify!
  "Process instance modification; opts {:skip-custom-listeners? :skip-io-mappings? :annotation}.
   Instruction variables are plain maps, converted with ->values."
  ([d instructions] (modify! d instructions nil))
  ([d instructions opts]
   (let [typed (fn [i] (cond-> i
                         (:variables i) (update :variables ->values)
                         (:local-variables i) (update :local-variables ->values)))]
     (execute! d (assoc opts :type :run/modify :instructions (mapv typed instructions))))))

(defn migrate!
  "Migrates the run to the model of `target` (a parsed process) by instructions
   [{:source :target :update-event-trigger?}]; opts as for modify! plus :variables (plain)."
  ([d target instructions] (migrate! d target instructions nil))
  ([d target instructions opts]
   (let [definition-id ((:ids d))
         a (:a d)
         command (cond-> (assoc (dissoc opts :variables) :type :run/migrate
                                :target-definition-id definition-id :instructions (vec instructions))
                   (:variables opts) (assoc :variables (->values (:variables opts))))
         ctx {:now @(:clock d) :new-id (:ids d) :target-model target
              :scoped-vars (:vs @a) :next-seq (inc (count (:events @a)))
              :languages @(:languages d)
              :beans (update-vals (:beans d) #(zipmap (keys %) (keys %)))}]
     (append! d (decide/decide-invoking (or (:model @a) (:model d)) (:state @a) command ctx #(invoke d %) nil))
     (swap! a assoc :model target)
     (:state @a))))

(defn fire-timer!
  [d job-id]
  (execute! d {:type :timer/fire :job-id job-id}))

(defn evaluate-conditions!
  "Set the variables (plain map) and evaluate every waiting conditional."
  ([d] (evaluate-conditions! d nil))
  ([d variables]
   (execute! d (cond-> {:type :conditions/evaluate}
                 (seq variables) (assoc :variables (->values variables))))))

(defn open-waits
  "{:subscriptions {id data} :jobs {id data}} still open according to the event log: opened and
   neither consumed (:job/completed) nor closed by the end of their step."
  [d]
  (reduce (fn [m {:keys [type data]}]
            (let [end (fn [m step] (let [drop-step (fn [x] (into {} (remove #(= step (:step-id (val %)))) x))]
                                     (-> m (update :subscriptions drop-step) (update :jobs drop-step))))]
              (case type
                :subscription/opened (assoc-in m [:subscriptions (:subscription-id data)] data)
                :job/created (assoc-in m [:jobs (:job-id data)] data)
                :job/completed (update m :jobs dissoc (:job-id data))
                (:step/completed :step/cancelled) (end m (:step-id data))
                :run/migrated (reduce end m (:retrigger data))
                m)))
          {:subscriptions {} :jobs {}} (events d)))

(defn timer-jobs
  "Open timer jobs as [{:job-id :step-id :due :process-step}] sorted by due, for the process
   step (all when omitted)."
  ([d] (timer-jobs d nil))
  ([d process-step]
   (->> (vals (:jobs (open-waits d)))
        (filter #(= :timer (:kind %)))
        (map #(assoc % :process-step (get-in (state d) [:tokens (:step-id %) :process-step])))
        (filter #(or (nil? process-step) (= process-step (:process-step %))))
        (sort-by (juxt :due #(str (:job-id %)))) vec)))

(defn assert-no-open-waits!
  "Throws when the run has ended but subscriptions or jobs are still open, or when an open one
   belongs to a step that has no token."
  [d]
  (let [{:keys [subscriptions jobs] :as w} (open-waits d)
        s (state d)
        stray (concat (remove #(contains? (:tokens s) (:step-id %)) (vals subscriptions))
                      (remove #(contains? (:tokens s) (:step-id %)) (vals jobs)))]
    (when (and (not (#{:active :suspended} (:run/status s))) (or (seq subscriptions) (seq jobs)))
      (throw (ex-info "ended run has open subscriptions or jobs" {:open w})))
    (when (seq stray) (throw (ex-info "open wait without token" {:stray (vec stray)})))
    d))

(defn waiting
  "Token ids at a model element, sorted."
  [d process-step]
  (->> (:tokens (state d))
       (keep (fn [[id t]] (when (= process-step (:process-step t)) id)))
       sort vec))

(defn steps-at
  "Process steps of all live tokens, sorted."
  [d]
  (vec (sort (map :process-step (vals (:tokens (state d)))))))

(defn path
  "Process steps in the order they were started."
  [d]
  (into [] (keep #(when (= :step/started (:type %)) (get-in % [:data :process-step]))) (events d)))

(defn replay
  "Fold evolve over the stored events from the initial state."
  [d]
  (reduce evolve/evolve (state/initial (:run-id d) (:definition-id d)) (events d)))

(defn replay-variables
  "Fold the variable store from the stored events."
  [d]
  (reduce evolve/evolve-variables {} (events d)))

(defn dangling-references
  "Variable events whose :replaces or :set-seq does not name an earlier :variable/set of the same
   name and scope. Empty when the log is consistent."
  [d]
  (let [by-seq (into {} (map (juxt :seq identity)) (events d))]
    (vec (for [e (events d)
               :let [r (case (:type e) :variable/set (get-in e [:data :replaces])
                             :variable/removed (get-in e [:data :set-seq]) nil)]
               :when r
               :let [t (by-seq r)]
               :when (not (and t (= :variable/set (:type t)) (< (:seq t) (:seq e))
                               (= (select-keys (:data t) [:name :scope])
                                  (select-keys (:data e) [:name :scope]))))]
           (:seq e)))))

(defn assert-replay!
  "Throws unless replaying the log gives the driver's state and variables, variable references
   are consistent and the state is schema valid."
  [d]
  (let [r (replay d) s (state d)]
    (when-not (= r s) (throw (ex-info "replay differs from state" {:replay r :state s})))
    (when-let [x (state/explain s)] (throw (ex-info "invalid state" {:explain x})))
    (assert-no-open-waits! d)
    (when-not (= (replay-variables d) (variable-store d))
      (throw (ex-info "replayed variables differ" {})))
    (when-let [x (seq (dangling-references d))] (throw (ex-info "dangling variable references" {:seqs x})))
    s))
