;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.errors
  "Camunda-style error bodies: {type, message, code}."
  (:require [com.brunobonacci.mulog :as mu]
            [reitit.coercion :as coercion]
            [wf.authz.context :as authz]))

(defn error-response
  [status type message code]
  {:status  status
   :headers {"Content-Type" "application/json"}
   :body    {:type type :message message :code code}})

(defn http-error
  "Exception carrying the status and Camunda exception name to report."
  ([status type message] (http-error status type message 0))
  ([status type message code]
   (ex-info message {:wf.http/status status :wf.http/type type :wf.http/code code})))

(defn- unexpected
  [ex]
  (mu/log ::unhandled-error :exception ex)
  (error-response 500 "RestException" "Internal error" 0))

(defn- invalid-request
  [ex]
  (error-response 400 "InvalidRequestException"
                  (str "Cannot process request: invalid "
                       (some-> ex ex-data :in first name))
                  0))

(defn denied
  "Camunda's 403 body for an :authz/denied exception."
  [ex]
  (let [{:keys [user-id missing]} (ex-data ex)
        entry (fn [{:keys [permission resource id]}]
                {:permissionName (authz/permission-name permission)
                 :resourceName (authz/resource-name resource)
                 :resourceId id})
        one (when (= 1 (count missing)) (entry (first missing)))]
    (assoc-in (error-response 403 "AuthorizationException" (ex-message ex) 0)
              [:body]
              {:type "AuthorizationException" :message (ex-message ex) :code 0 :userId user-id
               :resourceName (:resourceName one) :resourceId (:resourceId one)
               :permissionName (:permissionName one)
               :missingAuthorizations (mapv entry missing)})))

(defn- ->response
  [ex]
  (let [{:wf.http/keys [status type code] t :type} (ex-data ex)]
    (cond
      status                          (error-response status type (ex-message ex) (or code 0))
      (= t :authz/denied)             (denied ex)
      (= t :request/too-large)        (error-response 413 "InvalidRequestException" (ex-message ex) 0)
      ;; a called run's end reaching a suspended caller
      (= t :engine/suspended)         (error-response 400 "RestException" (ex-message ex) 0)
      (= t ::coercion/request-coercion) (invalid-request ex)
      :else                           (unexpected ex))))

(defn middleware
  "Turn exceptions into Camunda-style error responses."
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch Throwable ex (->response ex)))))

(def default-responses
  (letfn [(resp [status type msg] (fn [_] (error-response status type msg 0)))]
    {:not-found          (resp 404 "RestException" "No matching resource found")
     :method-not-allowed (resp 405 "RestException" "Method not allowed")
     :not-acceptable     (resp 406 "RestException" "Not acceptable")}))
