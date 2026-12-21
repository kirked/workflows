;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.seals
  "GET /api/status/seals (seal status, and a verification with verify=true)."
  (:require [ring.middleware.params :as params]
            [wf.audit.anchor :as anchor]
            [wf.audit.sealer :as sealer]
            [wf.http.format :as fmt]))

(defn- findings
  [r]
  (update r :findings (fn [fs] (mapv #(update-vals % (fn [v] (if (bytes? v) (anchor/->hex v) v))) fs))))

(defn- seals
  [svc req]
  (if-not svc
    (fmt/response req 200 {:enabled false})
    (let [p (:query-params req)
          stream (some-> (get p "stream") parse-uuid)]
      (when (and (get p "stream") (nil? stream))
        (fmt/fail 400 :query/invalid "stream must be a UUID"))
      (fmt/response req 200
                    (cond-> (sealer/status svc)
                      (= "true" (get p "verify"))
                      (assoc :verification
                             (findings (sealer/verify! svc (cond-> {} stream (assoc :stream-id stream))))))))))

(defn- guarded
  [f]
  (fn [req]
    (try (f req)
         (catch clojure.lang.ExceptionInfo e
           (let [{:keys [type status error explain]} (ex-data e)]
             (if (= :api/error type)
               (fmt/response req status (cond-> {:error error :message (ex-message e)} explain (assoc :explain explain)))
               (throw e)))))))

(defn routes
  "Route data; `svc` is a wf.audit.sealer handle or nil when sealing is off."
  [svc]
  [["/api/status/seals" {:middleware [params/wrap-params]
                         :get {:handler (guarded #(seals svc %))}}]])
