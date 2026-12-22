;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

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

(defn- resolve-fn
  [sym what]
  (or (requiring-resolve sym)
      (throw (ex-info (str "Cannot load " what " " sym "; is it on the classpath?")
                      {:symbol sym}))))

(defstate cfg
  :start (let [{:keys [profile http ui]} (mount/args)]
           (cond-> (config/load-config (or profile (config/profile-from-env)))
             http (update :http merge http)
             ui (update :ui merge ui))))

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

(defn- archive-service
  "The archive service over the configured connection; `ring` signs exports."
  [ring]
  ((resolve-fn 'wf.service.archive/service "archive service")
   {:ds datasource :kind (:db/kind cfg) :dir (get-in cfg [:archive :dir]) :ring ring}))

(defn- seal-deps
  "Key ring and anchor of :audit/seals; `signing?` false builds a verifier only."
  [c signing?]
  (let [ring (if (:dev-key? c)
               ((resolve-fn 'wf.audit.keys/from-pair "key ring") "dev" ((resolve-fn 'wf.audit.keys/generate "key ring")))
               ((resolve-fn 'wf.audit.keys/key-ring "key ring") c))]
    (merge
     {:ds datasource :kind (:db/kind cfg)
      :removal-ok? ((resolve-fn 'wf.audit.tombstone/removal-ok "tombstones") (:db/kind cfg) datasource)
      :ring (cond-> ring (not signing?) ((resolve-fn 'wf.audit.keys/verifying "key ring")))
      :anchor ((resolve-fn 'wf.audit.anchor/open "anchor") (:anchor c))}
     (when (and (get-in cfg [:archive :dir]) (= :postgres (:db/kind cfg)))
       ((resolve-fn 'wf.service.archive/verify-opts "archive service")
        (archive-service ring))))))

(defstate sealer
  :start (let [c (:audit/seals cfg)]
           (when (:enabled? c)
             (when (:dev-key? c)
               (mu/log ::dev-seal-key :mulog/level :warn
                       :message "Seals are signed with a throwaway development key"))
             ((resolve-fn 'wf.audit.sealer/start! "sealer")
              (seal-deps c true) (select-keys c [:interval-ms :wait-ms :verify]))))
  :stop (when sealer ((resolve-fn 'wf.audit.sealer/stop! "sealer") sealer)))

(defn- identity-fn
  [n]
  (resolve-fn (symbol "wf.service.identity" n) "identity service"))

(defn- identity-service
  []
  ((identity-fn "service") {:ds datasource :kind (:db/kind cfg)}))

(defstate starting-groups
  :start ((identity-fn "seed!") (identity-service)))

;; Placeholders until their phases land; each will take cfg and datasource.
(defstate evaluation
  :start ((resolve-fn 'wf.lang/configure! "language registry") (:evaluation cfg)))

(defstate registries
  :start ((resolve-fn 'wf.handlers/registry "handler registry") (:handlers cfg)))
(defstate connectors
  :start ((resolve-fn 'wf.connectors/connectors "connectors") (:connectors cfg)))
(defstate definition-cache :start ::pending)
(defstate notifier :start ::pending)

;; True only between a completed start and the beginning of shutdown.
(defonce ^:private accepting? (atom false))

(defn- ready?
  []
  (and @accepting?
       (try (some? (jdbc/execute-one! datasource ["select 1"]))
            (catch Exception _ false))))

(defn- command-service
  []
  (let [kind (:db/kind cfg)]
    ((resolve-fn 'wf.service.command/service "command service")
     {:ds datasource :kind kind
      :load-model ((resolve-fn 'wf.service.deploy/model-loader "model loader") kind)
      :project! @(resolve-fn 'wf.projection/project! "projection")
      :handlers registries
      :batch-runner ((resolve-fn 'wf.http.batch/runner "batch runner")
                     {:kind kind :history-mode (get-in cfg [:history/deletion :mode] :hide)
                      :history-ttl (:history/ttl cfg)})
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

;; Metrics: the OTLP publisher for :wf/metric events and the gauge sampler (both off by default).
(defstate telemetry
  :start (let [c (get-in cfg [:telemetry :otel])]
           (when-let [otel ((resolve-fn 'wf.telemetry.otel/start! "OTLP publisher") c)]
             {:otel otel
              :sampler ((resolve-fn 'wf.telemetry.sampler/start! "telemetry sampler")
                        {:ds datasource :kind (:db/kind cfg) :sealer sealer :poller external-poller}
                        (select-keys c [:sample-ms :slow-every]))}))
  :stop (when telemetry
          ((:sampler telemetry))
          ((:stop (:otel telemetry)))))

;; Erasing and purging: `clean` does it on PostgreSQL; on H2 (one process) the service does the same.
(defn- removal-service
  []
  ((resolve-fn 'wf.service.removal/service "history removal")
   (cond-> {:ds datasource :kind (:db/kind cfg) :seals? (boolean (:enabled? (:audit/seals cfg)))}
     (get-in cfg [:archive :dir])
     (assoc :archive {:dir (get-in cfg [:archive :dir]) :ring (:ring (seal-deps (:audit/seals cfg) true))}))))

;; Cleanup of expired history while enforcement is on and the window is open.
(defstate history-cleanup
  :start (let [ttl (:history/ttl cfg)
               removal (when ((resolve-fn 'wf.store.dialect/single-node? "dialect") (:db/kind cfg))
                         (removal-service))
               svc ((resolve-fn 'wf.service.cleanup/service "history cleanup")
                    {:history ((resolve-fn 'wf.service.history/service "history service")
                               {:ds datasource :kind (:db/kind cfg)
                                :history-mode (get-in cfg [:history/deletion :mode] :hide)})
                     :ttl ttl
                     :removal removal})
               due? (resolve-fn 'wf.service.cleanup/due? "history cleanup")
               clean! (resolve-fn 'wf.service.cleanup/clean! "history cleanup")
               remove! (resolve-fn 'wf.service.cleanup/remove! "history cleanup")
               ttl-on? ((resolve-fn 'wf.history.ttl/enabled? "history cleanup") ttl)]
           (when (or ttl-on? removal)
             (doto (java.util.concurrent.Executors/newSingleThreadScheduledExecutor)
               (.scheduleWithFixedDelay
                (fn []
                  (try (if (and ttl-on? (due? svc (java.time.Instant/now)))
                         (clean! svc)
                         (remove! svc))
                       (catch Throwable t (mu/log ::history-cleanup-failed :exception t))))
                (if removal 5 60) (if removal 5 60) java.util.concurrent.TimeUnit/SECONDS))))
  :stop (when history-cleanup (.shutdownNow ^java.util.concurrent.ScheduledExecutorService history-cleanup)))

(defstate http-server
  :start (let [kind (:db/kind cfg)
               command (command-service)
               deploy ((resolve-fn 'wf.service.deploy/service "deployment service")
                       {:ds datasource :kind kind :command command :languages (:languages cfg)
                        :history-mode (get-in cfg [:history/deletion :mode] :hide)
                        :history-ttl (:history/ttl cfg)
                        :handlers registries})
               identity ((identity-fn "service") {:ds datasource :kind kind})
               auth ((resolve-fn 'wf.auth.core/authenticator "authentication")
                     cfg (accounts {:ds datasource :kind kind}))
               handler ((resolve-fn 'wf.http.routes/handler "HTTP handler")
                        {:ready? ready? :deploy deploy :auth auth :identity identity
                         :external external-poller
                         :sealer sealer
                         :compat? (boolean (get-in cfg [:http :compat?]))
                         :max-body-bytes (get-in cfg [:http :max-body-bytes])
                         :authorize? (:authorization/enabled cfg true)})
               handler (cond-> handler
                         (get-in cfg [:ui :enabled?]) ((resolve-fn 'wf.ui.handler/embed "web UI")))]
           ((resolve-fn 'wf.http.adapter/start "HTTP adapter")
            handler
            ;; room for the UI's session cookie
            (cond-> (:http cfg)
              (get-in cfg [:ui :enabled?])
              (update :options #(merge {:request-header-size 32768
                                        :response-header-size 32768}
                                       %)))))
  :stop (do (reset! accepting? false)
            ;; answers waiting fetches so that the server can stop
            ((resolve-fn 'wf.service.external/close! "external task poller") external-poller)
            (http-server)))

(defn start
  "Starts every state. opts: {:profile kw :http {...} :ui {...}}. Returns the bound port."
  [opts]
  (mount/start-with-args opts)
  (reset! accepting? true)
  (:port (meta http-server)))

(defn stop
  []
  (reset! accepting? false)
  (mount/stop))

(defn- serve
  []
  (start {})
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop))
  (mu/log ::serving :http (select-keys (:http cfg) [:host :port]) :bound-port (:port (meta http-server)))
  @(promise))

(defn rebuild-opts
  "Options of `wf rebuild`, or nil if the arguments are not valid."
  [args]
  (loop [[a v & more :as as] args, opts {}]
    (cond
      (empty? as) (when-not (and (:stream-id opts) (:root-id opts)) opts)
      (and (= "--stream" a) (some-> v parse-uuid)) (recur more (assoc opts :stream-id (parse-uuid v)))
      (and (= "--root" a) (some-> v parse-uuid)) (recur more (assoc opts :root-id (parse-uuid v)))
      (= "--force" a) (recur (rest as) (assoc opts :force? true))
      :else nil)))

(defn- rebuild
  [args]
  (if-let [opts (rebuild-opts args)]
    (do (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
        (try ((resolve-fn 'wf.projection/rebuild-command "projection") datasource opts println)
             (finally (mount/stop))))
    (do (println "usage: wf rebuild [--stream <uuid> | --root <uuid>] [--force]")
        64)))

(defn- migrate-db
  []
  (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
  (mount/stop))

(defn- read-password
  [[flag path :as args]]
  (let [text (cond (empty? args) (slurp *in*)
                   (and (= "--password-file" flag) path (= 2 (count args))) (slurp path))]
    (some-> text (str/replace #"\r?\n\z" ""))))

(defn- create-admin
  [[user-id & args]]
  (if-let [password (when user-id (read-password args))]
    (do (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
        (try (let [r ((identity-fn "create-admin!") (identity-service) user-id password)]
               (println (str "administrator " user-id " " (name r)))
               0)
             (finally (mount/stop))))
    (do (println "usage: wf create-admin <user-id> [--password-file <path>]  (default: stdin)")
        64)))

(defn- verify-opts
  [args]
  (loop [[a v & more :as as] args, opts {}]
    (cond
      (empty? as) opts
      (and (= "--stream" a) v) (recur more (assoc opts :stream-id (parse-uuid v)))
      (and (= "--period" a) v) (recur more (assoc opts :period (java.time.LocalDate/parse (str v "-01"))))
      (and (= "--export" a) v) (recur more (assoc opts :export v))
      (and (= "--from-seal" a) v) (recur more (assoc opts :from-seal (parse-long v)))
      (= "--no-anchor" a) (recur (rest as) (assoc opts :anchor? false))
      (= "--json" a) (recur (rest as) (assoc opts :json? true))
      :else nil)))

(defn- print-findings
  [fs]
  (doseq [f fs]
    (println (str "  " (name (:severity f)) " " (name (:type f)) " "
                  (pr-str (update-vals (dissoc f :type :severity) str))))))

(defn- verify-export
  "Checks the export of one month without the database: manifest, signature, checksums, chains,
   seals and the heads they recorded."
  [{:keys [export json?]}]
  (mount/start-with-args {} #'cfg #'log-publisher)
  (try
    (let [dir (get-in cfg [:archive :dir])
          _ (when-not dir (throw (ex-info "No export directory configured (:archive :dir, WF_ARCHIVE_DIR)" {})))
          ring (:ring (seal-deps (or (:audit/seals cfg) {:anchor {:kind :memory}}) false))
          r ((resolve-fn 'wf.archive.export/check-full "archive export") {:dir dir :ring ring} export nil)]
      (if json?
        (println ((resolve-fn 'charred.api/write-json-str "json") (update r :findings (fn [fs] (mapv #(update-vals % str) fs)))))
        (do (println (str (if (:ok r) "OK" "FAILED") ": export " export ", " (:streams r) " streams, " (:events r) " events checked"))
            (print-findings (:findings r))))
      (if (:ok r) 0 1))
    (finally (mount/stop))))

(defn- verify
  [args]
  (if-let [opts (verify-opts args)]
    (if (:export opts)
      (verify-export opts)
      (do (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
          (try
            (let [c (:audit/seals cfg)
                  deps (seal-deps (or c {:anchor {:kind :memory}}) false)
                  r ((resolve-fn 'wf.audit.verify/verify "verify") deps (dissoc opts :json?))
                  errors (filter #(= :error (:severity %)) (:findings r))]
              (if (:json? opts)
                (println ((resolve-fn 'charred.api/write-json-str "json")
                          (update r :findings (fn [fs] (mapv #(update-vals % str) fs)))))
                (do (println (str (if (:ok r) "OK" "FAILED") ": " (:seals r) " seals, " (:streams r) " streams, "
                                  (:events r) " events checked, " (:unsealed-events r) " not yet sealed"))
                    (doseq [f (:findings r)]
                      (println (str "  " (name (:severity f)) " " (name (:type f)) " "
                                    (pr-str (update-vals (dissoc f :type :severity) str)))))))
              (if (seq errors) 1 0))
            (finally (mount/stop)))))
    (do (println "usage: wf verify [--stream <uuid>] [--period <yyyy-mm>] [--from-seal <n>] [--no-anchor] [--json]\n       wf verify --export <yyyy-mm> [--json]")
        64)))

(defn- option
  [args flag]
  (some (fn [[a v]] (when (= flag a) v)) (partition-all 2 1 args)))

(defn- clean
  "Runs the removal jobs, once or until stopped."
  [args]
  (let [once? (some #{"--once"} args)
        interval (or (some-> (option args "--interval-ms") parse-long) 5000)]
    (mount/start-with-args {} #'cfg #'log-publisher #'datasource)
    (try
      (let [svc (removal-service)
            run-once! (resolve-fn 'wf.service.removal/run-once! "history removal")]
        (if once?
          (println (pr-str (run-once! svc)))
          (do (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable mount/stop))
              (loop []
                (try (let [r (run-once! svc)]
                       (when (pos? (:jobs r)) (mu/log ::clean-pass :result r)))
                     (catch Throwable t (mu/log ::clean-failed :exception t)))
                (Thread/sleep (long interval))
                (recur))))
        0)
      (finally (mount/stop)))))

(defn- redact
  [args]
  (let [target (cond (option args "--run") {:run-id (parse-uuid (option args "--run"))}
                     (option args "--variable") {:variable-id (parse-uuid (option args "--variable"))}
                     (option args "--decision") {:decision-id (parse-uuid (option args "--decision"))})
        mode (some-> (option args "--mode") keyword)
        reason (option args "--reason")]
    (if (and target (every? some? (vals target)) (#{:erase :purge} mode) (not (str/blank? reason)))
      (do (mount/start-with-args {} #'cfg #'log-publisher #'datasource)
          (try
            (let [svc ((resolve-fn 'wf.service.history/service "history service")
                       {:ds datasource :kind (:db/kind cfg)})
                  n ((resolve-fn 'wf.service.history/redact! "history service") svc target
                                                                                {:mode mode :reason reason :actor (option args "--actor")})]
              (println (str "redacted; " n " deletion events appended; run `clean` to carry them out"))
              0)
            (finally (mount/stop))))
      (do (println "usage: wf redact (--run <uuid> | --variable <uuid> | --decision <uuid>) --mode erase|purge --reason <text> [--actor <name>]")
          64))))

(defn- archive
  [args]
  (let [period (option args "--period")
        action (cond (some #{"--list"} args) :list
                     (some #{"--drop"} args) :drop
                     (some #{"--restore"} args) :restore
                     :else :archive)]
    (if (or (= :list action) (and period (re-matches #"\d{4}-\d\d" period)))
      (do (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
          (try
            (let [svc (archive-service (:ring (seal-deps (or (:audit/seals cfg) {:anchor {:kind :memory}}) true)))
                  call (fn [n opts] ((resolve-fn (symbol "wf.service.archive" n) "archive service") svc opts))]
              (case action
                :list (doseq [p (call "list-periods" nil)]
                        (println (str (:period p) " " (name (or (:state p) :none)) " revision " (:revision p)
                                      " manifest " (:manifest-hash p))))
                :archive (let [r (call "archive!" {:period period :move-open? (boolean (some #{"--move-open"} args))})]
                           (println (str "archived " period ": " (:events r) " events, " (:streams r) " streams; manifest " (:manifest-hash r)
                                         "; run `archive --drop` to free the space")))
                :drop (do (call "drop!" {:period period}) (println (str "dropped " period "; the export is now the only copy")))
                :restore (let [r (call "restore!" {:period period})]
                           (println (str "restored " period (when (:loaded? r) " from its export")))))
              0)
            (finally (mount/stop))))
      (do (println (str "usage: wf archive --period <yyyy-mm> [--move-open]\n"
                        "       wf archive --drop --period <yyyy-mm>\n"
                        "       wf archive --restore --period <yyyy-mm>\n"
                        "       wf archive --list"))
          64))))

(def ^:private import-usage
  (str "usage: wf import --source-url <jdbc-url> [--source-user <u>] [--source-password-file <path>]\n"
       "                 [--schema <s>] [--prefix <p>] [--zone <tz>]\n"
       "                 (--scope definitions|running|full | --dry-run | --delta | --acknowledge <who>\n"
       "                  | --activate | --verify | --status | --history | --pause | --resume)\n"
       "                 [--history-file <selection.edn>]\n"
       "The source password defaults to WF_IMPORT_SOURCE_PASSWORD. --history-file names the history to\n"
       "import in the background (DESIGN 11.5): with --scope full it is stored and --activate then\n"
       "runs it; --history runs or resumes it; --pause and --resume flip the switch any run obeys."))

(defn- import-opts
  [args]
  (let [valued {"--source-url" :jdbc-url "--source-user" :user "--schema" :schema "--prefix" :prefix
                "--zone" :zone "--acknowledge" :acknowledge "--history-file" :history-file}
        flags {"--dry-run" :dry-run "--delta" :delta "--activate" :activate "--verify" :verify
               "--status" :status "--history" :history "--pause" :pause "--resume" :resume}]
    (loop [[a v & more :as as] args, opts {}]
      (cond
        (empty? as) opts
        (and (valued a) v) (recur more (assoc opts (valued a) v))
        (and (= "--source-password-file" a) v) (recur more (assoc opts :password (str/trim (slurp v))))
        (and (= "--scope" a) (#{"definitions" "running" "full"} v)) (recur more (assoc opts :scope (keyword v)))
        (flags a) (recur (rest as) (assoc opts (flags a) true))
        :else nil))))

(defn- import-action
  [{:keys [scope dry-run delta acknowledge activate verify status history pause resume]}]
  (cond scope :scope dry-run :dry-run delta :delta acknowledge :acknowledge activate :activate
        verify :verify status :status history :history pause :pause resume :resume))

(defn- import-history
  "The selection of --history-file, else the stored one; nil if there is none."
  [opts c]
  (let [parse (resolve-fn 'wf.import.history/parse-selection "importer")]
    (if-let [f (:history-file opts)]
      (parse (slurp f))
      (some-> ((resolve-fn 'wf.import.history/selection "importer") c) :selection parse))))

(defn- import-cmd
  "Import from a Camunda 7 database (DESIGN 11). The source is only read."
  [args]
  (let [opts (some-> (import-opts args)
                     (as-> o (cond-> o (and (not (:password o)) (System/getenv "WF_IMPORT_SOURCE_PASSWORD"))
                                     (assoc :password (System/getenv "WF_IMPORT_SOURCE_PASSWORD")))))
        action (some-> opts import-action)]
    (if-not (and action (:jdbc-url opts))
      (do (println import-usage) 64)
      (let [core (fn [n] (resolve-fn (symbol "wf.import.core" n) "importer"))
            source ((resolve-fn 'wf.import.source/open "importer source")
                    (select-keys opts [:jdbc-url :user :password :schema :prefix :zone]))]
        (mount/start-with-args {} #'cfg #'log-publisher #'datasource #'migrations)
        (try
          (let [c {:ds datasource :kind (:db/kind cfg) :source source
                   :max-binary-bytes (get-in cfg [:variables :max-binary-bytes] 10485760)}
                pp (resolve-fn 'clojure.pprint/pprint "pprint")
                hist (fn [n] (resolve-fn (symbol "wf.import.history" n) "importer"))
                run-history (fn [] (if-let [sel (import-history opts c)]
                                     ((hist "run!") c sel)
                                     (throw (ex-info "no history selection: pass --history-file"
                                                     {:type :import/selection}))))
                result (case action
                         :scope (let [sel (when (and (= :full (:scope opts)) (:history-file opts))
                                            (import-history opts c))
                                      r ((core "import-scope!") c (:scope opts))]
                                  (when sel ((hist "plan!") c sel))
                                  r)
                         :dry-run ((core "dry-run") c)
                         :delta ((core "delta!") c)
                         :acknowledge ((core "acknowledge!") c (:acknowledge opts))
                         :activate (let [n ((core "activate!") c)
                                         full? (= "full" (get-in ((core "status") c) [:import :data :scope]))
                                         sel (when (or full? (:history-file opts)) (import-history opts c))]
                                     (cond-> {:activated n}
                                       sel (assoc :history ((hist "run!") c sel))))
                         :history (run-history)
                         :pause ((hist "pause!") c)
                         :resume (do ((hist "resume!") c) (run-history))
                         :verify ((core "verify") c)
                         :status ((core "status") c))]
            (pp result)
            (if (and (= :verify action) (not (:ok? result))) 1 0))
          (catch clojure.lang.ExceptionInfo e
            (if (= :import/selection (:type (ex-data e)))
              (do (println (ex-message e)) 64)
              (throw e)))
          (finally ((resolve-fn 'wf.import.source/close "importer source") source)
                   (mount/stop)))))))

(defn run
  "Dispatches a subcommand (default serve); returns an exit code or blocks."
  [[cmd & args]]
  (let [cmd (or cmd "serve")]
    (cond
      (= cmd "serve")      (serve)
      (= cmd "migrate-db") (do (migrate-db) 0)
      (= cmd "create-admin") (create-admin args)
      (= cmd "verify")     (verify args)
      (= cmd "clean")      (clean args)
      (= cmd "redact")     (redact args)
      (= cmd "archive")    (archive args)
      (= cmd "import")     (import-cmd args)
      (= cmd "rebuild")    (rebuild args)
      :else (do (println (str "usage: wf <" (str/join "|" (sort ["serve" "migrate-db" "create-admin" "verify" "clean" "redact" "archive" "import" "rebuild"])) ">"))
                64))))

(defn main
  [args]
  (let [code (try
               (run args)
               (catch clojure.lang.ExceptionInfo e
                 (binding [*out* *err*] (println (ex-message e)))
                 1))]
    (shutdown-agents)
    (System/exit (or code 0))))
