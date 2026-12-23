;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.system
  "Mount states of the standalone UI. Each is nil unless started by this namespace's start, so
   that starting a core in the same JVM does not start a UI server."
  (:require [com.brunobonacci.mulog :as mu]
            [mount.core :as mount :refer [defstate]]
            [wf.ui.api :as api]
            [wf.ui.config :as config]
            [wf.ui.handler :as handler]
            [wf.ui.theme :as theme])
  (:import (java.time Clock)))

(defn- opts
  []
  (::opts (mount/args)))

(defn- merge-maps
  [a b]
  (if (map? a) (merge a b) b))

(defstate cfg
  :start (when-let [{:keys [profile http] :as o} (opts)]
           (let [profile (or profile (config/profile-from-env))]
             (config/check-standalone
              profile (-> (config/load-config profile)
                          (merge (select-keys o [:core-url :base-path :timeout-ms :public-url]))
                          (update :auth #(merge-with merge-maps % (:auth o)))
                          (update :session merge (:session o))
                          (update :http merge http))))))

(defstate log-publisher
  :start (when (opts) (mu/start-publisher! {:type :console}))
  :stop (when log-publisher (log-publisher)))

(defstate server
  :start (when (opts)
           (let [{:keys [adapter] :as http} (:http cfg)
                 start-server (or (requiring-resolve adapter)
                                  (throw (ex-info (str "HTTP adapter " adapter " not found") {})))
                 ui (handler/handler {:api (api/http {:url (:core-url cfg) :timeout-ms (:timeout-ms cfg)})
                                      :config (select-keys cfg [:base-path :public-url :auth :session :poll-seconds
                                                                :max-upload-bytes])
                                      :clock (Clock/systemUTC)
                                      :theme (theme/load-theme)})]
             (start-server ui (select-keys http [:host :port :options]))))
  :stop (when server (server)))

(defn stop
  []
  (mount/stop #'server #'log-publisher #'cfg))

(defn start
  "Starts the UI. o overrides :profile, :core-url, :base-path, :public-url, :timeout-ms, :auth,
   :session and :http. Returns the bound port."
  [o]
  ;; a core started in this JVM leaves these started as nil
  (when-not server (stop))
  (-> (mount/only [#'cfg #'log-publisher #'server])
      (mount/with-args {::opts o})
      mount/start)
  (:port (meta server)))

(defn- causes
  [e]
  (->> (iterate ex-cause e)
       (take-while some?)
       (keep ex-message)
       distinct))

(defn main
  [args]
  (if (seq (remove #{"serve"} args))
    (do (println "usage: wf-ui [serve]")
        (System/exit 64))
    (try
      (start {})
      (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop))
      (mu/log ::serving :http (select-keys (:http cfg) [:host]) :bound-port (:port (meta server))
              :core-url (:core-url cfg))
      @(promise)
      (catch Exception e
        (binding [*out* *err*]
          (run! println (causes e)))
        (System/exit 1)))))
