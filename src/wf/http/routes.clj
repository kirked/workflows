;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.routes
  "Ring handler. A pure function of its explicit dependencies map:
    :ready?        (fn [] bool), readiness; false once shutdown begins
    :deploy        wf.service.deploy service; mounts the deployment endpoints
    :auth          wf.auth.core authenticator; without it requests are anonymous
    :identity      wf.service.identity service; mounts the identity endpoints and enforces
                   authorization (wf.http.authz) on authenticated requests
    :authorize?    false turns enforcement off
    :compat?       mount the Camunda-compatible /engine-rest API (default false, as in the
                   service config :http :compat?)
    :extra-routes  reitit route data appended to the compatible API
    :external      wf.service.external/poller waking fetches; by default they only poll
    :sealer        wf.audit.sealer handle behind /api/status/seals; nil when off
    :max-body-bytes  largest request body (default wf.http.limits/default-max-bytes)"
  (:require [charred.api :as json]
            [clojure.string :as str]
            [reitit.coercion.malli :as malli]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as rrc]
            [wf.auth.core :as auth]
            [wf.http.authz :as authz]
            [wf.http.conditions :as conditions]
            [wf.http.deployments :as deployments]
            [wf.http.errors :as errors]
            [wf.http.external :as external]
            [wf.http.identity :as identity]
            [wf.http.importstatus :as importstatus]
            [wf.http.jobs :as jobs]
            [wf.http.limits :as limits]
            [wf.http.messages :as messages]
            [wf.http.native :as native]
            [wf.http.runtime :as runtime]
            [wf.http.seals :as seals]
            [wf.http.signals :as signals]
            [wf.http.subscriptions :as subscriptions]
            [wf.service.definition :as definition]
            [wf.service.external :as external-tasks]
            [wf.service.instance :as instance])
  (:import (java.io InputStream)))

(def camunda-version "7.24.0")

(defn- json-type?
  [req]
  (some-> (get-in req [:headers "content-type"]) str/lower-case (str/starts-with? "application/json")))

(defn- wrap-parse-json
  [handler]
  (fn [req]
    (handler
     (if (and (json-type? req) (instance? InputStream (:body req))
              (not (str/starts-with? (str (:uri req)) "/api/")))
       (let [s (slurp (:body req))]
         (try
           (cond-> req (not (str/blank? s))
                   (assoc :body-params (json/read-json s :key-fn keyword)))
           (catch Exception _
             (throw (errors/http-error 400 "InvalidRequestException"
                                       "Cannot read request body: malformed JSON")))))
       req))))

(defn- wrap-encode-json
  [handler]
  (fn [req]
    (let [resp (handler req)]
      (if (coll? (:body resp))
        (-> resp
            (update :body json/write-json-str)
            (assoc-in [:headers "Content-Type"] "application/json"))
        resp))))

(defn- wrap-nosniff
  [handler]
  (fn [req]
    (update (handler req) :headers #(merge {"X-Content-Type-Options" "nosniff"} %))))

(def ^:private status-body [:map [:status :string]])

(defn- compat-routes
  [prefix]
  [prefix
   ["/version" {:get {:responses {200 {:body [:map [:version :string]]}}
                      :handler   (fn [_] {:status 200 :body {:version camunda-version}})}}]
   ["/engine"  {:get {:responses {200 {:body [:vector [:map [:name :string]]]}}
                      :handler   (fn [_] {:status 200 :body [{:name "default"}]})}}]])

(def ^:private engine-prefixes ["/engine-rest" "/engine-rest/engine/default"])

(defn routes
  [{:keys [ready? extra-routes deploy sealer compat?] identity-svc :identity poller :external
    :or {ready? (constantly true) compat? false}}]
  (let [poller   (or poller (external-tasks/poller))
        prefixes (if compat? engine-prefixes [])]
    [["/api/status/live"  {:get {:responses {200 {:body status-body}}
                                 :handler   (fn [_] {:status 200 :body {:status "UP"}})}}]
     ["/api/status/ready" {:get {:responses {200 {:body status-body} 503 {:body status-body}}
                                 :handler   (fn [_] (if (ready?)
                                                      {:status 200 :body {:status "UP"}}
                                                      {:status 503 :body {:status "DOWN"}}))}}]
     (seals/routes sealer)
     (when deploy (importstatus/routes deploy))
     (when (:command deploy) (native/routes deploy identity-svc poller))
     (mapv compat-routes prefixes)
     (when deploy (mapv #(deployments/routes deploy %) prefixes))
     (when (:command deploy) (mapv #(messages/routes deploy %) prefixes))
     (when (:command deploy) (mapv #(signals/routes deploy %) prefixes))
     (when (:command deploy) (mapv #(conditions/routes deploy %) prefixes))
     (when deploy (mapv #(subscriptions/routes deploy %) prefixes))
     (when (:command deploy) (mapv #(runtime/routes deploy %) prefixes))
     (when (:command deploy) (mapv #(external/routes deploy poller %) prefixes))
     (when (:command deploy) (mapv #(jobs/routes deploy %) prefixes))
     (when identity-svc (mapv #(identity/routes identity-svc %) prefixes))
     extra-routes]))

(defn- policy-env
  [{:keys [deploy] identity-svc :identity}]
  (let [cfg (select-keys (or deploy identity-svc) [:ds :kind :command])]
    (cond-> (assoc cfg :identity identity-svc)
      deploy (assoc :definitions (definition/service cfg)
                    :instances (instance/service cfg)))))

(defn router
  "The reitit router of `handler`."
  [{identity-svc :identity :as deps}]
  (ring/router
   (routes deps)
   {:conflicts nil
    :data {:coercion   malli/coercion
           :middleware (cond-> []
                         identity-svc (conj (authz/middleware (policy-env deps)))
                         true (conj rrc/coerce-request-middleware
                                    rrc/coerce-response-middleware))}}))

(defn handler
  "Build the Ring handler from explicit dependencies."
  [{authenticator :auth identity-svc :identity :keys [authorize? max-body-bytes]
    :or {authorize? true} :as deps}]
  (-> (ring/ring-handler (router deps) (ring/create-default-handler errors/default-responses))
      wrap-parse-json
      (limits/wrap (or max-body-bytes limits/default-max-bytes))
      (cond-> (and identity-svc authorize?) (authz/wrap identity-svc))
      (cond-> authenticator (auth/wrap authenticator))
      errors/middleware
      wrap-encode-json
      wrap-nosniff))
