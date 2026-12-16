(ns wf.http.routes
  "Ring handler. A pure function of its explicit dependencies map:
    :ready?        (fn [] bool), readiness; false once shutdown begins
    :extra-routes  reitit route data appended to the compatible API"
  (:require [charred.api :as json]
            [clojure.string :as str]
            [reitit.coercion.malli :as malli]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as rrc]
            [wf.http.errors :as errors])
  (:import (java.io InputStream)))

(def camunda-version "7.24.0")

(defn- json-type? [req]
  (some-> (get-in req [:headers "content-type"]) str/lower-case (str/starts-with? "application/json")))

(defn- wrap-parse-json [handler]
  (fn [req]
    (handler
     (if (and (json-type? req) (instance? InputStream (:body req)))
       (let [s (slurp (:body req))]
         (try
           (cond-> req (not (str/blank? s))
                   (assoc :body-params (json/read-json s :key-fn keyword)))
           (catch Exception _
             (throw (errors/http-error 400 "InvalidRequestException"
                                       "Cannot read request body: malformed JSON")))))
       req))))

(defn- wrap-encode-json [handler]
  (fn [req]
    (let [resp (handler req)]
      (if (coll? (:body resp))
        (-> resp
            (update :body json/write-json-str)
            (assoc-in [:headers "Content-Type"] "application/json"))
        resp))))

(def ^:private status-body [:map [:status :string]])

(defn- compat-routes [prefix]
  [prefix
   ["/version" {:get {:responses {200 {:body [:map [:version :string]]}}
                      :handler   (fn [_] {:status 200 :body {:version camunda-version}})}}]
   ["/engine"  {:get {:responses {200 {:body [:vector [:map [:name :string]]]}}
                      :handler   (fn [_] {:status 200 :body [{:name "default"}]})}}]])

(defn routes [{:keys [ready? extra-routes] :or {ready? (constantly true)}}]
  [["/api/status/live"  {:get {:responses {200 {:body status-body}}
                               :handler   (fn [_] {:status 200 :body {:status "UP"}})}}]
   ["/api/status/ready" {:get {:responses {200 {:body status-body} 503 {:body status-body}}
                               :handler   (fn [_] (if (ready?)
                                                    {:status 200 :body {:status "UP"}}
                                                    {:status 503 :body {:status "DOWN"}}))}}]
   (compat-routes "/engine-rest")
   (compat-routes "/engine-rest/engine/default")
   extra-routes])

(defn handler
  "Build the Ring handler from explicit dependencies."
  [deps]
  (-> (ring/ring-handler
       (ring/router
        (routes deps)
        {:data {:coercion   malli/coercion
                :middleware [rrc/coerce-request-middleware
                             rrc/coerce-response-middleware]}})
       (ring/create-default-handler errors/default-responses))
      wrap-parse-json
      errors/middleware
      wrap-encode-json))
