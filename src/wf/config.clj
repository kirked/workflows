;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.config
  "Loads and validates configuration. Fails with ex-info on invalid values."
  (:require [aero.core :as aero]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wf.schema.config :as schema]))

(defn- getenv
  [k]
  (System/getenv ^String k))

(defn- read-secret
  [name]
  (or (getenv name)
      (some-> (getenv (str name "_FILE")) slurp str/trim)))

(defmethod aero/reader 'secret [_ _ v] (read-secret v))

(defn profile-from-env
  []
  (keyword (or (getenv "WF_PROFILE") "local")))

(defn load-config
  "Reads resources/config.edn (or `source`) for `profile` and validates it."
  ([profile] (load-config profile (io/resource "config.edn")))
  ([profile source]
   (when-not (#{:local :test :prod} profile)
     (throw (ex-info (str "Unknown profile " (pr-str profile) "; expected local, test or prod")
                     {:profile profile})))
   (let [cfg    (aero/read-config source {:profile profile})
         errors (schema/explain cfg)
         extra  (when-not errors (schema/cross-checks profile cfg))]
     (when (or errors (seq extra))
       (throw (ex-info (str "Invalid configuration (profile " (name profile) "): "
                            (pr-str (or errors extra)))
                       {:profile profile :errors errors :checks extra})))
     cfg)))

(defn redact
  "Config safe to log."
  [cfg]
  (cond-> cfg
    (:db/url cfg) (update :db/url #(-> %
                                       (str/replace #"(?i)([?&;]password=)[^&;]*" "$1***")
                                       (str/replace #"(//[^/:@]*:)[^@/]*@" "$1***@")))
    (:db/password cfg) (assoc :db/password "***")
    (:options (:http cfg)) (update-in [:http :options] #(reduce (fn [m k] (cond-> m (contains? m k) (assoc k "***")))
                                                                % [:key-password :keystore-password :truststore-password]))
    (get-in cfg [:auth/upstream :shared-secret]) (assoc-in [:auth/upstream :shared-secret] "***")
    (get-in cfg [:audit/seals :signing :private-key]) (assoc-in [:audit/seals :signing :private-key] "***")
    (seq (get-in cfg [:telemetry :otel :headers])) (update-in [:telemetry :otel :headers] update-vals (constantly "***"))))
