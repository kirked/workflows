;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.auth.jwks-test
  (:require [charred.api :as json]
            [clojure.test :refer [deftest is testing]]
            [unit.wf.auth.support :as support]
            [unit.wf.stub :as stub]
            [wf.auth.jwks :as jwks]))

(defn- unavailable?
  [src kid]
  (try (jwks/find-key src kid) false
       (catch clojure.lang.ExceptionInfo e (boolean (::jwks/unavailable (ex-data e))))))

(defmacro with-servers [bindings & body]
  (if (empty? bindings)
    `(do ~@body)
    (let [[sym handler & more] bindings]
      `(let [~sym (stub/serve ~handler)]
         (try (with-servers ~more ~@body) (finally ((:stop ~sym))))))))

(defn- json-body
  [x]
  {:headers {"Content-Type" "application/json"} :body (json/write-json-str x)})

(deftest fetch-limits
  (let [kp (support/key-pair "k1")
        jwk (#'support/jwk kp)]
    (testing "the normal case"
      (let [iss (support/issuer kp)]
        (try (is (= "k1" (:kid (jwks/find-key (jwks/source {:issuer (:url iss)}) "k1"))))
             (finally ((:stop iss))))))
    (testing "a response over the size cap is not used"
      (let [iss (support/issuer kp)]
        (try (is (unavailable? (jwks/source {:issuer (:url iss) :max-bytes 100}) "k1"))
             (finally ((:stop iss))))))
    (testing "redirects are not followed"
      (with-servers [other (fn [_] (json-body {"keys" [jwk]}))
                     idp (fn [_] {:status 302 :headers {"Location" (str (:url other) "/jwks")}})]
        (is (unavailable? (jwks/source {:issuer (:url idp)}) "k1"))
        (is (empty? @(:requests other)))))
    (testing "a slow provider is abandoned at the deadline"
      (let [release (promise)]
        (with-servers [idp (fn [_] (deref release 3000 nil) {})]
          (try (let [t0 (System/currentTimeMillis)]
                 (is (unavailable? (jwks/source {:issuer (:url idp) :timeout-ms 200}) "k1"))
                 (is (< (- (System/currentTimeMillis) t0) 2500)))
               (finally (deliver release true))))))))

(deftest jwks-uri-rules
  (let [kp (support/key-pair "k1")
        jwk (#'support/jwk kp)]
    (with-servers [keys-host (fn [_] (json-body {"keys" [jwk]}))]
      (let [self (promise)]
        (with-servers [idp (fn [{:keys [path]}]
                             (if (= "/.well-known/openid-configuration" path)
                               (json-body {"issuer" @self
                                           "jwks_uri" (str "http://localhost:" (re-find #"\d+$" (:url keys-host)) "/jwks")})
                               {:status 404}))]
          (deliver self (:url idp))
          (testing "another host that resolves to a private address is refused"
            (is (unavailable? (jwks/source {:issuer (:url idp)}) "k1"))
            (is (empty? @(:requests keys-host))))
          (testing "unless the operator allows it"
            (is (= "k1" (:kid (jwks/find-key (jwks/source {:issuer (:url idp) :allow-private ["localhost"]}) "k1"))))))))
    (testing "https is not downgraded"
      (is (thrown-with-msg? Exception #"must use https"
                            (#'jwks/jwks-opts "https://idp.example" "http://idp.example/keys" nil)))
      (is (thrown-with-msg? Exception #"absolute"
                            (#'jwks/jwks-opts "https://idp.example" "file:///etc/passwd" nil)))
      (is (= {} (#'jwks/jwks-opts "https://idp.example" "https://IDP.example/keys" nil))))))
