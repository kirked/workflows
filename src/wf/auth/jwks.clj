;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.auth.jwks
  "OIDC discovery and a cache of the provider's signing keys. Fetches go through wf.http.outbound:
   a size cap, a deadline, no redirects, and the jwks_uri of a discovery document may not
   downgrade https or, on another host than the issuer, resolve to a private address."
  (:require [buddy.core.keys :as keys]
            [charred.api :as json]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [wf.http.outbound :as outbound])
  (:import (java.net URI)
           (java.util.concurrent.locks ReentrantLock)))

(defn source
  "Options: :issuer, :min-refresh and :max-age in seconds, :clock returning millis, :timeout-ms
   and :max-bytes per fetch, :allow-private (hosts, IPs or CIDRs a jwks_uri on another host may
   resolve to), :resolver (tests)."
  [{:keys [issuer min-refresh max-age clock timeout-ms max-bytes allow-private resolver]
    :or   {min-refresh 60 max-age 3600 clock #(System/currentTimeMillis)
           timeout-ms 5000 max-bytes 1048576}}]
  {:issuer        issuer
   :min-refresh   (* 1000 min-refresh)
   :max-age       (* 1000 max-age)
   :clock         clock
   :fetch-opts    {:timeout-ms timeout-ms :max-bytes max-bytes}
   :allow-private allow-private
   :resolver      resolver
   :lock          (ReentrantLock.)
   :state         (atom {:keys nil :fetched nil :tried nil})})

(defn- get-json
  [{:keys [fetch-opts resolver]} url opts]
  (let [{:keys [status body]} (outbound/request
                               (merge fetch-opts {:method :get :url url :resolver resolver
                                                  :headers {"Accept" "application/json"}}
                                      opts))]
    (when-not (= 200 status)
      (throw (ex-info (str "Unexpected status " status " from the identity provider (redirects are not followed)")
                      {:status status})))
    (json/read-json body)))
(defn- parse-key
  [{:strs [kid kty use alg] :as jwk}]
  (when (and (#{"RSA" "EC"} kty) (contains? #{nil "sig"} use))
    (try
      {:kid kid :kty kty :alg alg
       :key (keys/jwk->public-key (update-keys (select-keys jwk ["kty" "n" "e" "crv" "x" "y"]) keyword))}
      (catch Exception _ nil))))

(defn- jwks-opts
  "Fetch options for a jwks_uri, throwing if the discovery document may not point there."
  [issuer uri allow-private]
  (let [^URI i (URI. issuer)
        ^URI u (try (URI. (str uri)) (catch Exception _ (throw (ex-info "Invalid jwks_uri" {}))))
        scheme #(some-> (.getScheme ^URI %) str/lower-case)]
    (when-not (and (#{"http" "https"} (scheme u)) (.getHost u))
      (throw (ex-info "jwks_uri must be an absolute http or https url" {})))
    (when (and (= "https" (scheme i)) (not= "https" (scheme u)))
      (throw (ex-info "jwks_uri must use https when the issuer does" {})))
    (if (= (some-> (.getHost i) str/lower-case) (str/lower-case (.getHost u)))
      {}
      {:block-private? true :allow-private allow-private})))

(defn- fetch
  [{:keys [issuer allow-private] :as src}]
  (let [doc (get-json src (str (str/replace issuer #"/$" "") "/.well-known/openid-configuration") {})]
    (when-not (= issuer (get doc "issuer"))
      (throw (ex-info "Discovery document names another issuer" {:issuer (get doc "issuer")})))
    (let [uri (get doc "jwks_uri")]
      (vec (keep parse-key (get (get-json src uri (jwks-opts issuer uri allow-private)) "keys"))))))

(defn- refresh!
  [{:keys [state clock min-refresh] :as src}]
  (let [now (clock)
        {:keys [tried]} @state]
    (when (or (nil? tried) (>= (- now tried) min-refresh))
      (swap! state assoc :tried now)
      (try
        (swap! state assoc :keys (fetch src) :fetched now)
        (catch Exception e
          (mu/log ::jwks-fetch-failed :issuer (:issuer src) :exception e))))))

(defn- pick
  [ks kid]
  (if kid
    (first (filter #(= kid (:kid %)) ks))
    (when (= 1 (count ks)) (first ks))))

(defn find-key
  "The key for `kid`, or nil. Throws with ::unavailable if no keys were ever obtained."
  [{:keys [^ReentrantLock lock state clock max-age] :as src} kid]
  (let [{ks :keys fetched :fetched} @state
        hit   (pick ks kid)
        stale (or (nil? fetched) (>= (- (clock) fetched) max-age))]
    (when (or (nil? hit) stale)
      ;; a known key is served from cache while another request refreshes
      (when (if hit (.tryLock lock) (do (.lock lock) true))
        (try
          (when-not (and (nil? hit) (pick (:keys @state) kid))
            (refresh! src))
          (finally (.unlock lock)))))
    (let [ks (:keys @state)]
      (when (nil? ks)
        (throw (ex-info "Identity provider keys unavailable" {::unavailable true})))
      (pick ks kid))))
