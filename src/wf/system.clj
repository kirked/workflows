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

(defn- identity-fn [n]
  (resolve-fn (symbol "wf.service.identity" n) "identity service"))

(defn- identity-service []
  ((identity-fn "service") {:ds datasource :kind (:db/kind cfg)}))

(defstate starting-groups
  :start ((identity-fn "seed!") (identity-service)))

;; Placeholders until their phases land; each will take cfg and datasource.
(defstate registries
  :start ((resolve-fn 'wf.handlers/registry "handler registry") (:handlers cfg)))
(defstate connectors
  :start ((resolve-fn 'wf.connectors/connectors "connectors") (:connectors cfg)))
(defstate definition-cache :start ::pending)
(defstate notifier :start ::pending)

;; True only between a completed start and the beginning of shutdown.
(defonce ^:private accepting? (atom false))

(defn- ready? []
  (and @accepting?
       (try (some? (jdbc/execute-one! datasource ["select 1"]))
            (catch Exception _ false))))

(defn- command-service []
  (let [kind (:db/kind cfg)]
    ((resolve-fn 'wf.service.command/service "command service")
     {:ds datasource :kind kind
      :load-model ((resolve-fn 'wf.service.deploy/model-loader "model loader") kind)
      :project! @(resolve-fn 'wf.projection/project! "projection")
      :handlers registries
      :connectors connectors
      :languages (:languages cfg)
      :max-binary-bytes (get-in cfg [:variables :max-binary-bytes] 10485760)})))

(defstate job-executor
  :start (let [{:keys [enabled? concurrency] :as jobs} (:jobs cfg)]
           (when-not (false? enabled?)
             ((resolve-fn 'wf.jobs/start! "job executor")
              (command-service)
              (assoc jobs
                     :concurrency (or concurrency (max 1 (- (:max-size (:db/pool cfg) 10) 2)))
                     :listen (select-keys cfg [:db/kind :db/url :db/user :db/password])))))
  :stop (when job-executor
          ((resolve-fn 'wf.jobs/stop! "job executor") job-executor)))

(defn- accounts
  "Local account functions for authentication, bound to the identity service."
  [deps]
  (let [f   (fn [n] (resolve-fn (symbol "wf.service.identity" n) "identity service"))
        svc ((resolve-fn 'wf.service.identity/service "identity service") deps)]
    (into {} (for [n ["verify-password" "user-groups" "user-exists?" "user-revision"]]
               [(keyword n) (partial (f n) svc)]))))

(defstate external-poller
  :start ((resolve-fn 'wf.service.external/poller "external task poller")
          :listen (select-keys cfg [:db/kind :db/url :db/user :db/password]))
  :stop ((resolve-fn 'wf.service.external/close! "external task poller") external-poller))

(defstate http-server
  :start (let [kind (:db/kind cfg)
               command (command-service)
               deploy ((resolve-fn 'wf.service.deploy/service "deployment service")
                       {:ds datasource :kind kind :command command :languages (:languages cfg)
                        :handlers registries})
               identity ((identity-fn "service") {:ds datasource :kind kind})
               auth ((resolve-fn 'wf.auth.core/authenticator "authentication")
                     cfg (accounts {:ds datasource :kind kind}))
               handler ((resolve-fn 'wf.http.routes/handler "HTTP handler")
                        {:ready? ready? :deploy deploy :auth auth :identity identity
                         :external external-poller
                         :authorize? (:authorization/enabled cfg true)})]
           ((resolve-fn 'wf.http.adapter/start "HTTP adapter") handler (:http cfg)))
  :stop (do (reset! accepting? false)
            ;; answers waiting fetches so that the server can stop
            ((resolve-fn 'wf.service.external/close! "external task poller") external-poller)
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
  #{"import" "rebuild" "verify" "archive" "clean" "redact"})

(defn- serve []
  (start {})
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop))
  (mu/log ::serving :http (select-keys (:http cfg) [:host :port]) :bound-port (:port (meta http-server)))
  @(promise))

(defn- migrate-db []
  (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
  (mount/stop))

(defn- read-password [[flag path :as args]]
  (let [text (cond (empty? args) (slurp *in*)
                   (and (= "--password-file" flag) path (= 2 (count args))) (slurp path))]
    (some-> text (str/replace #"\r?\n\z" ""))))

(defn- create-admin [[user-id & args]]
  (if-let [password (when user-id (read-password args))]
    (do (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
        (try (let [r ((identity-fn "create-admin!") (identity-service) user-id password)]
               (println (str "administrator " user-id " " (name r)))
               0)
             (finally (mount/stop))))
    (do (println "usage: wf create-admin <user-id> [--password-file <path>]  (default: stdin)")
        64)))

(defn run
  "Dispatches a subcommand (default serve); returns an exit code or blocks."
  [[cmd & args]]
  (let [cmd (or cmd "serve")]
    (cond
      (= cmd "serve")      (serve)
      (= cmd "migrate-db") (do (migrate-db) 0)
      (= cmd "create-admin") (create-admin args)
      (not-implemented cmd) (do (println (str cmd ": not implemented")) 2)
      :else (do (println (str "usage: wf <" (str/join "|" (sort (into #{"serve" "migrate-db" "create-admin"} not-implemented))) ">"))
                64))))

(defn main [args]
  (let [code (try
               (run args)
               (catch clojure.lang.ExceptionInfo e
                 (binding [*out* *err*] (println (ex-message e)))
                 1))]
    (shutdown-agents)
    (System/exit (or code 0))))
