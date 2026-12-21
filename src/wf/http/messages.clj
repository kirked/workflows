;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.messages
  "POST /message (Camunda 7.24 correlate) over wf.service.correlate.
   Mounted under an engine prefix with `routes`, which needs a service map with :ds :kind :command.
   Differences from Camunda: tenantId is refused (400); processVariablesLocal and
   processVariablesToTriggeredScope are set as process variables (DESIGN 8.2); the error for a
   failed correlation has Camunda's type RestException and the exception name in the message."
  (:require [wf.http.errors :as errors]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.service.correlate :as correlate]))

(defn- bad-request
  [msg]
  (errors/error-response 400 "InvalidRequestException" msg nil))

(defn- wrap-errors
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (case (:type (ex-data e))
          :http/variable (errors/error-response 400 "InvalidRequestException"
                                                (cond->> (ex-message e)
                                                  (not (:tenant (ex-data e))) (str "Cannot deliver message: "))
                                                nil)
          :correlate/mismatch
          (errors/error-response 400 "RestException"
                                 (str "org.camunda.bpm.engine.MismatchingMessageCorrelationException: "
                                      (ex-message e))
                                 0)
          :correlate/invalid (bad-request (str "Cannot deliver message: " (ex-message e)))
          (throw e))))))

(defn- execution-dto
  [{:keys [run-id step-id]}]
  {:id (id/uuid->text step-id) :processInstanceId (id/uuid->text run-id) :ended true :tenantId nil})

(defn- instance-dto
  [{:keys [run-id definition-id key version business-key ended?]}]
  {:links [] :id (id/uuid->text run-id)
   :definitionId (id/definition-text key version definition-id)
   :businessKey business-key :caseInstanceId nil :ended ended? :suspended false :tenantId nil
   :definitionKey key})

(defn- result-dto
  [{:keys [type variables] :as r}]
  (cond-> {:resultType (if (= :execution type) "Execution" "ProcessDefinition")
           :execution (when (= :execution type) (execution-dto r))
           :processInstance (when (= :start type) (instance-dto r))}
    variables (assoc :variables (vars/encode variables))))

(defn- handler
  [svc]
  (fn [req]
    (let [b (or (:body-params req) {})
          name (:messageName b)
          result? (vars/flag (:resultEnabled b))]
      (cond
        (nil? name) (bad-request "No message name supplied")
        (and (:tenantId b) (vars/flag (:withoutTenantId b)))
        (bad-request "Parameter 'tenantId' cannot be used together with parameter 'withoutTenantId'.")
        (and (vars/flag (:variablesInResultEnabled b)) (not result?))
        (bad-request "Parameter 'variablesInResultEnabled' cannot be used without 'resultEnabled' set to true.")
        :else
        (do
          (vars/refuse-tenant! (:tenantId b))
          (let [run-text (:processInstanceId b)
                {:keys [results]}
                (correlate/correlate!
                 svc
                 {:name name :business-key (:businessKey b)
                  :run-id (some-> run-text id/text->uuid) :run-id-text run-text
                  :correlation-keys (vars/decode (:correlationKeys b))
                  :local-keys (vars/decode (:localCorrelationKeys b))
                  :variables (merge (vars/decode (:processVariables b))
                                    (vars/decode (:processVariablesLocal b))
                                    (vars/decode (:processVariablesToTriggeredScope b)))
                  :all? (vars/flag (:all b))
                  :without-tenant? (vars/flag (:withoutTenantId b))
                  :variables-in-result? (and result? (vars/flag (:variablesInResultEnabled b)))})]
            (if result?
              {:status 200 :body (mapv result-dto results)}
              {:status 204})))))))

(defn routes
  "Reitit route data for POST /message below `prefix`; `svc` needs :ds :kind :command."
  [svc prefix]
  (let [svc (correlate/service (select-keys svc [:ds :kind :command]))]
    [prefix {:middleware [wrap-errors]}
     ["/message" {:post {:handler (handler svc)}}]]))
