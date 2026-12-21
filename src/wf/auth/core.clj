;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.auth.core
  "Authentication. Every method yields {:user-id s :groups [s] :method kw}.

   `accounts` is a map of functions over local accounts:
     :verify-password (fn [user-id password]) => {:user-id :revision} or nil
     :user-groups     (fn [user-id])
     :user-exists?    (fn [user-id])
     :user-revision   (fn [user-id])"
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [wf.auth.jwks :as jwks]
            [wf.auth.jwt :as jwt])
  (:import (java.net InetAddress)
           (java.security MessageDigest SecureRandom)
           (java.util Base64)
           (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(def open-paths #{"/api/status/live" "/api/status/ready"})

(def ^:private cache-limit 10000)

(defn- refuse
  ([reason] (refuse 401 reason))
  ([status reason] (throw (ex-info "Authentication failed" {::status status ::reason reason}))))

(defn- principal
  [user-id groups method]
  {:user-id user-id :groups (vec (distinct groups)) :method method})

(defn- external-principal
  "A user from the identity provider or gateway, checked against local accounts."
  [{:keys [user-exists? user-groups]} link? user-id groups method]
  (cond
    (not (user-exists? user-id)) (principal user-id groups method)
    link? (principal user-id (concat groups (user-groups user-id)) method)
    :else (refuse 403 :local-account-not-linked)))

(defn- map-groups
  [group-map groups]
  (keep #(get group-map %) groups))

(defn- bearer-authenticator
  [accounts oidc clock]
  (let [{:keys [issuer audience user-claim groups-claim group-map link-accounts?
                algorithms clock-skew jwks-min-refresh jwks-max-age jwks-allow-private]} oidc
        verifier {:issuer     issuer
                  :audience   audience
                  :algorithms (or algorithms jwt/algorithms)
                  :skew       (or clock-skew 60)
                  :clock      clock
                  :keys       (jwks/source (cond-> {:issuer issuer :clock clock}
                                             jwks-min-refresh (assoc :min-refresh jwks-min-refresh)
                                             jwks-max-age (assoc :max-age jwks-max-age)
                                             jwks-allow-private (assoc :allow-private jwks-allow-private)))}]
    (fn [token]
      (let [claims  (try
                      (jwt/verify verifier token)
                      (catch clojure.lang.ExceptionInfo e
                        (let [d (ex-data e)]
                          (cond
                            (::jwks/unavailable d) (refuse 503 :provider-unavailable)
                            (::jwt/reason d)       (refuse (::jwt/reason d))
                            :else                  (throw e)))))
            user-id (get-in claims user-claim)
            groups  (get-in claims groups-claim)
            groups  (cond (string? groups) [groups] (sequential? groups) groups)]
        (when-not (and (string? user-id) (not (str/blank? user-id)))
          (refuse :user-claim))
        (external-principal accounts link-accounts? user-id (map-groups group-map groups) :oidc)))))

(defn- decode-basic
  [^String encoded]
  (try
    (let [s (String. (.decode (Base64/getDecoder) encoded) "UTF-8")
          i (.indexOf s ":")]
      (when (pos? i)
        [(subs s 0 i) (subs s (inc i))]))
    (catch IllegalArgumentException _ nil)))

(defn- digester
  "HMAC under a key that lives only as long as this process."
  []
  (let [k   (byte-array 32)
        _   (.nextBytes (SecureRandom.) k)
        key (SecretKeySpec. k "HmacSHA256")]
    (fn [user-id password]
      (let [mac (doto (Mac/getInstance "HmacSHA256") (.init key))]
        ;; a user id cannot contain ':', so the pair is unambiguous
        (.encodeToString (Base64/getEncoder)
                         (.doFinal mac (.getBytes (str user-id ":" password) "UTF-8")))))))

(defn- basic-authenticator
  [{:keys [verify-password user-groups user-revision]} {:keys [cache-ttl]} clock]
  (let [digest (digester)
        ttl    (* 1000 (or cache-ttl 30))
        cache  (atom {})
        evict  (fn [user-id]
                 (swap! cache (fn [m] (into {} (remove #(= user-id (:user-id (val %)))) m))))
        cached (fn [k]
                 (when-let [{:keys [user-id revision expires]} (get @cache k)]
                   (if (and (< (clock) expires) (= revision (user-revision user-id)))
                     user-id
                     (do (swap! cache dissoc k) nil))))
        verify (fn [k user-id password]
                 (if-let [{id :user-id revision :revision} (verify-password user-id password)]
                   (do (swap! cache (fn [m]
                                      (assoc (if (< (count m) cache-limit) m {})
                                             k {:user-id id :revision revision :expires (+ (clock) ttl)})))
                       id)
                   ;; a failure may have locked the account
                   (do (evict user-id) (refuse :bad-credentials))))]
    (fn [encoded]
      (let [[user-id password] (or (decode-basic encoded) (refuse :malformed))
            k  (digest user-id password)
            id (or (cached k) (verify k user-id password))]
        (principal id (user-groups id) :basic)))))

(defn- direct
  [{:auth/keys [basic oidc]} accounts clock]
  (let [schemes (cond-> {}
                  (:enabled? basic) (assoc "basic" (basic-authenticator accounts basic clock))
                  oidc (assoc "bearer" (bearer-authenticator accounts oidc clock)))]
    (fn [req]
      (let [[_ scheme value] (some->> (get-in req [:headers "authorization"])
                                      (re-matches #"\s*(\S+)\s+(\S+)\s*"))
            f (get schemes (some-> scheme str/lower-case))]
        (if f
          (assoc req :wf/principal (f value))
          (refuse :no-credentials))))))

(defn- same-secret?
  [^String expected ^String given]
  (and (some? given)
       (MessageDigest/isEqual (.getBytes expected "UTF-8") (.getBytes given "UTF-8"))))

(defn- address
  [^String s]
  (some-> s (InetAddress/getByName)))

(defn- upstream
  [{:auth/keys [upstream]} accounts]
  (let [{:keys [user-header groups-header shared-secret-header shared-secret
                trusted-proxies group-map link-accounts?]} upstream
        [user-h groups-h secret-h] (map #(some-> % str/lower-case)
                                        [user-header groups-header shared-secret-header])
        proxies (set (map address trusted-proxies))
        secret? (boolean (and secret-h (not (str/blank? shared-secret))))]
    (when-not (or secret? (seq proxies))
      (throw (ex-info "Upstream mode needs a proof of origin" {})))
    {:strip (fn [req]
              (update req :headers #(apply dissoc % (remove nil? [user-h groups-h secret-h]))))
     :authenticate
     (fn [{:keys [headers remote-addr] :as req}]
       ;; every configured proof must hold
       (when-not (and (or (not secret?) (same-secret? shared-secret (get headers secret-h)))
                      (or (empty? proxies) (contains? proxies (address remote-addr))))
         (refuse (if (contains? headers user-h) :spoofed-identity :no-proof)))
       (let [user-id (some-> (get headers user-h) str/trim)
             ;; a comma means the header was sent twice, e.g. appended to a client's own
             _       (when (or (str/blank? user-id) (str/includes? user-id ",")) (refuse :user-header))
             groups  (some-> (get headers groups-h) (str/split #",") (->> (map str/trim)))]
         (assoc req :wf/principal
                (external-principal accounts link-accounts? user-id
                                    (map-groups group-map groups) :upstream))))}))

(defn authenticator
  "Builds {:authenticate (fn [req] req') :strip (fn [req] req')} from the config.
   :clock (millis) is for tests."
  ([config accounts] (authenticator config accounts {}))
  ([config accounts {:keys [clock] :or {clock #(System/currentTimeMillis)}}]
   (let [{:keys [authenticate strip]
          :or   {strip identity}} (case (:auth/mode config)
                                    :direct   {:authenticate (direct config accounts clock)}
                                    :upstream (upstream config accounts))]
     {:authenticate (comp strip authenticate)
      :strip        strip
      :challenge?   (boolean (and (= :direct (:auth/mode config))
                                  (:enabled? (:auth/basic config))))})))

(defn- refusal
  [{::keys [status]} challenge?]
  (case (long status)
    ;; Camunda's authentication filter sends an empty 401
    401 {:status 401 :headers (if challenge? {"WWW-Authenticate" "Basic realm=\"default\""} {})}
    403 {:status 403 :headers {"Content-Type" "application/json"}
         :body {:type "AuthorizationException" :code 0
                :message "This identity matches a local account that is not linked"}}
    503 {:status 503 :headers {"Content-Type" "application/json"}
         :body {:type "RestException" :code 0 :message "Identity provider unavailable"}}))

(defn wrap
  "Ring middleware: sets :wf/principal on everything but the open paths."
  [handler {:keys [authenticate strip challenge?]}]
  (fn [req]
    (if (open-paths (:uri req))
      (handler (strip req))
      (let [result (try
                     {:req (authenticate req)}
                     (catch clojure.lang.ExceptionInfo e
                       (if (::status (ex-data e)) {:refused (ex-data e)} (throw e))))]
        (if-let [refused (:refused result)]
          (do (mu/log ::refused :reason (::reason refused) :uri (:uri req))
              (refusal refused challenge?))
          (handler (:req result)))))))
