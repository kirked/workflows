;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.history
  "Command latency while background history is imported (IMPL section 6, DESIGN 11.5).
   Not part of any test run. Needs Docker: Camunda 7.24 on PostgreSQL as the source, PostgreSQL 16
   as the target.

     clojure -M:dev:local:test -m wf.bench.history [runs=6000] [rate=2000] [p99=25] [commands=300]

   Multiplies one finished process instance in the source into `runs`, then times :run/start and
   :task/complete commands on the target in four rounds: nothing else running, history imported
   at full speed, with a rate cap of `rate` rows per second, and with the cap and a pause while
   the commands' p99 probe is above `p99` ms. Prints p50, p99 and max in milliseconds, and the
   rows per second the import achieved. The numbers depend on the machine; they are for comparing
   the rounds, not for the targets of section 6, which are for a sized cluster."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.import.camunda :as cam]
            [wf.import.core :as core]
            [wf.import.history :as hist]
            [wf.import.ids :as ids]
            [wf.import.source :as source]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)))

(defn- exec!
  [conn & sqls]
  (doseq [s sqls] (jdbc/execute! conn [s])))

(defn- multiply!
  "Turns the finished run with business key 'tpl' into n of them, one second apart."
  [conn n]
  (let [copy (fn [table cols-sql]
               (let [t (str "tmp_" table)]
                 (exec! conn
                        (str "CREATE TEMP TABLE " t " AS SELECT i, x.* FROM " table
                             " x, generate_series(1, " n ") i WHERE x.proc_inst_id_ IN "
                             "(SELECT proc_inst_id_ FROM act_hi_procinst WHERE business_key_ = 'tpl')")
                        (str "UPDATE " t " SET " cols-sql)
                        (str "ALTER TABLE " t " DROP COLUMN i")
                        (str "INSERT INTO " table " SELECT * FROM " t)
                        (str "DROP TABLE " t))))
        shift "start_time_ = start_time_ - i * interval '1 second', end_time_ = end_time_ - i * interval '1 second'"]
    (copy "act_hi_procinst"
          (str "id_ = md5(id_ || i), proc_inst_id_ = md5(proc_inst_id_ || i), "
               "root_proc_inst_id_ = md5(root_proc_inst_id_ || i), business_key_ = 'b' || i, "
               "removal_time_ = NULL, " shift))
    (copy "act_hi_actinst"
          (str "id_ = id_ || i, proc_inst_id_ = md5(proc_inst_id_ || i), "
               "parent_act_inst_id_ = md5(parent_act_inst_id_ || i), execution_id_ = md5(execution_id_ || i), "
               "root_proc_inst_id_ = md5(root_proc_inst_id_ || i), removal_time_ = NULL, "
               "task_id_ = md5(task_id_ || i), " shift))
    (copy "act_hi_taskinst"
          (str "id_ = md5(id_ || i), proc_inst_id_ = md5(proc_inst_id_ || i), "
               "execution_id_ = md5(execution_id_ || i), root_proc_inst_id_ = md5(root_proc_inst_id_ || i), "
               "act_inst_id_ = act_inst_id_ || i, removal_time_ = NULL, " shift))
    (copy "act_hi_varinst"
          (str "id_ = md5(id_ || i), proc_inst_id_ = md5(proc_inst_id_ || i), "
               "execution_id_ = md5(execution_id_ || i), root_proc_inst_id_ = md5(root_proc_inst_id_ || i), "
               "act_inst_id_ = md5(act_inst_id_ || i), removal_time_ = NULL, "
               "create_time_ = create_time_ - i * interval '1 second'"))))

(defn- service-ds
  ^HikariDataSource [cfg size]
  (let [c (HikariConfig.)]
    (.setJdbcUrl c (:db/url cfg))
    (.setUsername c (:db/user cfg))
    (.setPassword c (:db/password cfg))
    (.setMaximumPoolSize c (int size))
    (.setConnectionInitSql c "SET ROLE wf_service")
    (HikariDataSource. c)))

(defn- pct
  [xs p]
  (let [v (vec (sort xs))]
    (when (seq v) (nth v (min (dec (count v)) (long (Math/ceil (* p (count v)))))))))

(defn- millis
  [t0]
  (/ (- (System/nanoTime) t0) 1e6))

(defn- commands!
  "Starts and completes runs of the imported impUser until `stop?`, at least n times. Returns the
   latencies of the two commands."
  [command ds def-id n stop?]
  (loop [i 0, starts [], completes []]
    (if (and (>= i n) (stop?))
      {:start starts :complete completes}
      (let [t0 (System/nanoTime)
            rid (:run-id (cmd/execute! command nil {:type :run/start :definition-id def-id}))
            t1 (millis t0)
            task (:task_id (jdbc/execute-one! ds ["SELECT task_id FROM wf.tasks WHERE run_id = ? AND open" rid]
                                              {:builder-fn rs/as-unqualified-lower-maps}))
            t2 (System/nanoTime)
            _ (cmd/execute! command rid {:type :task/complete :task-id task})]
        (recur (inc i) (conj starts t1) (conj completes (millis t2)))))))

(defn- round!
  "One fresh target; label, history selection (nil for none), options. Returns a result line."
  [c src n-cmds label sel opts]
  (let [[cfg stop] (test-db/fresh-db :postgres)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! :postgres admin)
        (with-open [ds (service-ds cfg 8)
                    hds (service-ds cfg 3)]
          (let [command (cmd/service {:ds ds :kind :postgres :project! proj/project!
                                      :load-model (deploy/model-loader :postgres)})
                hcfg {:ds hds :kind :postgres :source src}
                _ (core/import-scope! {:ds ds :kind :postgres :source src} :definitions)
                def-id (ids/definition-uuid (:id (first (filter #(= "impUser" (:key %)) (cam/req c :get "/process-definition")))))
                done (atom (nil? sel))
                t0 (System/nanoTime)
                importer (when sel (future (try (hist/run! hcfg sel opts) (finally (reset! done true)))))
                lat (commands! command ds def-id n-cmds #(deref done))
                report (some-> importer deref)
                secs (/ (- (System/nanoTime) t0) 1e9)]
            (println (format "%-28s start p50 %6.1f p99 %6.1f max %7.1f | complete p50 %6.1f p99 %6.1f max %7.1f | n %d%s"
                             label (pct (:start lat) 0.5) (pct (:start lat) 0.99) (pct (:start lat) 1.0)
                             (pct (:complete lat) 0.5) (pct (:complete lat) 0.99) (pct (:complete lat) 1.0)
                             (count (:start lat))
                             (if report
                               (format " | history %d trees, %d rows, %.0f rows/s, throttled %d"
                                       (:imported report) (:rows report) (/ (:rows report) secs) (:throttled report))
                               ""))))))
      (finally (stop)))))

(defn -main
  [& args]
  (let [opts (into {} (map #(str/split % #"=" 2)) args)
        n (parse-long (get opts "runs" "6000"))
        rate (parse-long (get opts "rate" "2000"))
        p99 (parse-long (get opts "p99" "25"))
        cmds (parse-long (get opts "commands" "300"))
        c (cam/start!)]
    (try
      (cam/deploy! c "imp" [["imp-user.bpmn" "test/models/import/imp-user.bpmn"]])
      (let [r (:id (cam/start-run c "impUser" {"x" 1} "tpl"))]
        (cam/complete-task! c (:id (first (cam/tasks c r))) {"y" "ok"}))
      (with-open [conn (jdbc/get-connection (:jdbc-url (:jdbc c)) (:user (:jdbc c)) (:password (:jdbc c)))]
        (multiply! conn n))
      (let [src (source/open (:jdbc c))
            sel #(hist/parse-selection (str "{:history [{:state :finished}] :rate " % "}"))]
        (println (str n " finished runs in the source"))
        (round! c src cmds "no import" nil nil)
        (round! c src cmds "import at full speed" (sel "{}") nil)
        (round! c src cmds (str "import capped " rate "/s") (sel (str "{:rows-per-second " rate "}")) nil)
        (round! c src cmds (str "capped, pause above " p99 "ms")
                (sel (str "{:rows-per-second " rate " :pause-when {:command-p99-ms " p99 "}}")) nil))
      (finally ((:stop c)) (shutdown-agents)))))
