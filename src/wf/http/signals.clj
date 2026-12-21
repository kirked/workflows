;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.signals
  "POST /signal (Camunda 7.24 throw signal) over wf.service.signal.
   Mounted under an engine prefix with `routes`, which needs a service map with :ds :kind :command.
   Differences from Camunda: tenantId is refused (400) where Camunda ignores a tenant that has no
   match; delivery is one transaction per run, not one in all."
  (:require [clojure.string :as str]
            [wf.http.errors :as errors]
            [wf.http.eventvars :as vars]
            [wf.service.correlate :as correlate]
            [wf.service.signal :as signal]))

(defn- bad-request
  [type msg]
  (errors/error-response 400 type msg 0))

(defn- wrap-errors
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (case (:type (ex-data e))
          :http/variable (errors/error-response 400 (:error-type (ex-data e)) (ex-message e) nil)
          :correlate/invalid (errors/error-response 400 "InvalidRequestException" (ex-message e) nil)
          :signal/not-found (errors/error-response 500 "NullValueException" (ex-message e) 0)
          :signal/not-subscribed (errors/error-response 500 "RestException" (ex-message e) 0)
          (throw e))))))

(defn- handler
  [svc]
  (fn [req]
    (let [b (or (:body-params req) {})
          name (:name b)
          execution-id (:executionId b)]
      (cond
        (nil? name) (errors/error-response 400 "InvalidRequestException" "No signal name given" nil)
        (and execution-id (not (str/blank? (:tenantId b))))
        (bad-request "BadUserRequestException"
                     "ENGINE-13027 Cannot specify a tenant-id when deliver a signal to a single execution.")
        :else
        (do (vars/refuse-tenant! (:tenantId b))
            (signal/signal! svc {:name name :execution-id execution-id
                                 :variables (vars/decode (:variables b))})
            {:status 204})))))

(defn routes
  "Reitit route data for POST /signal below `prefix`; `svc` needs :ds :kind :command."
  [svc prefix]
  (let [svc (correlate/service (select-keys svc [:ds :kind :command]))]
    [prefix {:middleware [wrap-errors]}
     ["/signal" {:post {:handler (handler svc)}}]]))
