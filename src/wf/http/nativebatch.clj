;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.nativebatch
  "The native command :batch/create (DESIGN 8.4): one batch of a type over the ids it names. The
   batch machinery is that of the compatible API (wf.http.batch), whose runner reads a JSON
   configuration in Camunda's request shape; `spec` translates the native fields into it."
  (:require [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.schema.event :as ev]
            [wf.schema.value :as v]))

(def ^:private Definition
  [:and
   [:map {:closed true}
    [:id {:optional true} :uuid]
    [:key {:optional true} :string]
    [:version {:optional true} [:int {:min 1}]]]
   [:fn {:error/message "needs :id or :key"} #(boolean (or (:id %) (:key %)))]])

(def ^:private Vars
  [:map-of :string
   [:and v/Input [:fn {:error/message "files are not allowed in a batch"} #(not= :file (:type %))]]])

(def ^:private skips
  [[:skip-custom-listeners? {:optional true} :boolean]
   [:skip-io-mappings? {:optional true} :boolean]])

(defn- variant
  [t ids-doc & fields]
  [t (into [:map {:closed true} [:command [:= :batch/create]] [:kind [:= t]]
            [:ids {:description ids-doc} [:vector {:min 1} :uuid]]]
           fields)])

(def removal-fields
  [[:removal-time {:optional true} inst?]
   [:clear? {:optional true} :boolean]
   [:hierarchical? {:optional true} :boolean]])

(def Create
  "Variants by :kind; :ids are of the things the type works on."
  [:multi {:dispatch :kind}
   (variant :run-cancel "runs" [:reason {:optional true} :string])
   (variant :run-suspension "runs" [:suspended :boolean])
   (apply variant :run-modify "runs"
          [:instructions [:vector {:min 1} ev/ModifyInstruction]]
          [:annotation {:optional true} [:maybe :string]]
          skips)
   (apply variant :run-migrate "runs"
          [:source-definition Definition]
          [:target-definition Definition]
          [:instructions [:vector {:min 1}
                          [:map {:closed true}
                           [:source :string] [:target :string]
                           [:update-event-trigger? {:optional true} :boolean]]]]
          [:variables {:optional true} Vars]
          skips)
   (apply variant :run-restart "finished runs"
          [:definition Definition]
          [:instructions [:vector {:min 1} ev/ModifyInstruction]]
          [:initial-variables? {:optional true} :boolean]
          [:without-business-key? {:optional true} :boolean]
          skips)
   (variant :job-retries "jobs" [:retries [:int {:min 0 :max 100}]])
   (variant :external-task-retries "external tasks" [:retries [:int {:min 0 :max 100}]])
   (variant :variables-set "runs" [:variables Vars])
   (variant :message-correlate "runs" [:name :string] [:variables {:optional true} Vars])
   (variant :history-run-delete "finished runs")
   (variant :history-decision-delete "decision evaluations")
   (apply variant :removal-time-runs "finished runs" removal-fields)
   (apply variant :removal-time-decisions "decision evaluations" removal-fields)
   (apply variant :removal-time-batches "ended batches" removal-fields)])

(def types (mapv first (drop 2 Create)))

(def ^:private stored-type
  {:run-cancel "instance-deletion"
   :run-suspension "instance-update-suspension-state"
   :run-modify "instance-modification"
   :run-migrate "instance-migration"
   :run-restart "instance-restart"
   :job-retries "set-job-retries"
   :external-task-retries "set-external-task-retries"
   :variables-set "set-variables"
   :message-correlate "correlate-message"
   :history-run-delete "historic-instance-deletion"
   :history-decision-delete "historic-decision-instance-deletion"
   :removal-time-runs "process-set-removal-time"
   :removal-time-decisions "decision-set-removal-time"
   :removal-time-batches "batch-set-removal-time"})

(defn- instruction
  "An instruction in the shape of Camunda's modification DTO."
  [{:keys [kind element-id flow-id ancestor step-id transition? cancel-new? variables local-variables]}]
  (let [vs (merge (vars/encode variables)
                  (update-vals (vars/encode local-variables) #(assoc % :local true)))
        start (fn [m]
                (cond-> (merge m (when ancestor {:ancestorActivityInstanceId (id/uuid->text ancestor)}))
                  (seq vs) (assoc :variables vs)))]
    (case kind
      :start-before (start {:type "startBeforeActivity" :activityId element-id})
      :start-after (start {:type "startAfterActivity" :activityId element-id})
      :start-transition (start {:type "startTransition" :transitionId flow-id})
      :cancel-all (cond-> {:type "cancel" :activityId element-id}
                    cancel-new? (assoc :cancelCurrentActiveActivityInstances true))
      :cancel (if transition?
                {:type "cancel" :transitionInstanceId (id/uuid->text step-id)}
                {:type "cancel" :activityInstanceId (id/uuid->text step-id)}))))

(defn- flags
  [{:keys [skip-custom-listeners? skip-io-mappings?]}]
  (cond-> {}
    skip-custom-listeners? (assoc :skipCustomListeners true)
    skip-io-mappings? (assoc :skipIoMappings true)))

(defn- removal
  [{:keys [removal-time clear? hierarchical?]}]
  (cond-> {}
    removal-time (assoc :absoluteRemovalTime (str (coerce/->instant removal-time)))
    clear? (assoc :clearedRemovalTime true)
    hierarchical? (assoc :hierarchical true)))

(defn spec
  "{:type :items :config} for batch/create of the command `c`. `definition-text` turns a
   definition reference into the text of its id."
  [{:keys [kind ids] :as c} definition-text]
  {:type (stored-type kind)
   :items (mapv id/uuid->text ids)
   :config
   (case kind
     :run-cancel (cond-> {} (:reason c) (assoc :deleteReason (:reason c)))
     :run-suspension {:suspended (boolean (:suspended c))}
     :run-modify (cond-> (merge (flags c) {:instructions (mapv instruction (:instructions c))})
                   (:annotation c) (assoc :annotation (:annotation c)))
     :run-migrate (merge (flags c)
                         {:migrationPlan
                          (cond-> {:sourceProcessDefinitionId (definition-text (:source-definition c))
                                   :targetProcessDefinitionId (definition-text (:target-definition c))
                                   :instructions (mapv (fn [{:keys [source target update-event-trigger?]}]
                                                         {:sourceActivityIds [source] :targetActivityIds [target]
                                                          :updateEventTrigger (boolean update-event-trigger?)})
                                                       (:instructions c))}
                            (seq (:variables c)) (assoc :variables (vars/encode (:variables c))))})
     :run-restart (cond-> (merge (flags c) {:definitionId (definition-text (:definition c))
                                            :instructions (mapv instruction (:instructions c))})
                    (:initial-variables? c) (assoc :initialVariables true)
                    (:without-business-key? c) (assoc :withoutBusinessKey true))
     (:job-retries :external-task-retries) {:retries (:retries c)}
     :variables-set {:variables (vars/encode (:variables c))}
     :message-correlate (cond-> {:messageName (:name c)}
                          (seq (:variables c)) (assoc :variables (vars/encode (:variables c))))
     (:history-run-delete :history-decision-delete) {}
     (:removal-time-runs :removal-time-decisions :removal-time-batches) (removal c))})
