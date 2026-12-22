;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.settings-test
  "The UI's settings are its own; the server only knows whether to mount it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [malli.util :as mu]
            [wf.config :as server]
            [wf.schema.config :as server-schema]
            [wf.ui.config :as config])
  (:import (java.io File)))

(deftest server-configuration-has-only-the-switch
  (let [schema (m/schema server-schema/Config)]
    (is (= [:enabled?] (map first (m/children (mu/get schema :ui)))))
    (is (= [:ui] (filter #(re-find #"(?i)^ui|theme|brand|logo" (str (symbol %)))
                         (mu/keys schema))))
    (is (not (m/validate schema (assoc (server/load-config :test) :ui {:enabled? true :base-path "/x"})))))
  (is (= {:enabled? false} (:ui (server/load-config :test)))))

(deftest built-in-settings
  (doseq [profile [:local :test :prod]]
    (is (map? (config/load-config profile nil)) (name profile)))
  (is (= "http://127.0.0.1:8080" (:core-url (config/load-config :test nil))))
  (is (thrown? Exception (config/load-config :dev nil))))

(defn- override
  [content]
  (let [f (File/createTempFile "ui-config" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str content))
    (str f)))

(deftest override-file
  (let [cfg (config/load-config :test (override {:timeout-ms 5 :http {:port 9}}))]
    (is (= 5 (:timeout-ms cfg)))
    (is (= 9 (get-in cfg [:http :port])))
    (is (= 'wf.http.jetty/start (get-in cfg [:http :adapter]))))
  (is (thrown-with-msg? Exception #"theme" (config/load-config :test (override {:theme {}}))))
  (is (thrown-with-msg? Exception #"base-path" (config/load-config :test (override {:base-path "/ui/"}))))
  (is (thrown-with-msg? Exception #"not found" (config/load-config :test (str (io/file "no" "file.edn"))))))

(defn- refusal
  [profile cfg]
  (try (config/check-auth profile cfg) nil
       (catch Exception e (:errors (ex-data e)))))

(def ^:private good-key (apply str (concat (repeat 43 "A") "=")))

(def ^:private production
  (-> (config/load-config :prod nil)
      (assoc :public-url "https://wf.example" :core-url "https://core")
      (update-in [:auth :oidc] assoc :issuer "https://idp.example" :client-id "wf-ui")
      (assoc-in [:session :key] good-key)))

(deftest standalone-core-url
  (let [cfg (assoc production :core-url nil)
        check #(config/check-standalone %1 (assoc cfg :core-url %2))]
    (testing "required, and https in prod"
      (is (thrown-with-msg? Exception #"required" (check :local nil)))
      (is (thrown-with-msg? Exception #"https" (check :prod "http://core:8080")))
      (is (map? (check :prod "https://core")))
      (doseq [url ["ftp://core" "https://u:p@core" "https://core?x=1" "core:8080"]]
        (is (thrown? Exception (check :local url)) url)))))

(deftest prod-refusals
  (is (nil? (refusal :prod production)))
  (doseq [[path value] [[[:public-url] nil]
                        [[:public-url] "http://wf.example"]
                        [[:auth :oidc :issuer] nil]
                        [[:auth :oidc :issuer] "http://idp.example"]
                        [[:auth :oidc :client-id] nil]
                        [[:session :key] nil]
                        [[:session :key] "c2hvcnQ="]
                        [[:session :old-keys] ["nonsense"]]]]
    (is (some? (get-in (refusal :prod (assoc-in production path value)) path)) (str path " " value)))
  (is (some? (refusal :prod (assoc production :public-url "https://wf.example/ui"))))
  (testing "gateway"
    (let [gateway (assoc-in production [:auth :mode] :gateway)]
      (is (nil? (refusal :prod (assoc-in gateway [:auth :oidc :issuer] nil))))
      (is (some? (refusal :prod (assoc-in gateway [:auth :gateway :logout-url] "http://gw")))))))

(deftest local-needs-only-the-provider
  (let [cfg (config/load-config :local nil)]
    (is (= #{:auth} (set (keys (refusal :local cfg)))))
    (is (nil? (refusal :local (update-in cfg [:auth :oidc] assoc :issuer "http://127.0.0.1:1" :client-id "x"))))
    (is (some? (refusal :local (assoc-in cfg [:session :key] "short"))) "a bad key is refused everywhere")))

(deftest no-ui-settings-in-server-files
  (is (not (str/includes? (slurp (io/resource "config.edn")) "WF_UI_THEME")))
  (is (= ["WF_UI_ENABLED"] (re-seq #"WF_UI_[A-Z_]+" (slurp (io/resource "config.edn"))))))
