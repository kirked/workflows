(ns wf.system
  "Mount states and the command line entry point. Only this namespace uses mount;
  everything else receives what it needs as arguments. Store and HTTP namespaces
  are resolved lazily so this one loads without them."
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [mount.core :as mount :refer [defstate]]
            [next.jdbc :as jdbc]
            [wf.config :as config]
            [wf.log :as log]))

(defn- resolve-fn [sym what]
  (or (requiring-resolve sym)
      (throw (ex-info (str "Cannot load " what " " sym "; is it on the classpath?")
                      {:symbol sym}))))

(defstate cfg
  :start (let [{:keys [profile http]} (mount/args)]
           (cond-> (config/load-config (or profile (config/profile-from-env)))
             http (update :http merge http))))

(defstate log-publisher
  :start (let [stop (log/start! {:app "wf"})]
           (mu/log ::config-loaded :config (config/redact cfg))
           (when (= :h2 (:db/kind cfg))
             (mu/log ::h2-in-use :mulog/level :warn
                     :message "H2 is for local use only; never run it in production"))
           stop)
  :stop (do (log-publisher) (Thread/sleep 300)))

(defstate datasource
  :start ((resolve-fn 'wf.store.datasource/open "datasource") cfg)
  :stop  ((resolve-fn 'wf.store.datasource/close "datasource") datasource))

(defstate migrations
  :start ((resolve-fn 'wf.store.migrate/migrate! "migrations") (:db/kind cfg) datasource))

;; Placeholders until their phases land; each will take cfg and datasource.
(defstate registries :start ::pending)
(defstate definition-cache :start ::pending)
(defstate notifier :start ::pending)
(defstate job-executor :start ::pending)

;; True only between a completed start and the beginning of shutdown.
(defonce ^:private accepting? (atom false))

(defn- ready? []
  (and @accepting?
       (try (some? (jdbc/execute-one! datasource ["select 1"]))
            (catch Exception _ false))))

(defstate http-server
  :start (let [kind (:db/kind cfg)
               command ((resolve-fn 'wf.service.command/service "command service")
                        {:ds datasource :kind kind
                         :load-model ((resolve-fn 'wf.service.deploy/model-loader "model loader") kind)
                         :project! @(resolve-fn 'wf.projection/project! "projection")})
               deploy ((resolve-fn 'wf.service.deploy/service "deployment service")
                       {:ds datasource :kind kind :command command})
               handler ((resolve-fn 'wf.http.routes/handler "HTTP handler")
                        {:ready? ready? :deploy deploy})]
           ((resolve-fn 'wf.http.adapter/start "HTTP adapter") handler (:http cfg)))
  :stop (do (reset! accepting? false)
            (http-server)))

(defn start
  "Starts every state. opts: {:profile kw :http {...}}. Returns the bound port."
  [opts]
  (mount/start-with-args opts)
  (reset! accepting? true)
  (:port (meta http-server)))

(defn stop []
  (reset! accepting? false)
  (mount/stop))

(def ^:private not-implemented
  #{"import" "rebuild" "verify" "archive" "clean" "redact" "create-admin"})

(defn- serve []
  (start {})
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop))
  (mu/log ::serving :http (select-keys (:http cfg) [:host :port]) :bound-port (:port (meta http-server)))
  @(promise))

(defn- migrate-db []
  (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
  (mount/stop))

(defn run
  "Dispatches a subcommand (default serve); returns an exit code or blocks."
  [[cmd & _args]]
  (let [cmd (or cmd "serve")]
    (cond
      (= cmd "serve")      (serve)
      (= cmd "migrate-db") (do (migrate-db) 0)
      (not-implemented cmd) (do (println (str cmd ": not implemented")) 2)
      :else (do (println (str "usage: wf <" (str/join "|" (sort (into #{"serve" "migrate-db"} not-implemented))) ">"))
                64))))

(defn main [args]
  (let [code (try
               (run args)
               (catch clojure.lang.ExceptionInfo e
                 (binding [*out* *err*] (println (ex-message e)))
                 1))]
    (shutdown-agents)
    (System/exit (or code 0))))
