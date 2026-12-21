;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.backup-drill-test
  "Backup and restore drill (OPERATIONS.md, Backup and restore) on PostgreSQL 16: a dump of a
   database with an archived and dropped month, restored into a fresh container and checked with
   `verify` against the anchor and the exports, then `rebuild` equivalence, then `archive --restore`.
   Also the loss a stale backup shows against the anchor."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.anchor :as anchor]
            [wf.audit.seal :as seal]
            [wf.audit.verify :as verify]
            [wf.projection :as proj]
            [wf.service.archive :as archive]
            [wf.service.archive-test :as at]
            [wf.service.removal-test :as rt]
            [wf.store.test-db :as test-db])
  (:import (java.nio.file Files)
           (org.testcontainers.containers GenericContainer)
           (org.testcontainers.postgresql PostgreSQLContainer)
           (org.testcontainers.utility MountableFile)))

(def ^:private with-env @#'at/with-env)
(def ^:private hikari @#'at/hikari)
(def ^:private temp-dir @#'at/temp-dir)
(def ^:private month-at @#'at/month-at)
(def ^:private deploy! @#'rt/deploy!)
(def ^:private ended-run! @#'rt/ended-run!)
(def ^:private start! @#'rt/start!)
(def ^:private user-task @#'rt/user-task)
(def ^:private waiting @#'rt/waiting)

(def ^:private derived
  ["deployments" "definitions" "runs" "steps" "variables" "tasks" "participants" "incidents"
   "jobs" "subscriptions"])

(defn- derived-rows
  [ds]
  (into {} (for [t derived]
             [t (set (jdbc/execute! ds [(str "SELECT * FROM wf." t)] {:builder-fn rs/as-unqualified-lower-maps}))])))

(defn- exec!
  "Runs a command in the container; throws with its output unless it exits 0 (or `lenient?`)."
  [^GenericContainer c lenient? & args]
  (let [r (.execInContainer c (into-array String args))]
    (when-not (or lenient? (zero? (.getExitCode r)))
      (throw (ex-info (str "command failed: " (str/join " " args)) {:stderr (.getStderr r)})))
    r))

(defn- errors
  [r]
  (filterv #(= :error (:severity %)) (:findings r)))

(defn- verification
  [ds ring anch archive-svc]
  (verify/verify (merge {:ds ds :kind :postgres :ring ring :anchor anch} (archive/verify-opts archive-svc)) {}))

(deftest backup-restore-drill
  (when (some #{:postgres} (test-db/kinds))
    (with-env :hide
      (fn [env]
        (let [admin (:admin env)
              cfg-user (.getUsername ^PostgreSQLContainer @@#'test-db/container)
              src ^PostgreSQLContainer @@#'test-db/container
              work (temp-dir)
              anchor-file (str work "/anchor.jsonl")
              anch (anchor/file anchor-file)
              seal! (fn [] (@#'at/seal! env) (seal/anchor-pending! {:ds admin :kind :postgres :anchor anch}))
              db (:current_database (jdbc/execute-one! admin ["SELECT current_database()"]
                                                       {:builder-fn rs/as-unqualified-lower-maps}))]
          (jdbc/execute! admin ["SELECT wf.create_partition(date '2020-01-01')"])
          (jdbc/execute! admin ["SELECT wf.create_partition(date '2020-02-01')"])
          (deploy! env {"ut" user-task "waiting" waiting})
          (reset! (:clock env) (month-at "2020-01"))
          (ended-run! env "A")
          (reset! (:clock env) (month-at "2020-02"))
          (ended-run! env "B")
          (start! env "waiting" {:variables {:x {:value "open"}}})
          (reset! (:clock env) (java.time.Instant/now))
          (ended-run! env "C")
          (seal!)
          (testing "archive and drop a month: its export is then the only copy"
            (archive/archive! (:archive env) {:period "2020-01"})
            (archive/drop! (:archive env) {:period "2020-01"})
            (seal!))
          (is (empty? (errors (verification admin (:ring env) anch (:archive env)))) "source verifies")
          ;; the backup set: database dump, roles, exports and a copy of the anchor
          (let [source-rows (derived-rows admin)
                t0 (System/nanoTime)
                _ (exec! src false "pg_dump" "-U" cfg-user "-Fc" "-d" db "-f" "/tmp/wf.dump")
                _ (exec! src false "pg_dumpall" "-U" cfg-user "--roles-only" "-f" "/tmp/roles.sql")
                dump-file (str work "/wf.dump")
                roles-file (str work "/roles.sql")
                _ (.copyFileFromContainer src "/tmp/wf.dump" dump-file)
                _ (.copyFileFromContainer src "/tmp/roles.sql" roles-file)
                backup-ms (quot (- (System/nanoTime) t0) 1000000)
                exports (str work "/exports-copy")
                anchor-copy (str work "/anchor-at-backup.jsonl")]
            (Files/createDirectories (.toPath (io/file exports)) (make-array java.nio.file.attribute.FileAttribute 0))
            (doseq [f (file-seq (io/file (:dir env)))
                    :when (.isFile ^java.io.File f)
                    :let [rel (.relativize (.toPath (io/file (:dir env))) (.toPath ^java.io.File f))
                          to (.resolve (.toPath (io/file exports)) rel)]]
              (Files/createDirectories (.getParent to) (make-array java.nio.file.attribute.FileAttribute 0))
              (Files/copy (.toPath ^java.io.File f) to (into-array java.nio.file.CopyOption [])))
            (io/copy (io/file anchor-file) (io/file anchor-copy))
            ;; work after the backup: lost with a restore (the RPO)
            (ended-run! env "D")
            (seal!)
            (with-open [fresh (doto (PostgreSQLContainer. "postgres:16") .start)]
              (let [t1 (System/nanoTime)
                    user (.getUsername fresh)
                    _ (with-open [c (jdbc/get-connection (.getJdbcUrl fresh) user (.getPassword fresh))]
                        (jdbc/execute! c ["CREATE DATABASE wf"]))
                    _ (.copyFileToContainer fresh (MountableFile/forHostPath ^String dump-file) "/tmp/wf.dump")
                    _ (.copyFileToContainer fresh (MountableFile/forHostPath ^String roles-file) "/tmp/roles.sql")
                    ;; roles first; the superuser of the new cluster already exists, which is harmless
                    _ (exec! fresh true "psql" "-U" user "-d" "postgres" "-f" "/tmp/roles.sql")
                    _ (exec! fresh false "pg_restore" "-U" user "-d" "wf" "/tmp/wf.dump")
                    restore-ms (quot (- (System/nanoTime) t1) 1000000)
                    cfg {:db/url (str "jdbc:postgresql://" (.getHost fresh) ":" (.getMappedPort fresh 5432) "/wf")
                         :db/user user :db/password (.getPassword fresh)}]
                (println (str "backup drill: dump " backup-ms " ms, restore " restore-ms " ms"))
                (with-open [radmin (hikari cfg user 2)
                            rsvc (hikari cfg "wf_service" 6)
                            rowner (hikari cfg "wf_owner" 4)]
                  (let [rarch (archive/service {:ds rowner :kind :postgres :dir exports :ring (:ring env) :cache-ms 0})]
                    (testing "the restored database equals the source at backup time"
                      (is (= source-rows (derived-rows radmin))))
                    (testing "verify against the anchor as it was at backup time"
                      (is (empty? (errors (verification radmin (:ring env) (anchor/file anchor-copy) rarch)))))
                    (testing "verify against the live anchor names the seals the backup lacks"
                      (let [r (verification radmin (:ring env) anch rarch)]
                        (is (seq (errors r)))
                        (is (= #{:seal-missing} (set (map :type (errors r)))))))
                    (testing "the exports of a dropped month verify without its tables"
                      (let [r (verification radmin (:ring env) (anchor/file anchor-copy) rarch)]
                        (is (not-any? #(#{:archive-missing :archive-file-changed} (:type %)) (:findings r)))))
                    (testing "rebuild as wf_service gives the same derived tables"
                      (jdbc/execute! rsvc ["DELETE FROM wf.steps"])
                      (is (not= source-rows (derived-rows radmin)))
                      (let [lines (atom [])]
                        (is (= 0 (proj/rebuild-command rsvc {} #(swap! lines conj %))) (pr-str @lines)))
                      (is (= source-rows (derived-rows radmin))))
                    (testing "archive --restore loads the month back from the export"
                      (let [r (archive/restore! rarch {:period "2020-01"})]
                        (is (:loaded? r)))
                      (is (empty? (errors (verification radmin (:ring env) (anchor/file anchor-copy) rarch))))
                      (let [rows (derived-rows radmin)]
                        (is (< (count (get source-rows "runs")) (count (get rows "runs"))) "the month's runs are back")
                        (is (= 0 (proj/rebuild-command rsvc {} (fn [_]))))
                        (is (= rows (derived-rows radmin)) "rebuild is stable with the month attached")))))))))))))
