;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.restart
  "Restart of finished process instances (Camunda 7.24): POST /process-definition/{id}/restart.
   `restart` is the reusable core (the asynchronous variant shares it): it validates in Camunda's
   order, starts one new run per finished run and returns [{:run-id :restarted-from}]."
  (:require [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.history :as history]
            [wf.http.modification :as modification]
            [wf.id :as id]
            [wf.service.definition :as definition]
            [wf.service.instance :as instance]))

(defn instructions
  "Engine instructions of a restart body: a cancel is ignored, as in Camunda; a missing list is
   Camunda's NullPointerException."
  [{:keys [instructions]}]
  (when (nil? instructions)
    (dto/fail 500 "NullPointerException"
              "Cannot invoke \"java.util.List.iterator()\" because \"this.instructions\" is null" nil))
  (let [ins (modification/instructions {:instructions (remove #(= "cancel" (:type %)) instructions)})]
    (when (empty? ins)
      (dto/bad-request "Restart instructions cannot be empty: instructions is empty"))
    ins))

(defn run-ids
  "Distinct ids of processInstanceIds and the historicProcessInstanceQuery."
  [svc {:keys [processInstanceIds historicProcessInstanceQuery]}]
  (when (some nil? processInstanceIds)
    (dto/bad-request "Process instance ids cannot be null: Process instance ids contains null value"))
  (let [ids (distinct (concat (map id/text->uuid processInstanceIds)
                              (when (map? historicProcessInstanceQuery)
                                (history/process-instance-ids svc historicProcessInstanceQuery))))]
    (when (empty? ids) (dto/bad-request "processInstanceIds is empty"))
    ids))

(defn- engine-error
  [e]
  (let [{:keys [status error-type]} (ex-data e)]
    (dto/fail status (if (= "NotValidException" error-type) "InvalidRequestException" error-type)
              (ex-message e) 0)))

(defn restart
  "Restarts the finished runs of the body for the definition with this id text. Camunda's errors
   are thrown by dto/fail."
  [{:keys [instances definitions] :as svc} definition-text body actor]
  (let [ins (instructions body)
        ids (run-ids svc body)
        definition (or (definition/get-definition definitions definition-text)
                       (dto/bad-request (str "no deployed process definition found with id '"
                                             definition-text "': processDefinition is null")))]
    (try
      (instance/restart! instances definition ids
                         {:instructions ins :actor actor
                          :initial-variables? (vars/flag (:initialVariables body))
                          :without-business-key? (vars/flag (:withoutBusinessKey body))
                          :skip-custom-listeners? (vars/flag (:skipCustomListeners body))
                          :skip-io-mappings? (vars/flag (:skipIoMappings body))})
      (catch clojure.lang.ExceptionInfo e
        (let [{:keys [type id definition-id]} (ex-data e)]
          (case type
            :instance/restart-missing
            (dto/bad-request "Historic process instance cannot be found: historicProcessInstanceId is null")
            :instance/restart-active
            (dto/fail 500 "ProcessEngineException"
                      (str "ENGINE-13040 Historic process instance '" (id/uuid->text id)
                           "' cannot be restarted. It is not completed or terminated.")
                      0)
            :instance/restart-definition
            (dto/fail 500 "ProcessEngineException"
                      (str "ENGINE-13039 Historic process instance '" (id/uuid->text id)
                           "' cannot be restarted. Its process definition '"
                           (:text (definition/get-definition definitions (id/uuid->text definition-id)))
                           "' does not match given process definition '" (:text definition) "'")
                      0)
            :instance/definition-suspended
            (dto/bad-request (str "ENGINE-03043 Process Definition with id '" (:text definition)
                                  "' is suspended."))
            :engine/modification (engine-error e)
            (throw e)))))))

(defn- handler
  [svc]
  (fn [req]
    (restart svc (dto/path req :id) (dto/body req) (dto/actor req))
    dto/no-content))

(defn routes
  "Route data below /process-definition/{id}."
  [svc]
  ["/restart" {:post {:handler (handler svc)}}])
