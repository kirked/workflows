(ns wf.schema.config
  "Malli schema for the application configuration."
  (:require [malli.core :as m]
            [malli.error :as me]))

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
           [:options {:optional true} :map]]]
   [:auth/mode [:enum :direct :upstream]]
   [:auth/basic {:optional true} [:map [:enabled? :boolean]]]
   [:auth/oidc {:optional true}
    [:map
     [:issuer :string]
     [:audience :string]
     [:user-claim [:vector :string]]
     [:groups-claim [:vector :string]]
     [:group-map {:optional true} [:map-of :string :string]]
     [:link-accounts? {:optional true} :boolean]]]
   [:auth/upstream {:optional true}
    [:map
     [:user-header :string]
     [:groups-header {:optional true} :string]
     [:shared-secret-header {:optional true} :string]
     [:shared-secret {:optional true} :string]
     [:trusted-proxies {:optional true} [:vector :string]]]]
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
  (let [{:keys [db/kind auth/mode auth/upstream history/ttl]} cfg]
    (cond-> []
      (and (= profile :prod) (= kind :h2))
      (conj ":db/kind :h2 is not allowed in the prod profile")

      (and (= kind :postgres) (not (some-> (:db/url cfg) (.startsWith "jdbc:postgresql:"))))
      (conj ":db/url must be a jdbc:postgresql: url when :db/kind is :postgres")

      (and (= kind :h2) (not (some-> (:db/url cfg) (.startsWith "jdbc:h2:"))))
      (conj ":db/url must be a jdbc:h2: url when :db/kind is :h2")

      (and (= mode :upstream)
           (not (or (and (:shared-secret-header upstream) (:shared-secret upstream))
                    (seq (:trusted-proxies upstream)))))
      (conj ":auth/mode :upstream needs a shared secret header or :trusted-proxies in :auth/upstream")

      (and (= mode :upstream) (not (:user-header upstream)))
      (conj ":auth/mode :upstream needs :user-header in :auth/upstream")

      (and (:enforce? ttl) (not (:mode ttl)))
      (conj ":history/ttl enforcement is on but no :mode is given"))))
