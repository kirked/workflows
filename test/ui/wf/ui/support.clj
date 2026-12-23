;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.support
  "A local OIDC issuer, a settable clock and a browser for the UI handler."
  (:require [buddy.core.keys :as keys]
            [charred.api :as json]
            [clojure.string :as str]
            [ring.util.codec :as codec]
            [unit.wf.auth.support :as issuer]
            [wf.http.jetty :as jetty]
            [wf.ui.session :as session])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.net URI)
           (java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers)
           (java.time Clock Instant ZoneOffset)
           (java.util Base64)))

(def client-id "wf-ui")
(def client-secret "test-client-secret")
(def audience "workflow")

(defn test-clock
  "[clock advance!], starting at the real time so that real verifiers agree."
  []
  (let [ms (atom (System/currentTimeMillis))]
    [(proxy [Clock] []
       (instant [] (Instant/ofEpochMilli @ms))
       (millis [] @ms)
       (getZone [] ZoneOffset/UTC)
       (withZone [_] this))
     (fn [seconds] (swap! ms + (* 1000 seconds)))]))

(defn- respond
  [status body]
  {:status status :headers {"Content-Type" "application/json"} :body (json/write-json-str body)})

(defn issuer
  "An issuer that signs :user in without asking. {:url :control (atom) :stop}. control:
     :user :groups :access-seconds :padding  what the tokens say
     :down         every request fails
     :reject       the token endpoint answers invalid_grant
     :wrong-nonce  the ID token answers another request
     :grants       grant types served, in order"
  ([] (issuer {}))
  ([{:keys [port clock] :or {port 0 clock (Clock/systemUTC)}}]
   (let [pair (issuer/key-pair "k1")
         control (atom {:user "alice" :groups ["ops"] :access-seconds 300 :grants []})
         codes (atom {})
         refreshes (atom {})
         url (promise)
         now #(quot (.millis ^Clock clock) 1000)
         tokens (fn [{:keys [nonce]}]
                  (let [{:keys [user groups access-seconds padding wrong-nonce]} @control
                        claims {"iss" @url "sub" user "iat" (now) "exp" (+ (now) access-seconds)}
                        refresh (session/random-token)]
                    (swap! refreshes assoc refresh {:nonce nonce})
                    {"token_type" "Bearer"
                     "expires_in" access-seconds
                     "refresh_token" refresh
                     "access_token" (issuer/sign pair (cond-> (assoc claims "aud" audience "groups" groups
                                                                     "jti" (session/random-token))
                                                        padding (assoc "padding" padding)))
                     "id_token" (issuer/sign pair (assoc claims "aud" client-id
                                                         "nonce" (if wrong-nonce "other" nonce)))}))
         authorize (fn [q]
                     (let [code (session/random-token)]
                       (if (and (= client-id (q "client_id")) (= "S256" (q "code_challenge_method")))
                         (do (swap! codes assoc code q)
                             {:status 302
                              :headers {"Location" (str (q "redirect_uri") "?"
                                                        (codec/form-encode {"code" code "state" (q "state")}))}})
                         (respond 400 {"error" "invalid_request"}))))
         token (fn [{:strs [grant_type code code_verifier redirect_uri refresh_token]} authorization]
                 (swap! control update :grants conj grant_type)
                 (cond
                   (not= authorization (issuer/basic client-id client-secret))
                   (respond 401 {"error" "invalid_client"})

                   (:reject @control) (respond 400 {"error" "invalid_grant"})

                   (= "authorization_code" grant_type)
                   (let [[before _] (swap-vals! codes dissoc code)
                         q (get before code)]
                     (if (and q
                              (= redirect_uri (q "redirect_uri"))
                              (= (q "code_challenge")
                                 (session/b64url (session/sha256 (str code_verifier)))))
                       (respond 200 (tokens {:nonce (q "nonce")}))
                       (respond 400 {"error" "invalid_grant"})))

                   :else
                   (let [[before _] (swap-vals! refreshes dissoc refresh_token)]
                     (if-let [grant (get before refresh_token)]
                       (respond 200 (tokens grant))
                       (respond 400 {"error" "invalid_grant"})))))
         server (jetty/start
                 (fn [{:keys [uri query-string body headers]}]
                   (if (:down @control)
                     (respond 503 {})
                     (case uri
                       "/.well-known/openid-configuration"
                       (respond 200 {"issuer" @url
                                     "jwks_uri" (str @url "/jwks")
                                     "authorization_endpoint" (str @url "/authorize")
                                     "token_endpoint" (str @url "/token")
                                     "end_session_endpoint" (str @url "/logout")})
                       "/jwks" (respond 200 {"keys" [(assoc (update-keys (keys/public-key->jwk (:public pair)) name)
                                                            "kid" "k1" "use" "sig")]})
                       "/authorize" (authorize (codec/form-decode query-string))
                       "/token" (token (codec/form-decode (slurp body)) (get headers "authorization"))
                       "/logout" {:status 200 :headers {"Content-Type" "text/plain"}
                                  :body "Signed out at the test issuer"}
                       (respond 404 {}))))
                 {:host "127.0.0.1" :port port})]
     (deliver url (str "http://127.0.0.1:" (:port (meta server))))
     {:url @url :control control :pair pair :stop server})))

(defn location
  "Where the issuer sends a browser from url."
  [url]
  (let [resp (.send (HttpClient/newHttpClient)
                    (.build (HttpRequest/newBuilder (URI. url)))
                    (HttpResponse$BodyHandlers/discarding))]
    (.orElse (.firstValue (.headers resp) "location") nil)))

;;; a browser

(def host "wf.test")

(def origin (str "http://" host))

(defn browser
  "A client of the Ring handler h with a cookie jar. headers go with every request."
  ([h] (browser h {}))
  ([h headers] {:handler h :jar (atom (sorted-map)) :headers headers}))

(defn set-cookies
  [response]
  (let [v (get-in response [:headers "Set-Cookie"])]
    (cond (nil? v) [] (string? v) [v] :else (vec v))))

(defn- store
  [jar response]
  (doseq [line (set-cookies response)
          :let [[pair & attrs] (str/split line #"; ")
                [k v] (str/split pair #"=" 2)]]
    (if (some #{"Max-Age=0"} attrs)
      (swap! jar dissoc k)
      (swap! jar assoc k v))))

(defn- multipart-body
  "A part value is text, or {:filename :type :content} for a file."
  ^bytes [boundary parts]
  (let [out (ByteArrayOutputStream.)
        add! (fn [x] (.write out (if (string? x) (.getBytes ^String x "UTF-8") ^bytes x)))]
    (doseq [[k v] parts]
      (add! (str "--" boundary "\r\nContent-Disposition: form-data; name=\"" k "\""))
      (if (map? v)
        (do (add! (str "; filename=\"" (:filename v) "\"\r\nContent-Type: " (:type v) "\r\n\r\n"))
            (add! (:content v)))
        (add! (str "\r\n\r\n" v)))
      (add! "\r\n"))
    (add! (str "--" boundary "--\r\n"))
    (.toByteArray out)))

(defn send!
  "uri may carry a query. :form is sent urlencoded and :multipart as multipart/form-data, with
   this origin unless headers say."
  [{:keys [handler jar headers]} method uri & {:keys [form multipart] extra :headers}]
  (let [[path query] (str/split uri #"\?" 2)
        cookie (str/join "; " (for [[k v] @jar] (str k "=" v)))
        response (handler
                  (cond-> {:request-method method :uri path :scheme :http
                           :headers (into {} (remove (comp nil? val))
                                          (merge {"host" host}
                                                 (when-not (= :get method) {"origin" origin})
                                                 (when (seq cookie) {"cookie" cookie})
                                                 (when multipart
                                                   {"content-type" "multipart/form-data; boundary=b0"})
                                                 headers
                                                 extra))}
                    query (assoc :query-string query)
                    form (assoc :body (ByteArrayInputStream. (.getBytes (codec/form-encode form) "UTF-8")))
                    multipart (assoc :body (ByteArrayInputStream. (multipart-body "b0" multipart)))))]
    (store jar response)
    response))

(defn path-of
  "The path and query of a url."
  [url]
  (let [u (URI. url)]
    (str (.getRawPath u) (some->> (.getRawQuery u) (str "?")))))

(defn sign-in
  "Follows the code flow from login to the response of the callback."
  ([b] (sign-in b ""))
  ([b base]
   (let [login (send! b :get (str base "/auth/login?return=" (codec/url-encode (str base "/"))))]
     (send! b :get (path-of (location (get-in login [:headers "Location"])))))))

(defn csrf
  [page]
  (second (re-find #"name=\"csrf\" type=\"hidden\" value=\"([^\"]+)\"" (:body page))))

(defn claims
  "The claims of a bearer header, unverified."
  [authorization]
  (json/read-json (String. (.decode (Base64/getUrlDecoder)
                                    ^String (second (str/split authorization #"\."))))))
