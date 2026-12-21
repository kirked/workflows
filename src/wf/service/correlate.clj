;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.correlate
  "Message correlation (DESIGN 8.1; Camunda 7.24 MessageCorrelationBuilder), over subscription rows
   (wf.query :message-subscription) and the command service.

   Like Camunda, waiting executions are tried first; only when none match is the message a start
   message, which then ignores correlation keys and the instance id and gives the new run the
   business key. Start messages and signals match the start subscriptions of definitions that are
   not suspended (see wf.service.deploy); conditional start events are read from the models.

   Service (`service`): {:ds :kind :command} where :command is a wf.service.command service.

   `correlate!` takes
     :name :business-key :run-id (uuid) :run-id-text :correlation-keys {name typed}
     :local-keys {name typed} :variables {name typed} :all? :variables-in-result? :without-tenant?
   and returns {:results [...]}, each
     {:type :execution :run-id :step-id :variables}
     {:type :start :run-id :definition-id :key :version :business-key :ended? :variables}
   Failures are ex-info with :type :correlate/mismatch (Camunda's 400 text in the message) or
   :correlate/invalid."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.authz.context :as authz]
            [wf.engine.evolve :as evolve]
            [wf.engine.expr :as expr]
            [wf.id :as id]
            [wf.query :as q]
            [wf.service.command :as cmd]
            [wf.store.events :as events]))

(defn service
  [{:keys [kind] :as cfg}]
  (assoc cfg :engine (q/engine kind) :models (atom {})))

(defn- fail
  [type msg & {:as data}]
  (throw (ex-info msg (assoc data :type type))))

(defn- fetch
  [{:keys [ds engine]} spec]
  (:items (q/fetch! ds engine spec)))

;;; Definitions and their start events

(defn- model
  [{:keys [ds command models]} definition-id]
  (or (@models definition-id)
      (let [m ((:load-model command) ds definition-id)]
        (swap! models assoc definition-id m)
        m)))

(defn active-definitions
  "Latest active version of each process definition; compat rows."
  [svc & [definition-id]]
  (fetch svc {:entity :process-definition
              :filter (if definition-id
                        {"processDefinitionId" (id/uuid->text definition-id) "active" true}
                        {"latestVersion" true "active" true})
              :sort [{:by "key" :order "asc"}]}))

(defn start-events
  "[{:definition-id :key :version :element}] of the none-subprocess start events of `kind` in the
   given definition rows."
  [svc kind defs]
  (vec (for [d defs
             :let [did (id/text->uuid (:id d))
                   m (model svc did)]
             e (sort-by :loc (vals (:elements m)))
             :when (and (= :start-event (:type e)) (= (:model/key m) (:scope e))
                        (= kind (get-in e [:event :kind])))]
         {:definition-id did :key (:key d) :version (:version d) :element e})))

(defn start-targets
  "Targets for start-run! of the start subscriptions of `kind` (:message :signal) with the name,
   suspended definitions left out."
  [{:keys [ds]} kind event-name]
  (mapv (fn [r] {:definition-id (:definition_id r) :key (:model_key r) :version (:version r)
                 :element {:id (:process_step_id r)}})
        (jdbc/execute! ds [(str "SELECT s.definition_id, s.process_step_id, d.model_key, d.version"
                                " FROM wf.subscriptions s"
                                " JOIN wf.definitions d ON d.definition_id = s.definition_id"
                                " WHERE s.run_id IS NULL AND s.kind = ? AND s.name = ?"
                                " AND NOT d.suspended AND NOT d.hidden"
                                " ORDER BY d.model_key, s.process_step_id")
                           (name kind) event-name]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn start-run!
  "Starts a run of the definition at the start event; returns the command result."
  [{:keys [command]} {:keys [definition-id element]} business-key variables]
  (cmd/execute! command nil
                (cond-> {:type :run/start :definition-id definition-id :start-element (:id element)}
                  business-key (assoc :business-key business-key)
                  (seq variables) (assoc :variables variables))))

(defn start-result
  [{:keys [key version definition-id] :as target} business-key r]
  {:type :start :run-id (:run-id r) :op-id (:op-id r) :definition-id definition-id :key key :version version
   :business-key business-key
   :ended? (boolean (#{:completed :canceled :failed} (:run/status (:state r))))})

;;; Variables

(defn run-variables
  "Process instance variables of a run, as {name typed}."
  [{:keys [ds command]} run-id]
  (let [st (:store command)]
    (if-let [{:keys [period]} (events/find-run st ds run-id)]
      (let [vs (reduce evolve/evolve-variables {} (events/stream-events st ds period run-id))]
        (update-vals (get vs run-id) :value))
      {})))

(defn- with-vars
  [svc result want?]
  (cond-> result want? (assoc :variables (run-variables svc (:run-id result)))))

(defn- var-cond
  [name t]
  (let [x (expr/value->plain t)]
    (when-not (or (nil? x) (string? x) (boolean? x) (number? x) (inst? x))
      (fail :correlate/invalid (str "Correlation key '" name "' of type " (clojure.core/name (:type t))
                                    " is not supported")))
    {:name name :operator "eq" :value x}))

;;; Matching

(defn subscriptions
  "Subscription rows of an entity (:message-subscription or :signal-subscription) with their ids
   as uuids, oldest first. Start subscriptions (no run) are left out."
  [svc entity filter]
  (->> (fetch svc {:entity entity :filter filter :sort [{:by "created" :order "asc"}]})
       (keep (fn [r]
               (when (:processInstanceId r)
                 (assoc r :run-id (id/text->uuid (:processInstanceId r))
                        :step-id (id/text->uuid (:executionId r))))))))

(defn- runs-with
  "Subset of run ids whose process instance variables equal all of keys."
  [svc run-ids keys]
  (let [conds (mapv (fn [[n t]] (var-cond n t)) keys)]
    (into #{}
          (mapcat (fn [ids]
                    (map #(id/text->uuid (:id %))
                         (fetch svc {:entity :process-instance
                                     :filter {"processInstanceIds" (mapv id/uuid->text ids)
                                              "variables" conds}}))))
          (partition-all 500 run-ids))))

(defn- steps-with
  "Subset of step ids whose own variables equal all of keys."
  [svc step-ids keys]
  (reduce (fn [acc [n t]]
            (if (empty? acc)
              acc
              (set (map #(id/text->uuid (:executionId %))
                        (fetch svc {:entity :variable-instance
                                    :filter {"executionIdIn" (mapv id/uuid->text acc)
                                             "variableValues" [(var-cond n t)]}})))))
          (set step-ids) keys))

(defn- waiting
  [svc {:keys [name business-key run-id correlation-keys local-keys]}]
  (let [subs (subscriptions svc :message-subscription
                            (cond-> {"messageName" name}
                              business-key (assoc "businessKey" business-key)
                              run-id (assoc "processInstanceId" (id/uuid->text run-id))))
        subs (if (and (seq subs) (seq correlation-keys))
               (let [ok (runs-with svc (distinct (map :run-id subs)) correlation-keys)]
                 (filter #(ok (:run-id %)) subs))
               subs)]
    (if (and (seq subs) (seq local-keys))
      (let [ok (steps-with svc (map :step-id subs) local-keys)]
        (filter #(ok (:step-id %)) subs))
      subs)))

;;; Camunda's texts

(defn- show-keys
  [m]
  (if (empty? m)
    "null"
    (str "{\n"
         (apply str (for [[k t] m]
                      (str "  " k " => Untyped value '" (expr/value->plain t) "', isTransient = false\n")))
         "}")))

(defn- correlation-set
  [{:keys [business-key run-id-text correlation-keys local-keys without-tenant?]}]
  (str "CorrelationSet [businessKey=" (or business-key "null") ", processInstanceId=" (or run-id-text "null")
       ", processDefinitionId=null, correlationKeys=" (show-keys correlation-keys)
       ", localCorrelationKeys=" (show-keys local-keys)
       ", tenantId=null, isTenantIdSet=" (boolean without-tenant?) ", isExecutionsOnly=false]"))

(defn- none!
  [name]
  (fail :correlate/mismatch
        (str "Cannot correlate message '" name "': No process definition or execution matches the parameters")))

(defn- many!
  [req what n]
  (fail :correlate/mismatch
        (str "ENGINE-13031 Cannot correlate a message with name '" (:name req) "' to a single " what
             ". " n " " what "s match the correlation keys: " (correlation-set req))))

;;; Delivery

(defn- deliver!
  [{:keys [command] :as svc} {:keys [name variables variables-in-result?]} sub]
  (try
    (let [r (cmd/execute! command (:run-id sub)
                          (cond-> {:type :message/correlate :name name :step-id (:step-id sub)}
                            (seq variables) (assoc :variables variables)))]
      (with-vars svc {:type :execution :run-id (:run-id sub) :step-id (:step-id sub) :op-id (:op-id r)}
        variables-in-result?))
    (catch clojure.lang.ExceptionInfo e
      (if (#{:engine/no-such-subscription :command/run-ended :command/not-found} (:type (ex-data e)))
        nil
        (throw e)))))

(defn- start!
  [svc {:keys [business-key variables variables-in-result?]} target]
  (let [r (start-run! svc target business-key variables)]
    (with-vars svc (start-result target business-key r) variables-in-result?)))

(defn- check-delivery!
  [{:keys [ds]} subs]
  (when authz/*authz*
    (doseq [run-id (distinct (map :run-id subs))]
      (authz/check! :message/correlate (authz/run-ids ds run-id)))))

(defn- check-starts!
  [targets]
  (doseq [t targets]
    (authz/check! :run/start {:definition-key (:key t)})))

(defn correlate!
  "See the namespace doc."
  [svc {:keys [name all?] :as req}]
  (let [subs (waiting svc req)]
    (cond
      (seq subs)
      (if (do (check-delivery! svc subs) all?)
        {:results (vec (keep #(deliver! svc req %) subs))}
        (if (> (count subs) 1)
          (many! req "execution" (count subs))
          (if-let [r (deliver! svc req (first subs))]
            {:results [r]}
            (none! name))))

      :else
      (let [targets (start-targets svc :message name)]
        (cond
          (empty? targets) (if all? {:results []} (none! name))
          (and (not all?) (> (count targets) 1)) (many! req "process definition" (count targets))
          :else (let [targets (if all? targets [(first targets)])]
                  (check-starts! targets)
                  {:results (mapv #(start! svc req %) targets)}))))))
