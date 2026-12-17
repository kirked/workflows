(ns wf.auth.jwks
  "OIDC discovery and a cache of the provider's signing keys."
  (:require [buddy.core.keys :as keys]
            [charred.api :as json]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [hato.client :as http])
  (:import (java.util.concurrent.locks ReentrantLock)))

(defn source
  "Options: :issuer, :min-refresh and :max-age in seconds, :clock returning millis."
  [{:keys [issuer min-refresh max-age clock]
    :or   {min-refresh 60 max-age 3600 clock #(System/currentTimeMillis)}}]
  {:issuer      issuer
   :min-refresh (* 1000 min-refresh)
   :max-age     (* 1000 max-age)
   :clock       clock
   :client      (delay (http/build-http-client {:connect-timeout 5000}))
   :lock        (ReentrantLock.)
   :state       (atom {:keys nil :fetched nil :tried nil})})

(defn- get-json [{:keys [client]} url]
  (-> (http/get url {:http-client @client :timeout 5000 :as :string})
      :body
      json/read-json))

(defn- parse-key [{:strs [kid kty use alg] :as jwk}]
  (when (and (#{"RSA" "EC"} kty) (contains? #{nil "sig"} use))
    (try
      {:kid kid :kty kty :alg alg
       :key (keys/jwk->public-key (update-keys (select-keys jwk ["kty" "n" "e" "crv" "x" "y"]) keyword))}
      (catch Exception _ nil))))

(defn- fetch [{:keys [issuer] :as src}]
  (let [doc (get-json src (str (str/replace issuer #"/$" "") "/.well-known/openid-configuration"))]
    (when-not (= issuer (get doc "issuer"))
      (throw (ex-info "Discovery document names another issuer" {:issuer (get doc "issuer")})))
    (vec (keep parse-key (get (get-json src (get doc "jwks_uri")) "keys")))))

(defn- refresh! [{:keys [state clock min-refresh] :as src}]
  (let [now (clock)
        {:keys [tried]} @state]
    (when (or (nil? tried) (>= (- now tried) min-refresh))
      (swap! state assoc :tried now)
      (try
        (swap! state assoc :keys (fetch src) :fetched now)
        (catch Exception e
          (mu/log ::jwks-fetch-failed :issuer (:issuer src) :exception e))))))

(defn- pick [ks kid]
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
