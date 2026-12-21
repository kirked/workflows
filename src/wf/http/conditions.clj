;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.conditions
  "POST /condition (Camunda 7.24 evaluate start conditions) over wf.service.signal.
   Mounted under an engine prefix with `routes`, which needs a service map with :ds :kind :command.
   Differences from Camunda: tenantId is refused (400); an expression failure is a 500
   ProcessEngineException with this engine's own message text."
  (:require [wf.http.errors :as errors]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.service.correlate :as correlate]
            [wf.service.signal :as signal]))

(defn- wrap-errors
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (case (:type (ex-data e))
          :http/variable (errors/error-response 400 (:error-type (ex-data e)) (ex-message e) nil)
          :correlate/invalid (errors/error-response 400 "InvalidRequestException" (ex-message e) nil)
          (:condition/no-start :condition/failed)
          (errors/error-response 500 "ProcessEngineException" (ex-message e) 0)
          :condition/not-found (errors/error-response 400 "NotFoundException" (ex-message e) 0)
          (throw e))))))

(defn- instance-dto
  [{:keys [run-id definition-id key version business-key ended?]}]
  {:links [] :id (id/uuid->text run-id)
   :definitionId (id/definition-text key version definition-id)
   :definitionKey key :businessKey business-key :caseInstanceId nil :ended ended? :suspended false
   :tenantId nil})

(defn- handler
  [svc]
  (fn [req]
    (let [b (or (:body-params req) {})]
      (if (and (:tenantId b) (vars/flag (:withoutTenantId b)))
        (errors/error-response 400 "InvalidRequestException"
                               "Parameter 'tenantId' cannot be used together with parameter 'withoutTenantId'." nil)
        (do (vars/refuse-tenant! (:tenantId b))
            {:status 200
             :body (mapv instance-dto
                         (signal/evaluate-conditions!
                          svc {:variables (vars/decode (:variables b))
                               :business-key (:businessKey b)
                               :definition-id (some-> (:processDefinitionId b) id/parse-definition :id)
                               :definition-text (:processDefinitionId b)}))})))))

(defn routes
  "Reitit route data for POST /condition below `prefix`; `svc` needs :ds :kind :command."
  [svc prefix]
  (let [svc (correlate/service (select-keys svc [:ds :kind :command]))]
    [prefix {:middleware [wrap-errors]}
     ["/condition" {:post {:handler (handler svc)}}]]))
