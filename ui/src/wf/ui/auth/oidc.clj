;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.auth.oidc
  "OIDC authorization code flow with PKCE, token refresh and end-session. The provider is
   reached only through wf.http.outbound; the ID token is checked with wf.auth.jwt and dropped."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [ring.util.codec :as codec]
            [wf.auth.jwks :as jwks]
            [wf.auth.jwt :as jwt]
            [wf.http.outbound :as outbound]
            [wf.ui.security :as security]
            [wf.ui.session :as session])
  (:import (java.net URI)
           (java.nio.charset StandardCharsets)
           (java.time Clock)
           (java.util Base64)))

(def ^:private discovery-ttl-ms 3600000)

(def ^:private fetch-limits {:timeout-ms 10000 :max-bytes 1048576})

(defn client
  "config: the :oidc map of the UI settings."
  [{:keys [issuer allow-private] :as config} ^Clock clock]
  {:config config
   :clock clock
   :keys (jwks/source (cond-> {:issuer issuer :clock #(.millis clock)}
                        allow-private (assoc :allow-private allow-private)))
   :discovery (atom nil)})

(defn- unavailable
  [message cause]
  (ex-info message {::unavailable true} cause))

(defn unavailable?
  "Whether e says the provider cannot be reached."
  [e]
  (boolean (::unavailable (ex-data e))))

(defn- endpoint-opts
  "Request options for a url of the discovery document, which may not downgrade https or, on
   another host than the issuer, resolve to a private address."
  [{{:keys [issuer allow-private]} :config} url]
  (let [i (URI. issuer)
        u (URI. (str url))]
    (when-not (and (#{"http" "https"} (.getScheme u)) (.getHost u))
      (throw (ex-info "The provider names an endpoint that is not an http url" {})))
    (when (and (= "https" (.getScheme i)) (not= "https" (.getScheme u)))
      (throw (ex-info "The provider names an endpoint without https" {})))
    (if (.equalsIgnoreCase (.getHost i) (.getHost u))
      {}
      {:block-private? true :allow-private allow-private})))

(defn- fetch-discovery
  [{{:keys [issuer]} :config :as client}]
  (let [url (str (str/replace issuer #"/$" "") "/.well-known/openid-configuration")
        {:keys [status body]} (outbound/request
                               (assoc fetch-limits :method :get :url url
                                      :headers {"Accept" "application/json"}))
        _ (when-not (= 200 status)
            (throw (ex-info "Discovery failed" {:status status})))
        doc (json/read-json body)]
    (when-not (= issuer (get doc "issuer"))
      (throw (ex-info "Discovery document names another issuer" {:issuer (get doc "issuer")})))
    (doseq [k ["authorization_endpoint" "token_endpoint"]]
      (endpoint-opts client (get doc k)))
    (when-let [url (get doc "end_session_endpoint")]
      (endpoint-opts client url))
    doc))

(defn discovery
  "The provider's discovery document, cached; an old copy serves while the provider is down."
  [{:keys [^Clock clock] cache :discovery :as client}]
  (let [{:keys [doc at]} @cache
        now (.millis clock)]
    (if (and doc (< (- now at) discovery-ttl-ms))
      doc
      (try
        (:doc (reset! cache {:doc (fetch-discovery client) :at now}))
        (catch Exception e
          (mu/log ::discovery-failed :mulog/level :error :exception e)
          (or doc (throw (unavailable "The identity provider cannot be reached" e))))))))

(defn- with-query
  [url params]
  (str url (if (str/includes? url "?") "&" "?") (codec/form-encode params)))

(defn challenge
  "The S256 code challenge of a PKCE verifier."
  [verifier]
  (session/b64url (session/sha256 verifier)))

(defn authorize-url
  [{{:keys [client-id scopes authorize-params]} :config :as client} {:keys [redirect-uri state nonce verifier]}]
  (with-query (get (discovery client) "authorization_endpoint")
    (merge authorize-params
           {"response_type" "code"
            "client_id" client-id
            "redirect_uri" redirect-uri
            "scope" (str/join " " scopes)
            "state" state
            "nonce" nonce
            "code_challenge" (challenge verifier)
            "code_challenge_method" "S256"})))

(defn end-session-url
  "Where to send the browser to sign out at the provider, or nil if it has no such endpoint.
   The ID token is not kept, so there is no id_token_hint."
  [{{:keys [client-id]} :config :as client} post-logout-uri]
  (when-let [url (get (discovery client) "end_session_endpoint")]
    (with-query url {"client_id" client-id "post_logout_redirect_uri" post-logout-uri})))

(defn- token-request
  "{:status :body} of the token endpoint."
  [{{:keys [client-id client-secret]} :config :as client} params]
  (let [doc (discovery client)
        url (get doc "token_endpoint")
        methods (get doc "token_endpoint_auth_methods_supported")
        basic? (and client-secret
                    (or (empty? methods) (some #{"client_secret_basic"} methods)))
        params (cond-> params
                 (not basic?) (assoc "client_id" client-id)
                 (and client-secret (not basic?)) (assoc "client_secret" client-secret))
        headers (cond-> {"Content-Type" "application/x-www-form-urlencoded"
                         "Accept" "application/json"}
                  basic? (assoc "Authorization"
                                (str "Basic "
                                     (.encodeToString
                                      (Base64/getEncoder)
                                      (.getBytes (str (codec/form-encode client-id) ":"
                                                      (codec/form-encode client-secret))
                                                 StandardCharsets/UTF_8)))))
        {:keys [status body]} (outbound/request
                               (merge fetch-limits
                                      {:method :post :url url :headers headers
                                       :body (codec/form-encode params)}
                                      (endpoint-opts client url)))]
    {:status status
     :body (try (json/read-json body) (catch Exception _ nil))}))

(defn- jwt-exp
  "The exp claim of a token, read without verifying: the core does that."
  [^String token]
  (try
    (let [[_ payload] (str/split token #"\.")
          exp (get (json/read-json (String. (.decode (Base64/getUrlDecoder) ^String payload)
                                            StandardCharsets/UTF_8))
                   "exp")]
      (when (number? exp) (long exp)))
    (catch Exception _ nil)))

(defn- tokens
  "{:access :refresh :access-exp (epoch seconds, if known)}"
  [{:keys [^Clock clock]} {access "access_token" refresh "refresh_token" expires "expires_in"}]
  (when-not (string? access)
    (throw (ex-info "The provider sent no access token" {})))
  (let [expires (if (string? expires) (parse-long expires) expires)]
    {:access access
     :refresh refresh
     :access-exp (if expires
                   (+ (quot (.millis clock) 1000) (long expires))
                   (jwt-exp access))}))

(defn- verify-id
  [{{:keys [issuer client-id algorithms clock-skew]} :config :keys [^Clock clock] source :keys}
   id-token
   nonce]
  (let [claims (jwt/verify {:keys source :issuer issuer :audience client-id
                            :algorithms (if algorithms (set algorithms) jwt/algorithms)
                            :skew (or clock-skew 60)
                            :clock #(.millis clock)}
                           id-token)
        azp (get claims "azp")]
    (when-not (security/same? nonce (get claims "nonce"))
      (throw (ex-info "The ID token does not answer this sign-in" {})))
    (when (and azp (not= azp client-id))
      (throw (ex-info "The ID token is for another client" {})))
    (when-not (string? (get claims "sub"))
      (throw (ex-info "The ID token names no subject" {})))
    claims))

(defn exchange
  "The tokens and :subject for an authorization code. Throws if the provider refuses it or the
   ID token does not hold up."
  [client {:keys [code verifier nonce redirect-uri]}]
  (let [{:keys [status body]} (token-request client {"grant_type" "authorization_code"
                                                     "code" code
                                                     "redirect_uri" redirect-uri
                                                     "code_verifier" verifier})]
    (when-not (= 200 status)
      (throw (ex-info "The provider refused the code" {:status status :error (get body "error")})))
    (when-not (string? (get body "id_token"))
      (throw (ex-info "The provider sent no ID token" {})))
    (assoc (tokens client body)
           :subject (get (verify-id client (get body "id_token") nonce) "sub"))))

(defn refresh
  "{:ok tokens}, {:rejected true} when the session is over at the provider, or {:retry true}."
  [client refresh-token]
  (try
    (let [{:keys [status body]} (token-request client {"grant_type" "refresh_token"
                                                       "refresh_token" refresh-token})]
      (cond
        (= 200 status) {:ok (update (tokens client body) :refresh #(or % refresh-token))}
        (= "invalid_grant" (get body "error")) {:rejected true}
        :else (do (mu/log ::refresh-failed :mulog/level :error :status status :error (get body "error"))
                  {:retry true})))
    (catch Exception e
      (mu/log ::refresh-failed :mulog/level :error :exception e)
      {:retry true})))
