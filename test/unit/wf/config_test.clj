;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.config-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.config :as config]))

(deftest local-profile
  (let [cfg (config/load-config :local)]
    (is (= :h2 (:db/kind cfg)))
    (is (= "127.0.0.1" (get-in cfg [:http :host])))
    (is (= 8080 (get-in cfg [:http :port])))))

(deftest test-profile
  (is (= 0 (get-in (config/load-config :test) [:http :port]))))

(deftest prod-refuses-h2-and-missing-url
  (testing "no WF_DB_URL in the environment"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid configuration" (config/load-config :prod))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown profile" (config/load-config :bogus))))

(defn- cfg-from
  [profile m]
  (let [f (java.io.File/createTempFile "wf-cfg" ".edn")]
    (try (spit f (pr-str m))
         (config/load-config profile f)
         (finally (.delete f)))))

(def ^:private base
  {:db/kind :postgres :db/url "jdbc:postgresql://db/wf"
   :http {:adapter 'wf.http.jetty/start :host "0.0.0.0" :port 8080}
   :auth/mode :direct
   :history/deletion {:mode :hide}
   :history/ttl {:enforce? false}})

(deftest validation
  (is (= :postgres (:db/kind (cfg-from :prod base))))
  (testing "prod refuses h2"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not allowed in the prod profile"
                          (cfg-from :prod (assoc base :db/kind :h2 :db/url "jdbc:h2:mem:x")))))
  (testing "bad port"
    (is (thrown? clojure.lang.ExceptionInfo (cfg-from :prod (assoc-in base [:http :port] 70000)))))
  (testing "unknown key"
    (is (thrown? clojure.lang.ExceptionInfo (cfg-from :prod (assoc base :nope 1)))))
  (testing "upstream needs proof of origin"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"shared secret"
                          (cfg-from :prod (assoc base :auth/mode :upstream
                                                 :auth/upstream {:user-header "X-User"})))))
  (testing "ttl enforcement needs a mode"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no :mode"
                          (cfg-from :prod (assoc base :history/ttl {:enforce? true}))))))

(deftest redaction
  (let [r (config/redact {:db/url "jdbc:postgresql://u:s3cret@db/wf?user=u&password=hunter2"
                          :db/password "p"
                          :http {:options {:key-password "k" :port 1}}})]
    (is (= "jdbc:postgresql://u:***@db/wf?user=u&password=***" (:db/url r)))
    (is (= "***" (:db/password r)))
    (is (= {:key-password "***" :port 1} (get-in r [:http :options])))))

(deftest body-limit-default
  (is (= 52428800 (get-in (config/load-config :local) [:http :max-body-bytes]))))

(deftest allow-private-validation
  (let [conn #(assoc base :connectors {:http {:allow-private %}})
        oidc #(assoc base :auth/oidc {:issuer "https://i.example" :audience "a" :user-claim ["sub"]
                                      :groups-claim ["g"] :jwks-allow-private %})]
    (is (= ["10.0.0.0/8" "*.internal"]
           (get-in (cfg-from :prod (conn ["10.0.0.0/8" "*.internal"])) [:connectors :http :allow-private])))
    (is (= ["fd00::/8"] (get-in (cfg-from :prod (oidc ["fd00::/8"])) [:auth/oidc :jwks-allow-private])))
    (doseq [bad ["10.0.0.0/33" "10.0.0.300" "fe80::/129"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":connectors :http :allow-private entry"
                            (cfg-from :prod (conn [bad]))) bad)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":jwks-allow-private entry"
                            (cfg-from :prod (oidc [bad]))) bad))))

(deftest telemetry-config
  (testing "OTel needs an endpoint when enabled"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs an :endpoint"
                          (cfg-from :prod (assoc base :telemetry {:otel {:enabled? true}}))))
    (is (= true (get-in (cfg-from :prod (assoc base :telemetry {:otel {:enabled? true :endpoint "http://c:4317"
                                                                       :headers {"api-key" "k"}}}))
                        [:telemetry :otel :enabled?]))))
  (testing "headers are redacted"
    (is (= {"api-key" "***"}
           (get-in (config/redact {:telemetry {:otel {:headers {"api-key" "k"}}}}) [:telemetry :otel :headers])))))
