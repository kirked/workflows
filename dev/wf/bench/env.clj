;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.env
  "Shared pieces of the load, soak and failover benchmarks (IMPL section 6): a
   PostgreSQL 16 (own container, or `url=` of a running one), engine nodes that share one
   database, the models they run, latency collection and a sampler. Not part of any test run."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.anchor :as anchor]
            [wf.audit.keys :as keys]
            [wf.audit.sealer :as sealer]
            [wf.jobs :as jobs]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.external :as external]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)
           (java.util.concurrent ConcurrentLinkedQueue)
           (org.testcontainers.postgresql PostgreSQLContainer)))

(defn opts-of
  [args]
  (into {} (map #(let [[k v] (str/split % #"=" 2)] [k (or v "true")])) args))

(defn opt
  [opts k default]
  (let [v (get opts k)]
    (cond (nil? v) default
          (number? default) (parse-double v)
          :else v)))

;;; Database

(defn container
  "PostgreSQL 16 tuned for the benchmarks: durable (fsync on), jit off, statement statistics."
  ^PostgreSQLContainer [{:strs [shared-buffers]}]
  (doto (PostgreSQLContainer. "postgres:16")
    (.withSharedMemorySize (* 1024 1024 1024))
    (.withCommand (into-array String ["postgres"
                                      "-c" (str "shared_buffers=" (or shared-buffers "1GB"))
                                      "-c" "max_wal_size=4GB" "-c" "jit=off" "-c" "max_connections=200"
                                      "-c" "shared_preload_libraries=pg_stat_statements"
                                      "-c" "pg_stat_statements.track=all" "-c" "pg_stat_statements.track_planning=on"
                                      "-c" "track_io_timing=on"]))
    .start))

(defn with-pg
  "Calls (f {:db/url :db/user :db/password}) for the server at `url=` (its user and password from
   user= and password=, default test), else a container that is stopped afterwards."
  [opts f]
  (if-let [url (get opts "url")]
    (f {:db/kind :postgres :db/url url :db/user (get opts "user" "test")
        :db/password (get opts "password" "test")})
    (let [c (container opts)]
      (try (f {:db/kind :postgres :db/url (.getJdbcUrl c) :db/user (.getUsername c)
               :db/password (.getPassword c)})
           (finally (.stop c))))))

(defn fresh-db
  "A new empty database on the server of `cfg`, migrated; returns its cfg."
  [cfg]
  (let [name (str "b" (str/replace (str (random-uuid)) "-" ""))
        url (:db/url cfg)
        new-url (str/replace url #"/[^/?]*(\?|$)" (str "/" name "$1"))]
    (with-open [c (jdbc/get-connection url (:db/user cfg) (:db/password cfg))]
      (jdbc/execute! c [(str "CREATE DATABASE " name)]))
    (let [cfg (assoc cfg :db/url new-url)]
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! :postgres admin)
        (jdbc/execute! admin ["CREATE EXTENSION IF NOT EXISTS pg_stat_statements"]))
      cfg)))

(defn admin
  "A small pool as the table owner."
  ^HikariDataSource [cfg]
  (datasource/open (assoc cfg :db/pool {:max-size 4})))

(defn q
  [db sql & ps]
  (jdbc/execute! db (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

(defn q1
  [db sql & ps]
  (first (apply q db sql ps)))

(defn pool
  "A service-role pool; `app` shows in pg_stat_activity."
  ^HikariDataSource [cfg app size]
  (let [c (HikariConfig.)]
    (.setJdbcUrl c (str (:db/url cfg) (if (str/includes? (:db/url cfg) "?") "&" "?") "ApplicationName=" app))
    (.setUsername c (:db/user cfg))
    (.setPassword c (:db/password cfg))
    (.setPoolName c app)
    (.setMaximumPoolSize c (int size))
    (.setConnectionInitSql c "SET ROLE wf_service")
    (HikariDataSource. c)))

;;; Models

(defn bpmn
  [id body]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"" id "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">" body "</process></definitions>"))

(defn- work-body
  [condition]
  (str "<startEvent id=\"s\"/>"
       "<serviceTask id=\"w\" camunda:type=\"external\" camunda:topic=\"w\"/>"
       "<intermediateThrowEvent id=\"a\" camunda:asyncBefore=\"true\"/>"
       "<exclusiveGateway id=\"g\" default=\"f4\"/>"
       "<endEvent id=\"e\"/><endEvent id=\"e2\"/>"
       "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"w\"/>"
       "<sequenceFlow id=\"f2\" sourceRef=\"w\" targetRef=\"a\"/>"
       "<sequenceFlow id=\"f3\" sourceRef=\"a\" targetRef=\"g\"/>"
       "<sequenceFlow id=\"f4\" sourceRef=\"g\" targetRef=\"e2\"/>"
       "<sequenceFlow id=\"f5\" sourceRef=\"g\" targetRef=\"e\">"
       "<conditionExpression xsi:type=\"tFormalExpression\">" condition "</conditionExpression>"
       "</sequenceFlow>"))

(def models
  "A run: start, an external task, a background step, a gateway and the end. `slow` calls a bean
   at the gateway, which takes as long as the node's handler does."
  {"work" (bpmn "work" (work-body "${n &gt;= 0}"))
   "slow" (bpmn "slow" (work-body "${slow.hit(n)}"))
   ;; only an external task, on a topic of its own
   "wake" (bpmn "wake"
                (str "<startEvent id=\"s\"/>"
                     "<serviceTask id=\"w\" camunda:type=\"external\" camunda:topic=\"wake\"/>"
                     "<endEvent id=\"e\"/>"
                     "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"w\"/>"
                     "<sequenceFlow id=\"f2\" sourceRef=\"w\" targetRef=\"e\"/>"))
   ;; a user task
   "human" (bpmn "human"
                 (str "<startEvent id=\"s\"/>"
                      "<userTask id=\"u\" camunda:candidateGroups=\"g1\"/>"
                      "<endEvent id=\"e\"/>"
                      "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"u\"/>"
                      "<sequenceFlow id=\"f2\" sourceRef=\"u\" targetRef=\"e\"/>"))})

(defn deploy-models!
  "Deploys the models; returns {key definition-id}."
  [node]
  (let [d (deploy/service {:ds (:ds node) :kind :postgres :command (:command node)})]
    (into {}
          (for [[k xml] models
                :let [r (deploy/deploy! d {:name k :resources [{:name (str k ".bpmn") :bytes (.getBytes ^String xml)}]})]]
            [k (:definition-id (first (:definitions r)))]))))

;;; Nodes

(defn node
  "An engine node: pool, command service, job executor and external task service, as `wf.system`
   starts them. opts: :name :pool :concurrency :lock-ms :poll-ms :jobs? (default true)."
  [cfg {:keys [name pool-size concurrency lock-ms poll-ms jobs? slow-ms]
        :or {pool-size 20 jobs? true}}]
  (let [ds (pool cfg name pool-size)
        command (cmd/service (cond-> {:ds ds :kind :postgres :project! proj/project!
                                      :load-model (deploy/model-loader :postgres)}
                               slow-ms (assoc :beans {"slow" {"hit" true}}
                                              :invoke-handler (fn [_ _] (Thread/sleep (long slow-ms)) true))))
        listen (select-keys cfg [:db/kind :db/url :db/user :db/password])
        poller (external/poller :listen listen :poll-ms (or poll-ms 2000))]
    {:name name :ds ds :command command :poller poller :cfg cfg
     :external (external/service command poller)
     :executor (when jobs?
                 (jobs/start! command (cond-> {:concurrency (or concurrency (max 1 (- pool-size 2)))
                                               :listen listen}
                                        lock-ms (assoc :lock-ms lock-ms)
                                        poll-ms (assoc :poll-ms poll-ms))))}))

(defn stop-node!
  "A clean shutdown."
  [{:keys [executor poller ds]}]
  (when executor (jobs/stop! executor))
  (external/close! poller)
  (.close ^HikariDataSource ds))

(defn kill-node!
  "A crash: the executor stops where it is and the database connections are cut, so open
   transactions roll back and the locks stay until they expire."
  [{:keys [executor poller ds name cfg]}]
  (when executor (jobs/kill! executor))
  (with-open [c (jdbc/get-connection (:db/url cfg) (:db/user cfg) (:db/password cfg))]
    (jdbc/execute! c ["SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = ?" name]))
  (external/close! poller)
  (try (.close ^HikariDataSource ds) (catch Throwable _)))

(defn start-sealer
  "A sealer with a throwaway key and an in-memory anchor, as the local profile has."
  [cfg interval-ms]
  (let [ds (pool cfg "sealer" 3)
        ring (keys/from-pair "bench" (keys/generate))
        s (sealer/start! {:ds ds :kind :postgres :ring ring :anchor (anchor/memory)}
                         {:interval-ms interval-ms :wait-ms 5000 :verify {:enabled? false}})]
    {:sealer s :ds ds :ring ring}))

(defn stop-sealer
  [{:keys [sealer ds]}]
  (sealer/stop! sealer)
  (.close ^HikariDataSource ds))

;;; Latencies

(defn recorder
  []
  (ConcurrentLinkedQueue.))

(defn record!
  [^ConcurrentLinkedQueue r ns]
  (.add r (long ns)))

(defn since-ms
  ^double [t0]
  (/ (- (System/nanoTime) (long t0)) 1e6))

(defn pct
  [sorted p]
  (when (seq sorted)
    (nth sorted (min (dec (count sorted)) (long (Math/ceil (* p (count sorted))))))))

(defn summary
  "Milliseconds: {:n :p50 :p95 :p99 :max} of the nanosecond values recorded."
  [r]
  (let [v (vec (sort (map #(/ (double %) 1e6) (vec r))))]
    {:n (count v) :p50 (pct v 0.5) :p95 (pct v 0.95) :p99 (pct v 0.99) :max (peek v)}))

(defn fmt
  [{:keys [n p50 p95 p99 max]}]
  (if (pos? n)
    (format "n %d p50 %.1f p95 %.1f p99 %.1f max %.1f ms" n p50 p95 p99 max)
    "n 0"))

;;; Counting

(defn create-partitions!
  "Monthly partitions for the last n months (the migrated database has the current and the next three)."
  [db n]
  (let [now (java.time.LocalDate/now)]
    (doseq [i (range 1 n)]
      (q db (str "SELECT wf.create_partition(date '" (.withDayOfMonth (.minusMonths now i) 1) "')")))))

(defn step-completions
  "Step completions logged between two times."
  [db from to]
  (let [ts #(java.sql.Timestamp/from ^java.time.Instant %)]
    (:n (q1 db "SELECT count(*) AS n FROM wf.events WHERE type = 'step/completed' AND at >= ? AND at < ?"
            (ts from) (ts to)))))

(defn event-count
  [db]
  (:n (q1 db "SELECT count(*) AS n FROM wf.events")))

(defn queue-depth
  "Due background jobs and unlocked external tasks."
  [db]
  (q1 db "SELECT count(*) FILTER (WHERE kind = 'async' AND (lock_until IS NULL OR lock_until < now())) AS async,
                 count(*) FILTER (WHERE kind = 'external' AND (lock_until IS NULL OR lock_until < now())) AS external,
                 coalesce(extract(epoch FROM now() - min(due_at) FILTER (WHERE kind = 'async' AND (lock_until IS NULL OR lock_until < now()))), 0) AS oldest_async_s
          FROM wf.jobs"))

(defn heap-mb
  []
  (let [rt (Runtime/getRuntime)]
    (quot (- (.totalMemory rt) (.freeMemory rt)) 1048576)))

(defn pool-stats
  [^HikariDataSource ds]
  (let [m (.getHikariPoolMXBean ds)]
    {:active (.getActiveConnections m) :idle (.getIdleConnections m) :waiting (.getThreadsAwaitingConnection m)}))

(defn sleep
  [ms]
  (Thread/sleep (long ms)))

(defn jvm-cpu-s
  "CPU seconds used by this JVM so far."
  []
  (/ (.getProcessCpuTime ^com.sun.management.OperatingSystemMXBean
      (java.lang.management.ManagementFactory/getOperatingSystemMXBean))
     1e9))

(defn pg-cpu-s
  "CPU seconds used so far by the PostgreSQL container (its cgroup), or nil."
  [db]
  (try (some->> (:t (q1 db "SELECT pg_read_file('/sys/fs/cgroup/cpu.stat') AS t"))
                (re-find #"usage_usec (\d+)")
                second parse-long (#(/ % 1e6)))
       (catch Throwable _ nil)))

(defn every
  "Calls (f) every ms in a daemon thread until the returned fn is called."
  [ms f]
  (let [run? (atom true)
        t (doto (Thread. ^Runnable (fn [] (while @run?
                                            (try (f) (catch Throwable t (println "sampler:" (ex-message t))))
                                            (Thread/sleep (long ms)))))
            (.setDaemon true) .start)]
    (fn [] (reset! run? false) (.join t 5000))))

(defn lock-sampler
  "Samples, every 50 ms, the relation locks held by each node backend inside a transaction;
   returns [stats-atom stop-fn]. The atom holds {:n samples :sum locks :max locks}."
  [db]
  (let [st (atom {:n 0 :sum 0 :max 0})
        stop (every 50 #(doseq [r (q db "SELECT count(*) AS n FROM pg_locks l JOIN pg_stat_activity a USING (pid)
                                         WHERE a.application_name LIKE 'node%' AND l.locktype = 'relation'
                                           AND a.state IN ('active', 'idle in transaction')
                                         GROUP BY l.pid")]
                          (swap! st (fn [s] (-> s (update :n inc) (update :sum + (:n r)) (update :max max (:n r)))))))]
    [st stop]))

(defn wait-sampler
  "Counts what the nodes' backends are doing, every 100 ms; returns [counts-atom stop-fn]."
  [db]
  (let [counts (atom {})
        stop (every 100 #(doseq [r (q db "SELECT state, coalesce(wait_event_type, '-') AS t, coalesce(wait_event, '-') AS e
                                          FROM pg_stat_activity WHERE application_name LIKE 'node%'")]
                           (swap! counts update [(:state r) (:t r) (:e r)] (fnil inc 0))))]
    [counts stop]))
