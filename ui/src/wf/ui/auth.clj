;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.auth
  "Sessions and sign-in in front of the routes, and the /auth routes.

   A request that passes wrap has ::auth {:session :api :me}, which request-ctx merges into ctx:
     :session  {:user :csrf ...}
     :api      the api function, sending the caller's token
     :me       delay of the GET /api/me response (see wf.ui.access)
   A request with the header wf-poll does not extend the session's idle time."
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [ring.util.codec :as codec]
            [wf.ui.auth.gateway :as gateway]
            [wf.ui.auth.oidc :as oidc]
            [wf.ui.render.layout :as layout]
            [wf.ui.render.page :as page]
            [wf.ui.security :as security]
            [wf.ui.session :as session]
            [wf.ui.views.error :as error]
            [wf.ui.views.signed-out :as signed-out])
  (:import (java.net URI URLEncoder)
           (java.time Clock)))

;; seconds: refresh this long before expiry; rewrite the cookie at most this often
(def ^:private refresh-early 30)
(def ^:private touch-after 60)
(def ^:private login-seconds 600)

(def ^:private hold-ms 60000)

(def ^:private public-paths #{"/auth/login" "/auth/callback" "/auth/signed-out"})

(defn settings
  "The parts of ctx that sign-in needs."
  [{:keys [auth public-url] session-config :session} ^Clock clock]
  (let [mode (:mode auth)
        ;; browsers refuse __Host- cookies set over plain http
        prefix (if (str/starts-with? (str public-url) "https:") "__Host-" "")]
    (when-not (#{:oidc :gateway} mode)
      (throw (ex-info "UI sign-in is not configured" {})))
    {:mode mode
     :public-url public-url
     :oidc (when (= :oidc mode) (oidc/client (:oidc auth) clock))
     :gateway (:gateway auth)
     :keyring (session/keyring session-config)
     :flights (session/flights)
     :idle-seconds (* 60 (:idle-minutes session-config 30))
     :max-seconds (* 3600 (:max-hours session-config 12))
     :session-cookie (str prefix "wf_session")
     :login-cookie (str prefix "wf_login")}))

(defn- now
  [{:keys [^Clock clock]}]
  (quot (.millis clock) 1000))

(defn- add-cookies
  [response cookies]
  (if (seq cookies)
    (update-in response [:headers "Set-Cookie"]
               #(into (cond (nil? %) [] (string? %) [%] :else (vec %)) cookies))
    response))

(defn local-target
  "target if it is a path within this UI other than sign-in, else the home page."
  [ctx target]
  (if (and (string? target)
           (str/starts-with? target (layout/url ctx "/"))
           (not (str/starts-with? target "//"))
           (not (str/starts-with? target (layout/url ctx "/auth/")))
           (not (re-find #"[\\\p{Cntrl}]" target)))
    target
    (layout/url ctx "/")))

(defn- current-path
  "Where to come back to: the page htmx was on, else the page asked for."
  [ctx {:keys [uri query-string headers]}]
  (or (when-let [current (get headers "hx-current-url")]
        (try (let [u (URI. current)]
               (str (.getRawPath u) (some->> (.getRawQuery u) (str "?"))))
             (catch Exception _ nil)))
      (str (layout/url ctx uri) (some->> query-string (str "?")))))

(defn- login-url
  [ctx target]
  (str (layout/url ctx "/auth/login") "?return=" (URLEncoder/encode (str target) "UTF-8")))

(defn- show
  ([ctx req status] (page/response ctx req (error/page status)))
  ([ctx req status text] (page/response ctx req (error/page status text))))

(defn- challenge
  "The answer to a request without a session."
  [{{:keys [mode session-cookie]} :signin :as ctx} {:keys [request-method] :as req}]
  (add-cookies
   (cond
     (= :gateway mode) (show ctx req 401 "The gateway did not send a sign-in token.")
     (page/htmx? req) (assoc-in (show ctx req 401) [:headers "HX-Redirect"]
                                (login-url ctx (local-target ctx (current-path ctx req))))
     (= :get request-method) {:status 303
                              :headers {"Location" (login-url ctx (current-path ctx req))}
                              :body ""}
     :else (show ctx req 401))
   (session/clear-split req session-cookie)))

;;; sessions

(defn- read-session
  "The unexpired session of the request, or nil."
  [{{:keys [keyring session-cookie idle-seconds max-seconds]} :signin :as ctx} req]
  (when-let [{:keys [created seen] :as s}
             (session/unseal keyring "session" (session/read-split req session-cookie))]
    (let [t (now ctx)]
      (when (and (< (- t created) max-seconds) (< (- t seen) idle-seconds))
        s))))

(defn- session-cookies
  [{{:keys [keyring session-cookie max-seconds]} :signin :as ctx} req {:keys [created] :as s}]
  (session/write-split req session-cookie (session/seal keyring "session" s)
                       {:max-age (max 0 (- (+ created max-seconds) (now ctx)))}))

(defn- new-session
  [ctx user]
  (let [t (now ctx)]
    {:user user :csrf (session/random-token) :created t :seen t}))

(defn- flight-key
  [refresh-token]
  (session/b64url (session/sha256 refresh-token)))

(defn- newest
  "s with the tokens of a refresh that another request has made meanwhile."
  [{{:keys [flights]} :signin} {:keys [refresh] :as s}]
  (if-let [ok (when refresh (:ok (session/held flights (flight-key refresh))))]
    (merge s ok)
    s))

(defn- fresh
  "{:session s} with a usable access token, {:over true} or {:unavailable true}."
  [{{:keys [flights oidc]} :signin ^Clock clock :clock :as ctx} {:keys [access-exp refresh] :as s}]
  (let [t (now ctx)
        expired? (and access-exp (>= t access-exp))]
    (cond
      (or (nil? access-exp) (< t (- access-exp refresh-early))) {:session s}
      (nil? refresh) (if expired? {:over true} {:session s})
      :else
      (let [{:keys [ok rejected]} (session/single-flight flights #(.millis clock) hold-ms
                                                         (flight-key refresh)
                                                         #(oidc/refresh oidc refresh))]
        (cond
          ok {:session (merge s ok)}
          rejected {:over true}
          expired? {:unavailable true}
          :else {:session s})))))

(defn- bearer
  [api token]
  (fn [request]
    (api (assoc-in request [:headers "authorization"] (str "Bearer " token)))))

(defn- signed-in
  [ctx s token]
  (let [api (bearer (:api ctx) token)]
    {:session s
     :api api
     :me (delay (api {:method :get :path "/api/me"}))}))

(defn- authenticate
  "{:auth a :write session-to-store} or {:response r}."
  [ctx req]
  (let [{:keys [mode]} (:signin ctx)
        s (read-session ctx req)
        poll? (contains? (:headers req) "wf-poll")
        touch (fn [s]
                (let [t (now ctx)]
                  (if (and (not poll?) (>= (- t (:seen s)) touch-after))
                    (assoc s :seen t)
                    s)))]
    (case mode
      :oidc
      (let [{used :session :keys [over unavailable]} (when s (fresh ctx s))]
        (cond
          unavailable {:response (show ctx req 503 "The identity provider cannot be reached.")}
          (or (nil? s) over) {:response (challenge ctx req)}
          :else (let [used (touch used)]
                  {:auth (signed-in ctx used (:access used))
                   :write (when (not= used s) used)})))

      :gateway
      (if-let [token (gateway/token (:gateway (:signin ctx)) req)]
        ;; the gateway may now speak for someone else: ask before a page or a change
        (let [a (signed-in ctx s token)
              check? (or (nil? s) (not= :get (:request-method req)) (not (page/htmx? req)))
              {:keys [error body] :as answer} (when check? @(:me a))]
          (if error
            {:response (page/response ctx req (error/from-api answer))}
            (let [same? (or (not check?) (= (:user s) (:user-id body)))
                  used (if (and s same?) (touch s) (new-session ctx (:user-id body)))]
              {:auth (assoc a :session used)
               :write (when (not= used s) used)})))
        {:response (challenge ctx req)}))))

(defn wrap
  "Everything but assets and the sign-in pages needs a session; unsafe requests also need the
   Origin of this UI and the session's CSRF token."
  [handler {{:keys [public-url]} :signin :as ctx}]
  (fn [{:keys [uri request-method] :as req}]
    (let [unsafe? (not (#{:get :head :options} request-method))]
      (cond
        (and unsafe? (not (security/same-origin? public-url req)))
        (show ctx req 403 "The request did not come from this site.")

        (and (not unsafe?) (or (public-paths uri) (str/starts-with? uri "/assets/")))
        (handler req)

        :else
        (let [upload? (and unsafe? (security/upload? req))
              form (when (and unsafe? (not upload?)) (security/read-form req))
              too-large? (and unsafe? (not upload?) (nil? form))
              req (cond-> req form (assoc :form form))
              {:keys [response auth write]} (when-not too-large? (authenticate ctx req))
              ;; an upload is read only for a signed in caller
              form (if (and upload? (not response))
                     (security/read-upload req (:max-upload-bytes ctx))
                     form)
              req (cond-> req form (assoc :form form))]
          (cond
            too-large? (show ctx req 413)
            response response
            (and upload? (nil? form)) (show ctx req 413)
            (and unsafe? (not (security/csrf-ok? (get-in auth [:session :csrf]) req)))
            (show (merge ctx auth) req 403 "The form has expired. Reload the page and try again.")
            :else
            (let [resp (handler (assoc req ::auth auth))]
              (if (and write (not (::signed-out resp)))
                (add-cookies resp (session-cookies ctx req (newest ctx write)))
                (dissoc resp ::signed-out)))))))))

(defn request-ctx
  "ctx with what wrap learnt about the caller."
  [ctx req]
  (merge ctx (::auth req)))

;;; routes

(defn- absolute
  "The external url of a path of the UI."
  [{{:keys [public-url]} :signin :as ctx} req path]
  (str (security/own-origin public-url req) (layout/url ctx path)))

(defn- parameters
  [{:keys [query-string]}]
  (let [params (codec/form-decode (str query-string))]
    (if (map? params) params {})))

(defn- login
  [{{:keys [mode oidc keyring login-cookie]} :signin :as ctx} req]
  (let [target (local-target ctx (get (parameters req) "return"))]
    (if (= :gateway mode)
      {:status 303 :headers {"Location" target} :body ""}
      (let [attempt {:state (session/random-token)
                     :nonce (session/random-token)
                     :verifier (session/random-token)
                     :redirect-uri (absolute ctx req "/auth/callback")
                     :return target
                     :created (now ctx)}]
        (try
          (-> {:status 303 :headers {"Location" (oidc/authorize-url oidc attempt)} :body ""}
              (add-cookies [(session/set-cookie login-cookie (session/seal keyring "login" attempt)
                                                {:max-age login-seconds})]))
          (catch clojure.lang.ExceptionInfo e
            (if (oidc/unavailable? e)
              (show ctx req 503 "The identity provider cannot be reached.")
              (throw e))))))))

(defn- retry
  [ctx req status text]
  (page/response ctx req (error/page status text (login-url ctx (layout/url ctx "/")))))

(defn- callback
  [{{:keys [oidc keyring login-cookie]} :signin :as ctx} req]
  (let [{:strs [code state]} (parameters req)
        attempt (session/unseal keyring "login" (get (session/cookies req) login-cookie))]
    (add-cookies
     (cond
       (not (and oidc attempt (< (- (now ctx) (:created attempt)) login-seconds)
                 (security/same? state (:state attempt))))
       (retry ctx req 400 "This sign-in has expired or did not start here.")

       (not code) (retry ctx req 401 "The identity provider did not sign you in.")

       :else
       (try
         (let [tokens (oidc/exchange oidc (assoc attempt :code code))
               s (merge (new-session ctx (:subject tokens))
                        (select-keys tokens [:access :refresh :access-exp]))]
           (add-cookies {:status 303 :headers {"Location" (local-target ctx (:return attempt))} :body ""}
                        (session-cookies ctx req s)))
         (catch Exception e
           (mu/log ::sign-in-failed :mulog/level :error :exception e)
           (retry ctx req 401 "Sign-in failed. The server log has the details."))))
     [(session/set-cookie login-cookie "" {:max-age 0})])))

(defn- logout
  [{{:keys [mode oidc gateway session-cookie]} :signin :as ctx} req]
  (let [done (absolute ctx req "/auth/signed-out")
        away (if (= :gateway mode)
               (:logout-url gateway)
               (try (oidc/end-session-url oidc done)
                    (catch clojure.lang.ExceptionInfo e
                      (mu/log ::end-session-unavailable :mulog/level :error :exception e)
                      nil)))]
    ;; a page, not a redirect: form-action 'self' also covers where a form's answer redirects
    (-> (page/response (dissoc ctx :session :me) req (signed-out/page ctx away))
        (add-cookies (session/clear-split req session-cookie))
        (assoc ::signed-out true))))

(defn routes
  [ctx]
  [["/auth/login" {:get (fn [req] (login ctx req))}]
   ["/auth/callback" {:get (fn [req] (callback ctx req))}]
   ["/auth/logout" {:post (fn [req] (logout (request-ctx ctx req) req))}]
   ["/auth/signed-out" {:get (fn [req] (page/response ctx req (signed-out/page ctx nil)))}]])
