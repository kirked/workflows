;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.system-test
  "Both modes, against a real core."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ring.util.codec :as codec]
            [unit.wf.auth.support :as issuer]
            [wf.config :as core-config]
            [wf.system :as core]
            [wf.ui.api :as api]
            [wf.ui.config :as ui-config]
            [wf.ui.support :as support]
            [wf.ui.system :as ui])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(defn- client
  "Keeps cookies and, unlike a browser, sends the Secure ones over http to the loopback."
  []
  (let [jar (atom {})
        http (HttpClient/newHttpClient)]
    (fn send
      ([url] (send url nil {}))
      ([url form headers]
       (let [b (HttpRequest/newBuilder (URI. url))
             cookie (str/join "; " (for [[k v] @jar] (str k "=" v)))
             _ (when (seq cookie) (.header b "Cookie" cookie))
             _ (doseq [[k v] headers] (.header b k v))
             _ (when form (.POST b (HttpRequest$BodyPublishers/ofString (codec/form-encode form))))
             resp (.send http (.build b) (HttpResponse$BodyHandlers/ofString))]
         (doseq [line (.allValues (.headers resp) "set-cookie")
                 :let [[pair & attrs] (str/split line #"; ")
                       [k v] (str/split pair #"=" 2)]]
           (if (some #{"Max-Age=0"} attrs) (swap! jar dissoc k) (swap! jar assoc k v)))
         {:status (.statusCode resp)
          :location (.orElse (.firstValue (.headers resp) "location") nil)
          :body (.body resp)})))))

(defn- absolute
  [from location]
  (str (.resolve (URI. from) ^String location)))

(defn- follow
  "[url response] after redirects."
  [send url]
  (loop [url url n 0]
    (let [{:keys [status location] :as resp} (send url)]
      (if (and (#{302 303} status) (< n 6))
        (recur (absolute url location) (inc n))
        [url resp]))))

(defn- page?
  [{:keys [status body]}]
  (and (= 200 status) (str/includes? body "<title>Home - Workflow</title>")))

(defn- check-signed-in
  "Signs in by the code flow, uses a protected page and the theme switch, and signs out."
  [root base issuer]
  (let [send (client)
        [url home] (follow send (str root base "/"))]
    (is (= (str root base "/") url))
    (is (page? home))
    (testing "the core accepts the token and names the user"
      (is (str/includes? (:body home) "<p class=\"who\">alice</p>"))
      (is (str/includes? (:body home) "<p class=\"groups\">ops</p>")))
    (doseq [[_ path] (re-seq #"(?:href|src)=\"([^\"]*/assets/[^\"]+)\"" (:body home))]
      (is (= 200 (:status (send (str root path)))) path))
    (let [token (support/csrf home)
          headers {"Origin" root "Content-Type" "application/x-www-form-urlencoded"}]
      (is (= 303 (:status (send (str root base "/theme") {"theme" "dark" "csrf" token} headers))))
      (let [out (send (str root base "/auth/logout") {"csrf" token} headers)]
        (is (= 200 (:status out)))
        (is (str/includes? (:body out) (str issuer "/logout?")))))
    (is (= 303 (:status (send (str root base "/")))))))

(defn- oidc
  [url]
  {:mode :oidc
   :oidc {:issuer url :client-id support/client-id :client-secret support/client-secret}})

(defn- with-issuer
  "Runs (f issuer) with a core that trusts it."
  [f]
  (let [{:keys [url stop] :as issuer} (support/issuer)
        core-settings core-config/load-config]
    (try
      (with-redefs [core-config/load-config
                    (fn [& args]
                      (assoc (apply core-settings args) :auth/oidc {:issuer url
                                                                    :audience support/audience
                                                                    :user-claim ["sub"]
                                                                    :groups-claim ["groups"]
                                                                    :group-map {"ops" "ops"}}))]
        (f issuer))
      (finally (stop)))))

(defn- with-ui-auth
  "Runs f with auth merged into the embedded UI's settings."
  [auth f]
  (let [load-config ui-config/load-config]
    (with-redefs [ui-config/load-config
                  (fn [& args]
                    (update (apply load-config args) :auth
                            #(merge-with (fn [a b] (if (map? a) (merge a b) b)) % auth)))]
      (f))))

(deftest embedded
  (with-issuer
    (fn [{:keys [url]}]
      (with-ui-auth
        (assoc-in (oidc url) [:oidc :scopes] ["openid"])
        (fn []
          (let [port (core/start {:profile :local :http {:port 0} :ui {:enabled? true}})
                root (str "http://127.0.0.1:" port)]
            (try
              (check-signed-in root "/ui" url)
              (is (= 200 (:status ((client) (str root "/api/status/live")))))
              (finally (core/stop)))))))))

(deftest embedded-refuses-to-start-without-sign-in
  (with-ui-auth
    {:oidc {:issuer nil}}
    (fn []
      (try
        (let [e (is (thrown? Exception (core/start {:profile :local :http {:port 0} :ui {:enabled? true}})))]
          (is (re-find #"issuer" (str (ex-message (ex-cause e))))))
        (finally (core/stop))))))

(deftest standalone
  (with-issuer
    (fn [{:keys [url pair]}]
      (let [core-port (core/start {:profile :local :http {:port 0}})
            core-url (str "http://127.0.0.1:" core-port)]
        (try
          (testing "code flow"
            (let [port (ui/start {:profile :test :core-url core-url :auth (oidc url)})]
              (try
                (is (not= core-port port))
                (check-signed-in (str "http://127.0.0.1:" port) "" url)
                (testing "the client reaches the core"
                  (let [call (api/http {:url core-url})]
                    (is (= 200 (:status (call {:method :get :path "/api/status/live"}))))
                    (is (= :unauthenticated (:error (call {:method :get :path "/api/runs"}))))))
                (finally (ui/stop)))))
          (testing "gateway"
            (let [port (ui/start {:profile :test :core-url core-url
                                  :auth {:mode :gateway :gateway {:header "x-gateway-token"}}})
                  now (quot (System/currentTimeMillis) 1000)
                  token (issuer/sign pair {"iss" url "aud" support/audience "sub" "bob"
                                           "iat" now "exp" (+ now 300)})]
              (try
                (let [send (client)
                      home (str "http://127.0.0.1:" port "/")]
                  (is (= 401 (:status (send home))))
                  (is (str/includes? (:body (send home nil {"x-gateway-token" token}))
                                     "<p class=\"who\">bob</p>"))
                  (is (= 401 (:status (send home nil {"x-gateway-token" (str token "x")})))))
                (finally (ui/stop)))))
          (finally (core/stop)))))))

(deftest core-without-the-ui
  (let [port (core/start {:profile :local :http {:port 0}})]
    (try
      (is (not= 200 (:status ((client) (str "http://127.0.0.1:" port "/ui")))))
      (is (= 200 (:status ((client) (str "http://127.0.0.1:" port "/api/status/live")))))
      (finally (core/stop)))))
