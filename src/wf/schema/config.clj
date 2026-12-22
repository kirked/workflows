;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.config
  "Malli schema for the application configuration."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [wf.http.outbound :as outbound]))

(def ^:private hhmm [:re #"^([01]\d|2[0-3]):[0-5]\d$"])
(def ^:private opt-str [:maybe :string])

(def Config
  [:map {:closed true}
   [:db/kind [:enum :h2 :postgres]]
   [:db/url [:and :string [:fn {:error/message "must start with jdbc:"}
                           #(.startsWith ^String % "jdbc:")]]]
   [:db/user {:optional true} opt-str]
   [:db/password {:optional true} opt-str]
   [:db/pool {:optional true} [:map [:max-size [:int {:min 1 :max 1000}]]]]
   [:http [:map
           [:adapter qualified-symbol?]
           [:host :string]
           [:port [:int {:min 0 :max 65535}]]
           [:compat? {:optional true} :boolean]
           [:max-body-bytes {:optional true} [:int {:min 1}]]
           [:options {:optional true} :map]]]
   [:auth/mode [:enum :direct :upstream]]
   [:auth/basic {:optional true}
    [:map
     [:enabled? :boolean]
     [:cache-ttl {:optional true} [:int {:min 0 :max 3600}]]]]
   [:auth/oidc {:optional true}
    [:map
     [:issuer :string]
     [:audience :string]
     [:user-claim [:vector :string]]
     [:groups-claim [:vector :string]]
     [:group-map {:optional true} [:map-of :string :string]]
     [:link-accounts? {:optional true} :boolean]
     [:algorithms {:optional true}
      [:vector {:min 1} [:enum :rs256 :rs384 :rs512 :ps256 :ps384 :ps512 :es256 :es384 :es512]]]
     [:clock-skew {:optional true} [:int {:min 0 :max 600}]]
     [:jwks-min-refresh {:optional true} [:int {:min 0}]]
     [:jwks-max-age {:optional true} [:int {:min 1}]]
     [:jwks-allow-private {:optional true} [:vector :string]]]]
   [:auth/upstream {:optional true}
    [:map
     [:user-header :string]
     [:groups-header {:optional true} :string]
     [:shared-secret-header {:optional true} :string]
     [:shared-secret {:optional true} :string]
     [:trusted-proxies {:optional true} [:vector :string]]
     [:group-map {:optional true} [:map-of :string :string]]
     [:link-accounts? {:optional true} :boolean]]]
   [:authorization/enabled {:optional true} :boolean]
   ;; whether to mount the web UI; its settings are its own (wf.ui.config, wf.ui.theme)
   [:ui {:optional true} [:map {:closed true} [:enabled? :boolean]]]
   [:variables {:optional true}
    [:map {:closed true}
     [:max-binary-bytes {:optional true} [:int {:min 0}]]]]
   [:languages {:optional true}
    [:map-of :keyword
     [:map {:closed true}
      [:enabled {:optional true} :boolean]
      [:contexts {:optional true}
       [:set [:enum :condition :mapping :script-task :listener :dmn-input :dmn-output :dmn-literal]]]
      [:limits {:optional true}
       [:map {:closed true}
        [:timeout-ms {:optional true} [:int {:min 1}]]
        [:max-result-size {:optional true} [:int {:min 1}]]
        [:max-depth {:optional true} [:int {:min 1}]]]]
      [:plugin {:optional true} :symbol]]]]
   ;; in-process expression evaluation pool (DESIGN 4.5)
   [:evaluation {:optional true}
    [:map {:closed true}
     [:max-threads {:optional true} [:int {:min 1 :max 1000}]]
     [:queue {:optional true} [:int {:min 1 :max 100000}]]
     [:max-stuck {:optional true} [:int {:min 1}]]
     [:quarantine-ms {:optional true} [:int {:min 0}]]]]
   ;; vars holding handler registries (wf.handlers)
   [:handlers {:optional true} [:maybe [:or :symbol [:vector :symbol]]]]
   [:connectors {:optional true}
    [:map {:closed true}
     [:http {:optional true}
      [:map {:closed true}
       [:allowed-hosts {:optional true} [:maybe [:vector :string]]]
       [:block-private? {:optional true} :boolean]
       [:allow-private {:optional true} [:maybe [:vector :string]]]
       [:max-redirects {:optional true} [:int {:min 0 :max 20}]]
       [:timeout-ms {:optional true} [:int {:min 1}]]
       [:max-concurrent {:optional true} [:int {:min 1}]]
       [:failure-threshold {:optional true} [:int {:min 1}]]
       [:delay-ms {:optional true} [:int {:min 0}]]
       [:max-response-bytes {:optional true} [:int {:min 1}]]]]]]
   [:jobs {:optional true}
    [:map {:closed true}
     [:enabled? {:optional true} :boolean]
     [:concurrency {:optional true} [:int {:min 1 :max 1000}]]
     [:lock-ms {:optional true} [:int {:min 100}]]
     [:poll-ms {:optional true} [:int {:min 10}]]]]
   ;; seal signing, external anchor and scheduled verification (DESIGN 6.5)
   [:audit/seals {:optional true}
    [:map {:closed true}
     [:enabled? :boolean]
     [:interval-ms {:optional true} [:int {:min 100}]]
     [:wait-ms {:optional true} [:int {:min 0}]]
     [:dev-key? {:optional true} :boolean]
     [:signing {:optional true}
      [:map {:closed true}
       [:key-id {:optional true} opt-str]
       [:private-key {:optional true} opt-str]
       [:private-key-file {:optional true} opt-str]]]
     [:trusted-keys {:optional true}
      [:maybe [:map-of :string
               [:map {:closed true}
                [:public-key {:optional true} opt-str]
                [:public-key-file {:optional true} opt-str]
                [:until-seal {:optional true} [:int {:min 0}]]]]]]
     [:trusted-keys-dir {:optional true} opt-str]
     [:anchor {:optional true}
      [:map {:closed true}
       [:kind [:enum :file :memory]]
       [:path {:optional true} opt-str]]]
     [:verify {:optional true}
      [:map {:closed true}
       [:enabled? {:optional true} :boolean]
       [:interval-ms {:optional true} [:int {:min 100}]]
       [:full-interval-ms {:optional true} [:int {:min 100}]]]]]]
   ;; metrics as OTLP/HTTP JSON (DESIGN 10), off by default
   [:telemetry {:optional true}
    [:map {:closed true}
     [:otel {:optional true}
      [:map {:closed true}
       [:enabled? :boolean]
       [:endpoint {:optional true} opt-str]
       [:headers {:optional true} [:maybe [:map-of :string :string]]]
       [:resource {:optional true} [:maybe [:map-of :string :string]]]
       [:interval-ms {:optional true} [:int {:min 1000}]]
       [:timeout-ms {:optional true} [:int {:min 100}]]
       [:max-attempts {:optional true} [:int {:min 1 :max 10}]]
       [:retry-backoff-ms {:optional true} [:int {:min 10}]]
       [:sample-ms {:optional true} [:int {:min 1000}]]
       [:slow-every {:optional true} [:int {:min 1}]]]]]]
   ;; exports of archived periods (DESIGN 6.6); PostgreSQL only
   [:archive {:optional true}
    [:map {:closed true}
     [:dir {:optional true} opt-str]]]
   [:history/deletion [:map [:mode [:enum :hide :erase :purge]]]]
   [:history/ttl
    [:map
     [:enforce? :boolean]
     [:mode {:optional true} [:enum :hide :erase :purge]]
     [:window {:optional true} [:map [:start hhmm] [:end hhmm]]]
     [:batch-ttl {:optional true} [:maybe :string]]
     [:definitions {:optional true}
      [:map-of :string [:map [:enforce? {:optional true} :boolean]
                        [:mode {:optional true} [:enum :hide :erase :purge]]]]]]]])

(defn explain
  "Nil if valid, else a humanized error map."
  [cfg]
  (some-> (m/explain Config cfg) me/humanize))

(defn cross-checks
  "Rules a schema cannot express. Returns a seq of messages."
  [profile cfg]
  (let [{:keys [db/kind auth/mode auth/basic auth/oidc auth/upstream history/ttl]} cfg
        seals (:audit/seals cfg)
        sealing? (:enabled? seals)
        signing (:signing seals)]
    (cond-> []
      (and (= profile :prod) (= kind :h2))
      (conj ":db/kind :h2 is not allowed in the prod profile")

      (and (= kind :postgres) (not (some-> (:db/url cfg) (.startsWith "jdbc:postgresql:"))))
      (conj ":db/url must be a jdbc:postgresql: url when :db/kind is :postgres")

      (and (= kind :h2) (not (some-> (:db/url cfg) (.startsWith "jdbc:h2:"))))
      (conj ":db/url must be a jdbc:h2: url when :db/kind is :h2")

      (and (= mode :upstream)
           (not (or (and (:shared-secret-header upstream) (not (str/blank? (:shared-secret upstream))))
                    (seq (:trusted-proxies upstream)))))
      (conj ":auth/mode :upstream needs a shared secret header or :trusted-proxies in :auth/upstream")

      (and (= mode :upstream) (not (:user-header upstream)))
      (conj ":auth/mode :upstream needs :user-header in :auth/upstream")

      (and (= mode :direct) (false? (:enabled? basic)) (not oidc))
      (conj ":auth/mode :direct needs :auth/basic enabled or :auth/oidc")

      (and (= profile :prod) oidc (not (str/starts-with? (:issuer oidc) "https://")))
      (conj ":auth/oidc :issuer must be https in the prod profile")

      (and (:enforce? ttl) (not (:mode ttl)))
      (conj ":history/ttl enforcement is on but no :mode is given")

      (some #(and (:enforce? %) (not (:mode ttl)) (not (:mode %))) (vals (:definitions ttl)))
      (conj ":history/ttl definition enforcement is on but no :mode is given")

      (and sealing? (>= (+ (long (or (:interval-ms seals) 60000)) (long (or (:wait-ms seals) 5000)))
                        120000))
      (conj ":audit/seals :interval-ms plus :wait-ms must stay under 120000 (commit to signed seal)")

      (and sealing? (= profile :prod) (:dev-key? seals))
      (conj ":audit/seals :dev-key? is not allowed in the prod profile")

      (and sealing? (not (:dev-key? seals))
           (not (and (:key-id signing) (or (:private-key signing) (:private-key-file signing)))))
      (conj ":audit/seals needs :signing with :key-id and :private-key or :private-key-file")

      (and sealing? (= profile :prod) (not= :file (get-in seals [:anchor :kind])))
      (conj ":audit/seals needs a durable :anchor (:kind :file) in the prod profile")

      (and sealing? (= :file (get-in seals [:anchor :kind])) (not (get-in seals [:anchor :path])))
      (conj ":audit/seals :anchor :kind :file needs :path")

      (and (get-in cfg [:telemetry :otel :enabled?]) (str/blank? (get-in cfg [:telemetry :otel :endpoint])))
      (conj ":telemetry :otel :enabled? needs an :endpoint (OTLP/HTTP)")

      true
      (into (keep (fn [[k entry]]
                    (when-let [msg (outbound/entry-error entry)]
                      (str k " entry " (pr-str entry) ": " msg))))
            (concat (map vector (repeat ":connectors :http :allow-private")
                         (get-in cfg [:connectors :http :allow-private]))
                    (map vector (repeat ":auth/oidc :jwks-allow-private")
                         (:jwks-allow-private oidc)))))))
