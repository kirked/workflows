;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.auth-test
  "Sign-in, sessions and the browser controls, against a local issuer."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [wf.ui.handler :as handler]
            [wf.ui.security :as security]
            [wf.ui.session :as session]
            [wf.ui.support :as s :refer [send!]])
  (:import (java.util Base64)))

(def ^:private issuer (atom nil))
(def ^:private clock (atom nil))

(use-fixtures :each
  (fn [f]
    (let [[c advance] (s/test-clock)
          i (s/issuer {:clock c})]
      (reset! clock {:clock c :advance advance})
      (reset! issuer i)
      (try (f) (finally ((:stop i)))))))

(defn- advance!
  [seconds]
  ((:advance @clock) seconds))

(defn- control!
  [& kvs]
  (apply swap! (:control @issuer) assoc kvs))

(defn- refreshes
  []
  (count (filter #{"refresh_token"} (:grants @(:control @issuer)))))

(defn- new-key
  []
  (.encodeToString (Base64/getEncoder) (session/random-bytes 32)))

(def ^:private signing-key (new-key))

(defn- config
  [& {:as overrides}]
  (merge-with (fn [a b] (if (map? a) (merge a b) b))
              {:base-path ""
               :public-url nil
               :auth {:mode :oidc
                      :oidc {:issuer (:url @issuer) :client-id s/client-id :client-secret s/client-secret
                             :scopes ["openid" "offline_access"] :authorize-params {}}}
               :session {:key signing-key :old-keys [] :idle-minutes 30 :max-hours 12}}
              overrides))

(def ^:private everything {:authorization? false :rules []})

(defn- ui
  "A handler whose core records the bearer tokens it is sent and answers /api/me with who."
  [& {:keys [cfg seen who] :or {cfg (config) seen (atom []) who everything}}]
  (handler/handler {:api (fn [request]
                           (let [authorization (get-in request [:headers "authorization"])
                                 claims (s/claims authorization)]
                             (swap! seen conj authorization)
                             {:status 200 :body (merge {:user-id (get claims "sub")
                                                        :groups (get claims "groups")}
                                                       who)}))
                    :config cfg
                    :clock (:clock @clock)}))

(defn- signed-in
  [h]
  (doto (s/browser h) s/sign-in))

(defn- session-jar
  [b]
  (into {} (filter #(str/starts-with? (key %) "wf_session")) @(:jar b)))

(defn- to-login?
  [{:keys [status headers]}]
  (and (= 303 status) (str/starts-with? (get headers "Location") "/auth/login")))

(defn- theme
  [b extra & {:keys [headers]}]
  (send! b :post "/theme" :form (merge {"theme" "dark"} extra) :headers headers))

(deftest code-flow
  (let [seen (atom [])
        b (s/browser (ui :seen seen))
        first-answer (send! b :get "/runs?a=1")]
    (is (= 303 (:status first-answer)))
    (is (= "/auth/login?return=%2Fruns%3Fa%3D1" (get-in first-answer [:headers "Location"])))
    (let [login (send! b :get (get-in first-answer [:headers "Location"]))
          authorize (get-in login [:headers "Location"])
          [cookie] (s/set-cookies login)]
      (is (str/starts-with? authorize (str (:url @issuer) "/authorize?")))
      (doseq [part ["response_type=code" "code_challenge_method=S256" "code_challenge=" "state=" "nonce="
                    "scope=openid+offline_access" "redirect_uri=http%3A%2F%2Fwf.test%2Fauth%2Fcallback"]]
        (is (str/includes? authorize part) part))
      (is (re-find #"^wf_login=[^;]+; Path=/; Max-Age=600; Secure; HttpOnly; SameSite=Lax$" cookie))
      (let [done (send! b :get (s/path-of (s/location authorize)))]
        (is (= 303 (:status done)))
        (is (= "/runs?a=1" (get-in done [:headers "Location"])))
        (is (nil? (get @(:jar b) "wf_login")))
        (let [session (first (filter #(str/starts-with? % "wf_session_0=1~") (s/set-cookies done)))]
          (is (re-find #"; Path=/; Max-Age=43200; Secure; HttpOnly; SameSite=Lax$" (str session)))
          (testing "sealed: neither tokens nor the user can be read"
            (is (not (re-find #"alice|eyJzdWI" (str session))))))))
    (let [page (send! b :get "/runs")]
      (is (= 200 (:status page)))
      (is (str/includes? (:body page) "<p class=\"who\">alice</p>"))
      (is (str/includes? (:body page) "<p class=\"groups\">ops</p>"))
      (is (str/includes? (:body page) "action=\"/auth/logout\""))
      (is (str/includes? (:body page) (str "hx-headers:inherited=\"{&quot;x-csrf-token&quot;:&quot;"
                                           (s/csrf page)))))
    (is (= "alice" (get (s/claims (peek @seen)) "sub")))))

(deftest public-https-address
  (let [b (s/browser (ui :cfg (config :public-url "https://wf.example")))
        login (send! b :get "/auth/login")]
    (is (str/starts-with? (first (s/set-cookies login)) "__Host-wf_login="))
    (is (str/includes? (get-in login [:headers "Location"])
                       "redirect_uri=https%3A%2F%2Fwf.example%2Fauth%2Fcallback"))))

(deftest refused-sign-ins
  (let [h (ui)
        start (fn [b]
                (-> (send! b :get "/auth/login?return=%2Fruns") (get-in [:headers "Location"]) s/location s/path-of))
        refused (fn [status b response]
                  (is (= status (:status response)))
                  (is (empty? (session-jar b)))
                  (is (str/includes? (:body response) "Sign in</a>")))]
    (testing "another state"
      (let [b (s/browser h)]
        (refused 400 b (send! b :get (str/replace (start b) #"state=[^&]+" "state=x")))))
    (testing "another browser"
      (let [b (s/browser h)]
        (refused 400 b (send! b :get (start (s/browser h))))))
    (testing "too late"
      (let [b (s/browser h) callback (start b)]
        (advance! 601)
        (refused 400 b (send! b :get callback))))
    (testing "the provider says no"
      (let [b (s/browser h)
            callback (start b)]
        (refused 401 b (send! b :get (str/replace callback #"code=[^&]+" "error=access_denied")))))
    (testing "a code it does not know"
      (let [b (s/browser h)]
        (refused 401 b (send! b :get (str/replace (start b) #"code=[^&]+" "code=x")))))
    (testing "an ID token for another request"
      (control! :wrong-nonce true)
      (let [b (s/browser h)]
        (refused 401 b (send! b :get (start b)))))))

(deftest no-open-redirect
  (doseq [target ["https%3A%2F%2Fevil.test%2F" "%2F%2Fevil.test" "%2F%5Cevil.test" "%2Fauth%2Flogout"]]
    (let [b (s/browser (ui))
          login (send! b :get (str "/auth/login?return=" target))
          done (send! b :get (s/path-of (s/location (get-in login [:headers "Location"]))))]
      (is (= "/" (get-in done [:headers "Location"])) target))))

(deftest provider-down
  (control! :down true)
  (is (= 503 (:status (send! (s/browser (ui)) :get "/auth/login")))))

(deftest forged-and-expired-cookies
  (let [h (ui)
        b (signed-in h)
        [k v] (first (session-jar b))
        with (fn [cookie] (send! (s/browser h {"cookie" cookie}) :get "/"))]
    (is (= 200 (:status (send! b :get "/"))))
    (testing "altered, garbled, unsigned"
      (doseq [bad [(str (subs v 0 (- (count v) 8)) "AAAAAAAA")
                   "1~garbage"
                   "1~eyJhbGciOiJub25lIn0..e30."
                   "6~x"]]
        (is (to-login? (with (str k "=" bad))) bad)))
    (testing "sealed with another key, or for another purpose"
      (let [payload {:user "mallory" :csrf "x" :created 0 :seen 0}]
        (doseq [token [(session/seal (session/keyring {:key (new-key) :old-keys []}) "session" payload)
                       (session/seal (session/keyring {:key signing-key :old-keys []}) "login" payload)]]
          (is (to-login? (with (str k "=1~" token)))))))
    (testing "idle"
      (advance! (* 31 60))
      (let [answer (send! b :get "/")]
        (is (to-login? answer))
        (is (empty? (session-jar b)))))
    (testing "absolute lifetime, however busy"
      (control! :access-seconds 100000)
      (let [b (signed-in h)]
        (dotimes [_ 35]
          (advance! (* 20 60))
          (is (= 200 (:status (send! b :get "/")))))
        (advance! (* 20 60))
        (is (to-login? (send! b :get "/")))))))

(deftest polling-does-not-keep-a-session
  (control! :access-seconds 100000)
  (let [b (signed-in (ui))]
    (dotimes [_ 2]
      (advance! (* 14 60))
      (is (= 200 (:status (send! b :get "/" :headers {"hx-request" "true" "wf-poll" "true"})))))
    (advance! (* 3 60))
    (is (to-login? (send! b :get "/")))))

(deftest key-rotation
  (let [b (signed-in (ui))
        rotated (new-key)
        with-keys (fn [k old]
                    (assoc (s/browser (ui :cfg (config :session {:key k :old-keys old}))) :jar (atom @(:jar b))))]
    (is (= 200 (:status (send! (with-keys rotated [signing-key]) :get "/"))))
    (is (to-login? (send! (with-keys rotated []) :get "/")))))

(deftest large-sessions-are-split
  (control! :padding (apply str (repeatedly 90 session/random-token)))
  (let [h (ui)
        b (signed-in h)
        parts (count (session-jar b))]
    (is (< 1 parts))
    (is (every? #(< (count %) 3900) (vals (session-jar b))))
    (is (= 200 (:status (send! b :get "/"))))
    (testing "a missing part is no session"
      (is (to-login? (send! (s/browser h {"cookie" (str "wf_session_0=" (get (session-jar b) "wf_session_0"))})
                            :get "/"))))
    (testing "parts no longer needed are removed"
      (control! :padding nil)
      (advance! 290)
      (is (= 200 (:status (send! b :get "/"))))
      (is (= 1 (count (session-jar b)))))))

(deftest csrf-and-origin
  (let [h (ui)
        b (signed-in h)
        token (s/csrf (send! b :get "/"))]
    (testing "token in the form or the header"
      (is (= 303 (:status (theme b {"csrf" token}))))
      (is (= 303 (:status (theme b {} :headers {"x-csrf-token" token})))))
    (testing "no token, another, another session's"
      (is (= 403 (:status (theme b {}))))
      (is (= 403 (:status (theme b {"csrf" "x"}))))
      (is (= 403 (:status (theme b {"csrf" (s/csrf (send! (signed-in h) :get "/"))})))))
    (testing "no Origin, or a foreign one"
      (doseq [origin [nil "null" "http://evil.test" "https://wf.test" "http://wf.test:81"]]
        (let [answer (theme b {"csrf" token} :headers {"origin" origin})]
          (is (= 403 (:status answer)) origin)
          (is (empty? (s/set-cookies answer)) origin))))
    (testing "the configured address counts, not the Host header"
      (let [b (s/browser (ui :cfg (config :public-url "http://wf.example")))]
        (is (= 403 (:status (send! b :post "/theme" :form {}))))
        (is (= 401 (:status (send! b :post "/theme" :form {} :headers {"origin" "http://wf.example"}))))))
    (testing "without a session"
      (is (= 401 (:status (theme (s/browser h) {"csrf" token})))))
    (testing "large bodies"
      (is (= 413 (:status (theme b {"csrf" token "x" (apply str (repeat security/max-form-bytes "a"))})))))))

(deftest refresh
  (let [seen (atom [])
        h (ui :seen seen)
        b (signed-in h)
        stale @(:jar b)]
    (send! b :get "/")
    (advance! 280)
    (testing "once for concurrent requests, rotating the refresh token"
      (let [copies (repeatedly 8 #(assoc (s/browser h) :jar (atom stale)))
            answers (->> copies (mapv #(future (send! % :get "/"))) (mapv deref))]
        (is (every? #(= 200 (:status %)) answers))
        (is (= 1 (refreshes)))
        (is (= 1 (count (set (take-last 8 @seen)))))))
    (testing "a late request with the old cookie gets the same tokens"
      (is (= 200 (:status (send! (assoc (s/browser h) :jar (atom stale)) :get "/"))))
      (is (= 1 (refreshes))))
    (testing "and the new cookie carries on"
      (send! b :get "/")
      (advance! 280)
      (is (= 200 (:status (send! b :get "/"))))
      (is (= 2 (refreshes))))))

(deftest refresh-failures
  (let [h (ui)
        b (signed-in h)]
    (advance! 280)
    (testing "while the provider is down the token serves until it expires"
      (control! :down true)
      (is (= 200 (:status (send! b :get "/"))))
      (advance! 30)
      (is (= 503 (:status (send! b :get "/"))))
      (is (seq (session-jar b)))
      (control! :down false)
      (is (= 200 (:status (send! b :get "/")))))
    (testing "a refused refresh ends the session"
      (control! :reject true)
      (advance! 290)
      (let [answer (send! b :get "/")]
        (is (to-login? answer))
        (is (empty? (session-jar b)))))))

(deftest htmx-without-a-session
  (let [answer (send! (s/browser (ui)) :get "/runs/x"
                      :headers {"hx-request" "true" "hx-current-url" "http://wf.test/runs?state=active"})]
    (is (= 401 (:status answer)))
    (is (= "/auth/login?return=%2Fruns%3Fstate%3Dactive" (get-in answer [:headers "HX-Redirect"])))))

(deftest every-response-has-the-headers
  (let [h (ui)
        b (signed-in h)
        page (send! b :get "/")
        anonymous (s/browser h)
        asset (second (re-find #"href=\"(/assets/app\.[0-9a-f]+\.css)\"" (:body page)))
        responses {:page page
                   :fragment (send! b :get "/runs" :headers {"hx-request" "true"})
                   :asset (send! b :get asset)
                   :missing (send! b :get "/nope")
                   :method (send! b :post "/runs" :form {"csrf" (s/csrf page)})
                   :redirect (send! anonymous :get "/")
                   :unauthenticated (send! anonymous :post "/theme" :form {})
                   :forbidden (theme b {})
                   :login (send! anonymous :get "/auth/login")
                   :callback (send! anonymous :get "/auth/callback")
                   :signed-out (send! anonymous :get "/auth/signed-out")
                   :outside (send! (s/browser (ui :cfg (config :base-path "/ui"))) :get "/x")}]
    (doseq [[k {:keys [headers]}] responses
            [name value] security/headers
            :when (not (and (= :asset k) (= "Cache-Control" name)))]
      (is (= value (get headers name)) (str k " " name)))
    (is (str/includes? (get security/headers "Content-Security-Policy") "default-src 'self'"))
    (is (str/includes? (get security/headers "Content-Security-Policy") "frame-ancestors 'none'"))
    (is (not (str/includes? (get security/headers "Content-Security-Policy") "unsafe")))))

(deftest https-only-gets-hsts
  (let [hsts (fn [cfg]
               (let [b (s/browser (ui :cfg cfg))]
                 (get-in (send! b :get "/auth/signed-out") [:headers "Strict-Transport-Security"])))]
    (is (= "max-age=31536000" (hsts (config :public-url "https://wf.example.com"))))
    (is (nil? (hsts (config :public-url "http://localhost:8090"))))))

(deftest sign-out
  (let [h (ui)
        b (signed-in h)
        token (s/csrf (send! b :get "/"))]
    (is (= 403 (:status (send! b :post "/auth/logout" :form {}))))
    (is (seq (session-jar b)))
    (let [{:keys [status body]} (send! b :post "/auth/logout" :form {"csrf" token})
          [_ target] (re-find #"content=\"0;url=([^\"]+)\" http-equiv=\"refresh\"" body)]
      (is (= 200 status))
      (is (str/starts-with? target (str (:url @issuer) "/logout?")))
      (is (str/includes? target "client_id=wf-ui"))
      (is (str/includes? target "post_logout_redirect_uri=http%3A%2F%2Fwf.test%2Fauth%2Fsigned-out"))
      (is (empty? (session-jar b)))
      (is (to-login? (send! b :get "/"))))))

(deftest visibility
  (let [body (fn [who] (:body (send! (signed-in (ui :who who)) :get "/")))
        rule (fn [type rtype & permissions]
               {:type type :user-id "*" :resource-type rtype :resource-id "*" :permissions (vec permissions)})
        links #(set (map second (re-seq #"href=\"(/[a-z]+)\">" %)))]
    (is (= #{"/definitions" "/runs" "/incidents" "/jobs" "/batches" "/reports" "/admin"}
           (links (body everything))))
    (is (= #{} (links (body {:authorization? true :rules []}))))
    (is (= #{"/batches"}
           (links (body {:authorization? true
                         :rules [(rule :global 13 :read)]}))))
    (is (= #{} (links (body {:authorization? true :rules [(rule :revoke 13 :read)]}))))))

;;; gateway

(defn- gateway-ui
  [& {:as gateway}]
  (handler/handler {:api (fn [request]
                           (let [token (get-in request [:headers "authorization"])]
                             (if (= "Bearer bad" token)
                               {:status 401 :error :unauthenticated}
                               {:status 200 :body (assoc everything :user-id (subs token 7) :groups [])})))
                    :config (config :auth {:mode :gateway
                                           :gateway (merge {:header "X-Token"} gateway)})
                    :clock (:clock @clock)}))

(deftest gateway
  (let [h (gateway-ui)
        as (fn [b token] (assoc b :headers (if token {"x-token" token} {})))
        b (s/browser h)
        page (send! (as b "alice") :get "/")]
    (is (= 200 (:status page)))
    (is (str/includes? (:body page) "<p class=\"who\">alice</p>"))
    (is (not (str/includes? (:body page) "Sign out")))
    (is (= 303 (:status (theme (as b "alice") {"csrf" (s/csrf page)}))))
    (is (= 303 (:status (theme (as b "Bearer alice") {"csrf" (s/csrf page)}))))
    (is (= 403 (:status (theme (as b "alice") {}))))
    (testing "no token, or one the core refuses"
      (is (= 401 (:status (send! (as (s/browser h) nil) :get "/"))))
      (is (= 401 (:status (send! (as (s/browser h) "bad") :get "/")))))
    (testing "another user behind the gateway gets a new session"
      (is (= 403 (:status (theme (as b "bob") {"csrf" (s/csrf page)}))))
      (let [other (send! (as b "bob") :get "/")]
        (is (str/includes? (:body other) "<p class=\"who\">bob</p>"))
        (is (not= (s/csrf page) (s/csrf other)))))))

(deftest gateway-sign-out
  (let [b (assoc (s/browser (gateway-ui :logout-url "https://gw.example/bye")) :headers {"x-token" "alice"})
        page (send! b :get "/")
        answer (send! b :post "/auth/logout" :form {"csrf" (s/csrf page)})]
    (is (str/includes? (:body answer) "content=\"0;url=https://gw.example/bye\""))
    (is (empty? (session-jar b)))))
