;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.migration
  "Process instance migration (Camunda 7.24): POST /migration/generate, /validate and /execute.
   `plan`, `validate-plan` and `migrate` are the reusable core for the asynchronous variant."
  (:require [wf.engine.migrate :as migrate]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.modification :as modification]
            [wf.id :as id]
            [wf.service.definition :as definition]
            [wf.service.instance :as instance]))

(defn- present
  [x]
  (when (and (some? x) (not= "" x)) x))

(defn- definition-of
  "Definition row of an id text; Camunda's 400 when it is missing or unknown."
  [svc side text]
  (when-not (present text)
    (dto/bad-request (str side " process definition id is null")))
  (or (definition/get-definition (:definitions svc) text)
      (dto/bad-request (str "ENGINE-23008 " side " process definition with id '" text
                            "' does not exist"))))

(defn- row-text
  [{:keys [model-key version definition-id]}]
  (id/definition-text model-key version definition-id))

(defn- models
  [{:keys [instances]} source target]
  [(migrate/expand (instance/definition-model instances (:definition-id source)))
   (migrate/expand (instance/definition-model instances (:definition-id target)))])

(defn- ins->dto
  [{:keys [source target update-event-trigger?]}]
  {:sourceActivityIds [source] :targetActivityIds [target]
   :updateEventTrigger (boolean update-event-trigger?)})

(defn- dto->ins
  [{:keys [sourceActivityIds targetActivityIds updateEventTrigger]}]
  (when-not (and (seq sourceActivityIds) (seq targetActivityIds))
    (dto/fail 500 "ProcessEngineException" "Index 0 out of bounds for length 0" 0))
  (cond-> {:source (first sourceActivityIds) :target (first targetActivityIds)}
    (vars/flag updateEventTrigger) (assoc :update-event-trigger? true)))

(defn- texts
  [source target]
  {:source (row-text source) :target (row-text target)})

(defn generate
  "The migration plan DTO of a generation request."
  [svc {:keys [sourceProcessDefinitionId targetProcessDefinitionId updateEventTriggers variables]}]
  (let [source (definition-of svc "Source" sourceProcessDefinitionId)
        target (definition-of svc "Target" targetProcessDefinitionId)
        [sm tm] (models svc source target)]
    {:sourceProcessDefinitionId sourceProcessDefinitionId
     :targetProcessDefinitionId targetProcessDefinitionId
     :instructions (mapv ins->dto (migrate/generate sm tm (vars/flag updateEventTriggers)
                                                    (texts source target)))
     :variables (not-empty (update-vals variables #(merge {:valueInfo {}} %)))}))

(defn- variable-reports
  [variables]
  (into {}
        (keep (fn [[k v]]
                (when (and (map? v)
                           (= "application/x-java-serialized-object"
                              (get-in v [:valueInfo :serializationDataFormat])))
                  [k (assoc v :failures [(str "Cannot set variable with name " (name k)
                                              ". Java serialization format is prohibited")])])))
        variables))

(defn validate-plan
  "{:source :target :instructions :reports :variable-reports} of a plan DTO; reports lists only
   the failing instructions."
  [svc {:keys [sourceProcessDefinitionId targetProcessDefinitionId instructions variables]}]
  (let [source (definition-of svc "Source" sourceProcessDefinitionId)
        target (definition-of svc "Target" targetProcessDefinitionId)
        [sm tm] (models svc source target)
        plan (mapv dto->ins instructions)]
    {:source source :target target :plan plan
     :reports (filterv (comp seq :failures) (migrate/validate sm tm plan (texts source target)))
     :variable-reports (variable-reports variables)}))

(defn- report-dto
  [{:keys [reports variable-reports]}]
  {:instructionReports (mapv (fn [{:keys [instruction failures]}]
                               {:instruction (ins->dto instruction) :failures failures})
                             reports)
   :variableReports variable-reports})

(defn- options
  [{:keys [skipCustomListeners skipIoMappings]}]
  (cond-> {}
    (vars/flag skipCustomListeners) (assoc :skip-custom-listeners? true)
    (vars/flag skipIoMappings) (assoc :skip-io-mappings? true)))

(defn- instance-report
  [run-text {:keys [instances]}]
  (let [one (fn [{:keys [step-id process-step transition?]}]
              (cond-> {:migrationInstruction nil
                       :sourceScopeId process-step
                       :failures ["There is no migration instruction for this instance's activity"]}
                transition? (assoc :transitionInstanceId (id/uuid->text step-id))
                (not transition?) (assoc :activityInstanceId (id/activity-text process-step step-id))))
        {transitions true activities false} (group-by (comp boolean :transition?) instances)]
    {:processInstanceId run-text :failures []
     :activityInstanceValidationReports (mapv one activities)
     :transitionInstanceValidationReports (mapv one transitions)}))

(defn migrate
  "Migrates one run by a validated plan {:source :target :plan}; Camunda's errors as thrown by
   dto/fail."
  [{:keys [instances]} [run-text run-id] {:keys [source target plan]} body variables actor]
  (let [current (instance/run-definition instances run-id)]
    (when-not current
      (dto/fail 500 "ProcessEngineException"
                (str "ENGINE-23003 Process instance '" run-text
                     "' cannot be migrated. The process instance does not exist")
                0))
    (when-not (= current (:definition-id source))
      (let [text (:text (get (instance/definition-info instances [current]) current))]
        (dto/fail 500 "ProcessEngineException"
                  (str "ENGINE-23002 Process instance '" run-text "' cannot be migrated. Its process "
                       "definition '" text "' does not match the source process definition of the "
                       "migration plan '" (row-text source) "'")
                  0)))
    (try
      (instance/migrate! instances run-id
                         (cond-> (assoc (options body)
                                        :target-definition-id (:definition-id target)
                                        :instructions plan :actor actor)
                           (seq variables) (assoc :variables (vars/decode variables))))
      (catch clojure.lang.ExceptionInfo e
        (let [{:keys [type status error-type report]} (ex-data e)]
          (case type
            :engine/modification
            (dto/fail status error-type (ex-message e) 0 (when report {:validationReport (instance-report run-text report)}))
            :engine/suspended (dto/fail 400 "SuspendedEntityInteractionException"
                                        (str "ENGINE-03043 Execution with id '" run-text "' is suspended.")
                                        0)
            (throw e)))))))

(defn- generate-handler
  [svc]
  (fn [req] (dto/ok (generate svc (dto/body req)))))

(defn- validate-handler
  [svc]
  (fn [req] (dto/ok (report-dto (validate-plan svc (dto/body req))))))

(defn- execute-handler
  [svc]
  (fn [req]
    (let [{:keys [migrationPlan processInstanceIds processInstanceQuery] :as body} (dto/body req)
          _ (when-not migrationPlan (dto/fail 500 "NullPointerException" nil 0))
          checked (validate-plan svc migrationPlan)]
      (when (seq (:reports checked))
        (dto/fail 400 "MigrationPlanValidationException"
                  (migrate/invalid-message (row-text (:source checked)) (row-text (:target checked))
                                           (:reports checked))
                  0 {:validationReport (report-dto checked)}))
      (let [ids (distinct (concat (map (juxt identity id/text->uuid) processInstanceIds)
                                  (map (juxt id/uuid->text identity)
                                       (when (seq processInstanceQuery)
                                         (modification/query-ids svc processInstanceQuery)))))]
        (when-not (seq ids)
          (dto/fail 400 "BadUserRequestException"
                    "Process instance ids cannot empty: process instance ids is empty" 0))
        (doseq [u ids]
          (migrate svc u checked body (:variables migrationPlan) (dto/actor req)))
        dto/no-content))))

(defn routes
  "Route data for /migration (the asynchronous variant is added by the batch resource)."
  [svc]
  ["/migration"
   ["/generate" {:post {:handler (generate-handler svc)}}]
   ["/validate" {:post {:handler (validate-handler svc)}}]
   ["/execute" {:post {:handler (execute-handler svc)}}]])
