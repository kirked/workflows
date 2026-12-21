;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.signal
  "Signals and start conditions (DESIGN 8.1; Camunda SignalEventReceivedBuilder and
   ConditionEvaluationBuilder), over subscription rows and the command service. Uses the service of
   wf.service.correlate.

   `signal!` with no execution delivers to every run waiting for the signal (one command, so one
   transaction, per run; Camunda uses a single transaction for all) and starts a run for every signal
   start subscription of a definition that is not suspended. With an :execution-id (a step id, or a run id when
   exactly one of its steps waits for the signal) only that step is woken.
   `evaluate-conditions!` starts a run for each conditional start event whose condition holds for
   the given variables; it does not touch waiting conditional events.

   Failures are ex-info with :type
     :signal/not-found      no such execution (Camunda NullValueException, 500)
     :signal/not-subscribed the execution does not wait for the signal (RestException, 500)
     :condition/no-start    no conditional start event to evaluate (500)
     :condition/not-found   unknown :definition-id (400)
     :condition/failed      an expression failed (500); a missing variable only makes it false"
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [wf.authz.context :as authz]
            [wf.engine.expr :as expr]
            [wf.id :as id]
            [wf.query :as q]
            [wf.service.command :as cmd]
            [wf.service.correlate :as correlate]))

(defn- fail
  [type msg & {:as data}]
  (throw (ex-info msg (assoc data :type type :message msg))))

(defn- exists?
  [{:keys [ds]} table col uuid]
  (some? (jdbc/execute-one! ds [(str "SELECT 1 FROM wf." table " WHERE " col " = ? AND open") uuid])))

(defn- resolve-step
  "Subscription of the signal at the execution text, or a failure."
  [svc name execution-id]
  (let [by (fn [k] (correlate/subscriptions svc :signal-subscription
                                            {"signalName" name k execution-id}))]
    (or (first (by "executionId"))
        (let [runs (by "processInstanceId")]
          (when (= 1 (count runs)) (first runs)))
        (let [u (id/text->uuid execution-id)]
          (if (or (exists? svc "steps" "step_id" u) (exists? svc "runs" "run_id" u))
            (fail :signal/not-subscribed
                  (str "Execution '" execution-id "' has not subscribed to a signal event with name '"
                       name "'. is empty"))
            (fail :signal/not-found
                  (str "Cannot find execution with id '" execution-id "': execution is null")))))))

(defn- deliver-run!
  [{:keys [command]} name variables run-id step-id]
  (try
    (cmd/execute! command run-id
                  (cond-> {:type :signal/deliver :name name}
                    step-id (assoc :step-id step-id)
                    (seq variables) (assoc :variables variables)))
    (catch clojure.lang.ExceptionInfo e
      (when-not (#{:command/run-ended :command/not-found} (:type (ex-data e)))
        (throw e)))))

(defn- check-targets!
  "Every target is checked before the first delivery, as each has its own transaction."
  [{:keys [ds]} run-ids starts]
  (when authz/*authz*
    (doseq [run-id run-ids]
      (authz/check! :signal/deliver (authz/run-ids ds run-id)))
    (doseq [t starts]
      (authz/check! :run/start {:definition-key (:key t)}))))

(defn signal!
  "See the namespace doc. {:name :execution-id (text) :variables {name typed}}; returns
   [{:run-id :op-id}] for the runs woken or started."
  [svc {:keys [name execution-id variables]}]
  (into []
        (comp (remove nil?) (map #(select-keys % [:run-id :op-id])))
        (if execution-id
          (let [sub (resolve-step svc name execution-id)]
            (check-targets! svc [(:run-id sub)] nil)
            [(deliver-run! svc name variables (:run-id sub) (:step-id sub))])
          (let [subs (correlate/subscriptions svc :signal-subscription {"signalName" name})
                runs (distinct (map :run-id subs))
                starts (correlate/start-targets svc :signal name)]
            (check-targets! svc runs starts)
            (concat (mapv #(deliver-run! svc name variables % nil) runs)
                    (mapv #(correlate/start-run! svc % nil variables) starts))))))

;;; Conditions

(defn- holds?
  [languages {:keys [element]} vars]
  (let [ev (:event element)]
    (when (or (nil? (:variable-name ev)) (contains? vars (:variable-name ev)))
      (try (expr/condition (:condition ev) {:vars (update-vals vars expr/value->plain) :languages languages})
           (catch clojure.lang.ExceptionInfo e
             (let [m (::expr/error (ex-data e))]
               (cond (nil? m) (throw e)
                     (str/starts-with? m "EL error: unresolved identifier") false
                     :else (fail :condition/failed m))))))))

(defn evaluate-conditions!
  "{:variables {name typed} :business-key :definition-id uuid :definition-text}; returns the start results, as
   {:type :start :run-id :definition-id :key :version :business-key :ended?}."
  [svc {:keys [variables business-key definition-id definition-text]}]
  (let [defs (correlate/active-definitions svc definition-id)
        _ (when (and definition-id (empty? defs)
                     (empty? (:items (q/fetch! (:ds svc) (:engine svc)
                                                      {:entity :process-definition
                                                       :filter {"processDefinitionId" (id/uuid->text definition-id)}}))))
            (fail :condition/not-found
                  (str "no deployed process definition found with id '" definition-text
                       "': processDefinition is null")))
        targets (correlate/start-events svc :conditional defs)]
    (when (empty? targets)
      (fail :condition/no-start "ENGINE-13043 No subscriptions were found during evaluation of the conditional start events."))
    (doseq [t targets]
      (authz/check! :run/start {:definition-key (:key t)}))
    (vec (for [t targets
               :when (holds? (:languages svc) t variables)]
           (correlate/start-result t business-key (correlate/start-run! svc t business-key variables))))))
