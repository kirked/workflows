;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.config
  "UI settings, apart from themes (wf.ui.theme) and from the server's configuration: the built-in
   resources/wf/ui/config.edn with the file named by WF_UI_CONFIG merged over it."
  (:require [aero.core :as aero]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [wf.ui.session :as session])
  (:import (java.net URI)))

(defn- core-url?
  [s]
  (try (let [u (URI. s)]
         (boolean (and (#{"http" "https"} (.getScheme u)) (.getHost u)
                       (not (.getQuery u)) (not (.getFragment u)) (not (.getUserInfo u)))))
       (catch Exception _ false)))

(defn- origin?
  [s]
  (and (core-url? s) (contains? #{"" "/"} (str (.getPath (URI. s))))))

(defn- getenv
  [k]
  (System/getenv ^String k))

;; like the server's #secret, under tags of the UI's own
(defn- secret
  [k]
  (or (getenv k)
      (some-> (getenv (str k "_FILE")) slurp str/trim)))

(defmethod aero/reader 'ui-secret [_ _ k] (secret k))

(defmethod aero/reader 'ui-secrets
  [_ _ k]
  (vec (remove str/blank? (str/split (or (secret k) "") #"[,\s]+"))))

(def ^:private Text [:maybe [:string {:min 1}]])

(def ^:private Auth
  [:map {:closed true}
   [:mode [:enum :oidc :gateway]]
   [:oidc [:map {:closed true}
           [:issuer Text]
           [:client-id Text]
           [:client-secret Text]
           [:scopes [:vector {:min 1} :string]]
           [:authorize-params [:map-of :string :string]]
           [:algorithms {:optional true}
            [:vector {:min 1} [:enum :rs256 :rs384 :rs512 :ps256 :ps384 :ps512 :es256 :es384 :es512]]]
           [:clock-skew {:optional true} [:int {:min 0 :max 600}]]
           [:allow-private {:optional true} [:vector :string]]]]
   [:gateway [:map {:closed true}
              [:header [:re {:error/message "must be a header name"} #"\A[A-Za-z0-9-]+\z"]]
              [:logout-url Text]]]])

(def ^:private Session
  [:map {:closed true}
   [:key Text]
   [:old-keys [:vector :string]]
   [:idle-minutes [:int {:min 1}]]
   [:max-hours [:int {:min 1 :max 720}]]])

;; :core-url, :base-path and :http apply to the standalone process only
(def Config
  [:map {:closed true}
   [:core-url {:optional true}
    [:maybe [:and :string
             [:fn {:error/message "must be an http or https URL without query or user info"}
              core-url?]]]]
   [:public-url [:maybe [:and :string
                         [:fn {:error/message "must be like https://host, without a path"}
                          origin?]]]]
   [:auth Auth]
   [:session Session]
   [:base-path [:re {:error/message "must be empty or like /ui, without a trailing slash"}
                #"\A(/[A-Za-z0-9_~-][A-Za-z0-9._~-]*)*\z"]]
   [:timeout-ms [:int {:min 1}]]
   [:poll-seconds {:optional true} [:int {:min 1 :max 3600}]]
   [:max-upload-bytes {:optional true} [:int {:min 0 :max 104857600}]]
   [:http [:map {:closed true}
           [:adapter qualified-symbol?]
           [:host :string]
           [:port [:int {:min 0 :max 65535}]]
           [:options {:optional true} :map]]]])

(defn profile-from-env
  []
  (keyword (or (System/getenv "WF_PROFILE") "local")))

(defn- invalid
  [profile errors]
  (ex-info (str "Invalid UI configuration (profile " (name profile) "): " (pr-str errors))
           {:profile profile :errors errors}))

(defn check
  "cfg, or ex-info if it is invalid."
  [profile cfg]
  (if-let [errors (some-> (m/explain Config cfg) me/humanize)]
    (throw (invalid profile errors))
    cfg))

(defn check-auth
  "Also requires what sign-in needs; in the prod profile https everywhere and a session key."
  [profile {:keys [public-url auth] :as cfg}]
  (check profile cfg)
  (let [{:keys [mode oidc gateway]} auth
        signing (get-in cfg [:session :key])
        prod? (= :prod profile)
        https? #(str/starts-with? (str %) "https://")
        key-rule "must be 32 random bytes in base64 (openssl rand -base64 32)"
        errors (cond-> {}
                 (and (= :oidc mode) (nil? (:issuer oidc)))
                 (assoc-in [:auth :oidc :issuer] ["is required (WF_UI_OIDC_ISSUER)"])
                 (and (= :oidc mode) (nil? (:client-id oidc)))
                 (assoc-in [:auth :oidc :client-id] ["is required (WF_UI_OIDC_CLIENT_ID)"])
                 (and prod? (= :oidc mode) (:issuer oidc) (not (https? (:issuer oidc))))
                 (assoc-in [:auth :oidc :issuer] ["must be https in the prod profile"])
                 (and prod? (not (https? public-url)))
                 (assoc :public-url ["is required and https in the prod profile (WF_UI_PUBLIC_URL)"])
                 (and prod? (:logout-url gateway) (not (https? (:logout-url gateway))))
                 (assoc-in [:auth :gateway :logout-url] ["must be https in the prod profile"])
                 (and prod? (nil? signing))
                 (assoc-in [:session :key] ["is required in the prod profile (WF_UI_SESSION_KEY)"])
                 (and signing (not (session/decode-key signing)))
                 (assoc-in [:session :key] [key-rule])
                 (not-every? session/decode-key (get-in cfg [:session :old-keys]))
                 (assoc-in [:session :old-keys] [key-rule]))]
    (if (seq errors)
      (throw (invalid profile errors))
      cfg)))

(defn check-standalone
  "Also requires sign-in settings and the core's address, https in the prod profile."
  [profile {:keys [core-url] :as cfg}]
  (check-auth profile cfg)
  (cond
    (nil? core-url)
    (throw (invalid profile {:core-url ["is required (WF_UI_CORE_URL)"]}))
    (and (= :prod profile) (not= "https" (.getScheme (URI. core-url))))
    (throw (invalid profile {:core-url ["must be https in the prod profile"]}))
    :else cfg))

(defn- deep-merge
  [a b]
  (if (and (map? a) (map? b)) (merge-with deep-merge a b) b))

(defn load-config
  "The settings for profile, with file (default WF_UI_CONFIG) merged over the built-in ones."
  ([profile] (load-config profile (System/getenv "WF_UI_CONFIG")))
  ([profile file]
   (when-not (#{:local :test :prod} profile)
     (throw (ex-info (str "Unknown profile " (pr-str profile) "; expected local, test or prod")
                     {:profile profile})))
   (let [read-one #(aero/read-config % {:profile profile})
         built-in (read-one (io/resource "wf/ui/config.edn"))]
     (when (and file (not (.isFile (io/file file))))
       (throw (ex-info (str "UI configuration file not found: " file) {:file file})))
     (check profile (cond-> built-in file (deep-merge (read-one (io/file file))))))))
