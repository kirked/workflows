;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.auth.core-test
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [unit.wf.auth.support :as s]
            [wf.auth.core :as auth]
            [wf.http.routes :as routes]))

(def ^:private whoami
  ["/whoami" {:get {:handler (fn [req]
                               {:status 200
                                :body   {:principal (:wf/principal req)
                                         :headers   (keys (:headers req))}})}}])

(defn- app
  [config accounts & [opts]]
  (routes/handler {:auth         (auth/authenticator config accounts (or opts {}))
                   :extra-routes [whoami]}))

(defn- call
  [h headers & {:keys [uri addr] :or {uri "/whoami" addr "10.0.0.1"}}]
  (let [r (h {:request-method :get :uri uri :headers headers :remote-addr addr})]
    (cond-> r (string? (:body r)) (update :body json/read-json :key-fn keyword))))

(defn- bearer
  [h token]
  (call h {"authorization" (str "Bearer " token)}))
(defn- who
  [r]
  (get-in r [:body :principal]))

(defn- oidc
  [url & {:as extra}]
  {:auth/mode :direct
   :auth/oidc (merge {:issuer url :audience "workflow"
                      :user-claim ["preferred_username"] :groups-claim ["realm_access" "roles"]
                      :group-map {"ops" "wf-operator"}}
                     extra)})

(defn- claims
  [url & {:as extra}]
  (let [now (quot (System/currentTimeMillis) 1000)]
    (merge {"iss" url "aud" "workflow" "exp" (+ now 600) "preferred_username" "ann"
            "realm_access" {"roles" ["ops" "unmapped"]}}
           extra)))

(deftest bearer-tokens
  (let [k (s/key-pair "k1")
        {:keys [url stop]} (s/issuer k)
        h (app (oidc url) (s/accounts (atom {}) (atom 0)))
        now (quot (System/currentTimeMillis) 1000)
        status #(:status (bearer h %))]
    (try
      (is (= {:user-id "ann" :groups ["wf-operator"] :method "oidc"}
             (who (bearer h (s/sign k (claims url))))))
      (is (= 200 (status (s/sign k (claims url "aud" ["other" "workflow"])))))
      (testing "rejections"
        (doseq [c [(claims url "aud" "other")
                   (claims url "iss" "http://elsewhere")
                   (claims url "exp" (- now 3600))
                   (dissoc (claims url) "exp")
                   (claims url "nbf" (+ now 3600))
                   (dissoc (claims url) "preferred_username")]]
          (is (= 401 (status (s/sign k c))) (pr-str c))))
      (testing "within skew"
        (is (= 200 (status (s/sign k (claims url "exp" (- now 20)))))))
      (testing "bad signature"
        (is (= 401 (status (s/sign (assoc (s/key-pair "k1") :kid "k1") (claims url)))))
        (let [[hd _ sig] (str/split (s/sign k (claims url)) #"\.")]
          (is (= 401 (status (str hd "." (s/b64 (json/write-json-str (claims url "preferred_username" "root")))
                                  "." sig))))))
      (testing "alg none and HMAC"
        (let [body (s/b64 (json/write-json-str (claims url)))]
          (doseq [alg ["none" "None" "HS256"]]
            (let [hd (s/b64 (json/write-json-str {"alg" alg "kid" "k1"}))]
              (is (= 401 (status (str hd "." body "."))))
              (is (= 401 (status (str hd "." body ".c2ln"))))))))
      (is (= 401 (status "garbage")))
      (let [r (call h {})]
        (is (= 401 (:status r)))
        (is (not (get-in r [:headers "WWW-Authenticate"]))))
      (is (= 401 (:status (call h {"authorization" (s/basic "ann" "pw")}))) "basic disabled")
      (finally (stop)))))

(deftest algorithm-allowlist
  (let [k (s/key-pair "k1")
        {:keys [url stop]} (s/issuer k)
        h (app (oidc url :algorithms [:es256]) (s/accounts (atom {}) (atom 0)))]
    (try
      (is (= 401 (:status (bearer h (s/sign k (claims url))))))
      (finally (stop)))))

(deftest key-rotation
  (let [k1 (s/key-pair "k1")
        k2 (s/key-pair "k2")
        {:keys [url stop fetches] ks :keys} (s/issuer k1)
        offset (atom 0)
        h (app (oidc url :clock-skew 600) (s/accounts (atom {}) (atom 0))
               {:clock #(+ (System/currentTimeMillis) @offset)})
        status #(:status (bearer h (s/sign % (claims url "exp" (+ 9000 (quot (System/currentTimeMillis) 1000))))))]
    (try
      (is (= 200 (status k1)))
      (is (= 200 (status k1)))
      (is (= 1 @fetches))
      (reset! ks [k2])
      (testing "unknown kid is rate limited"
        (is (= 401 (status k2)))
        (is (= 1 @fetches)))
      (reset! offset 61000)
      (is (= 200 (status k2)))
      (is (= 2 @fetches))
      (is (= 401 (status k1)))
      (is (= 2 @fetches))
      (testing "withdrawn keys go when the cache ages out"
        (reset! ks [k1])
        (reset! offset (+ 61000 3600000))
        (is (= 401 (status k2)))
        (is (= 200 (status k1))))
      (finally (stop)))))

(deftest provider-unavailable
  (let [k (s/key-pair "k1")
        url "http://127.0.0.1:1"
        h (app (oidc url) (s/accounts (atom {}) (atom 0)))]
    (is (= 503 (:status (bearer h (s/sign k (claims url))))))))

(deftest overlapping-identities
  (let [k (s/key-pair "k1")
        {:keys [url stop]} (s/issuer k)
        db (atom {"ann" {:password "pw" :revision 1 :groups ["local"]}})
        accounts (s/accounts db (atom 0))]
    (try
      (let [r (bearer (app (oidc url) accounts) (s/sign k (claims url)))]
        (is (= 403 (:status r)))
        (is (= "AuthorizationException" (get-in r [:body :type]))))
      (is (= ["wf-operator" "local"]
             (:groups (who (bearer (app (oidc url :link-accounts? true) accounts) (s/sign k (claims url)))))))
      (finally (stop)))))

(deftest basic-cache
  (let [db (atom {"ann" {:password "pw:x" :revision 1 :groups ["a"]}})
        n (atom 0)
        offset (atom 0)
        h (app {:auth/mode :direct :auth/basic {:enabled? true}} (s/accounts db n)
               {:clock #(+ (System/currentTimeMillis) @offset)})
        as #(call h {"authorization" (s/basic "ann" %)})]
    (is (= {:user-id "ann" :groups ["a"] :method "basic"} (who (as "pw:x"))))
    (swap! db assoc-in ["ann" :groups] ["b"])
    (is (= ["b"] (:groups (who (as "pw:x")))) "memberships are not cached")
    (is (= 1 @n))
    (testing "password change takes effect at once"
      (swap! db update "ann" assoc :password "new" :revision 2)
      (is (= 401 (:status (as "pw:x"))))
      (is (= 200 (:status (as "new"))))
      (is (= 3 @n)))
    (testing "expiry"
      (reset! offset 31000)
      (is (= 200 (:status (as "new"))))
      (is (= 4 @n)))
    (testing "lockout: a failure drops the cached success"
      (swap! db assoc-in ["ann" :locked?] true)
      (is (= 401 (:status (as "wrong"))))
      (is (= 401 (:status (as "new")))))
    (testing "deleted account"
      (swap! db assoc-in ["ann" :locked?] false)
      (is (= 200 (:status (as "new"))))
      (reset! db {})
      (is (= 401 (:status (as "new")))))
    (let [r (call h {"authorization" "Basic !!!"})]
      (is (= 401 (:status r)))
      (is (= "Basic realm=\"default\"" (get-in r [:headers "WWW-Authenticate"]))))
    (testing "health stays open"
      (is (= 200 (:status (call h {} :uri "/api/status/live"))))
      (is (= 200 (:status (call h {} :uri "/api/status/ready"))))
      (is (= 401 (:status (call h {} :uri "/engine-rest/version")))))))

(def ^:private gateway
  {:auth/mode :upstream
   :auth/upstream {:user-header "X-User" :groups-header "X-Groups"
                   :shared-secret-header "X-Proof" :shared-secret "s3cret"
                   :group-map {"ops" "wf-operator"}}})

(deftest upstream-headers
  (let [h (app gateway (s/accounts (atom {"local" {}}) (atom 0)))
        ok {"x-proof" "s3cret" "x-user" "ann" "x-groups" "ops, other"}]
    (let [r (call h ok)]
      (is (= {:user-id "ann" :groups ["wf-operator"] :method "upstream"} (who r)))
      (is (empty? (get-in r [:body :headers]))))
    (testing "spoofed or incomplete"
      (doseq [headers [(dissoc ok "x-proof")
                       (assoc ok "x-proof" "wrong")
                       (dissoc ok "x-user")
                       (assoc ok "x-user" "evil,ann")
                       {}]]
        (is (= 401 (:status (call h headers))) (pr-str headers))))
    (is (= 403 (:status (call h (assoc ok "x-user" "local")))))
    (is (= 200 (:status (call h ok :uri "/api/status/live"))))))

(deftest upstream-trusted-proxies
  (let [h (app {:auth/mode :upstream
                :auth/upstream {:user-header "X-User" :trusted-proxies ["10.0.0.1" "::1"]}}
               (s/accounts (atom {}) (atom 0)))
        headers {"x-user" "ann"}]
    (is (= 200 (:status (call h headers))))
    (is (= 200 (:status (call h headers :addr "0:0:0:0:0:0:0:1"))))
    (is (= 401 (:status (call h headers :addr "10.0.0.2"))))))

(deftest upstream-needs-proof
  (is (thrown? clojure.lang.ExceptionInfo
               (auth/authenticator {:auth/mode :upstream :auth/upstream {:user-header "X-User"}} {}))))
