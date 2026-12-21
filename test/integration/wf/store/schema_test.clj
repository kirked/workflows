;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.schema-test
  "The 21 tables of STORAGE.md on both databases: shape, keys, partitions,
   role rights and migration round trip."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [ragtime.next-jdbc :as rjdbc]
            [ragtime.repl :as repl]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.storage-spec :as spec]
            [wf.store.test-db :as test-db])
  (:import (java.sql SQLException)))

(def ^:private pks
  {"events" #{"period" "stream_id" "seq"}
   "files" #{"period" "file_id"}
   "seals" #{"seal_id"}
   "deployments" #{"deployment_id"}
   "definitions" #{"definition_id"}
   "runs" #{"run_id" "open" "period"}
   "steps" #{"step_id" "open" "period"}
   "variables" #{"variable_id" "open" "period"}
   "tasks" #{"task_id" "open" "period"}
   "participants" #{"participant_id" "open" "period"}
   "incidents" #{"incident_id" "open" "period"}
   "notes" #{"period" "note_id"}
   "decisions" #{"period" "decision_id"}
   "job_definitions" #{"job_definition_id"}
   "jobs" #{"job_id"}
   "subscriptions" #{"subscription_id"}
   "batches" #{"batch_id"}
   "filters" #{"filter_id"}
   "identities" #{"kind" "identity_id"}
   "memberships" #{"user_id" "group_id"}
   "access_rules" #{"access_rule_id"}
   "import_items" #{"kind" "source_id"}})

(def ^:private tenant-tables #{"events" "deployments" "definitions" "runs"})

(defmacro ^:private with-migrated [[ds kind] & body]
  `(let [[cfg# stop#] (test-db/fresh-db ~kind)]
     (try
       (with-open [~ds (datasource/open cfg#)]
         (migrate/migrate! ~kind ~ds)
         ~@body)
       (finally (stop#)))))

(defn- q
  [ds sql & params]
  (jdbc/execute! ds (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- primary-keys
  [ds]
  (reduce (fn [acc {:keys [table_name column_name]}]
            (update acc (str/lower-case table_name) (fnil conj #{}) (str/lower-case column_name)))
          {}
          (q ds "SELECT tc.table_name, kcu.column_name
                 FROM information_schema.table_constraints tc
                 JOIN information_schema.key_column_usage kcu
                   ON kcu.constraint_name = tc.constraint_name
                  AND kcu.table_schema = tc.table_schema AND kcu.table_name = tc.table_name
                 WHERE tc.constraint_type = 'PRIMARY KEY' AND lower(tc.table_schema) = 'wf'")))

(defn- denied?
  [f]
  (try (f) false
       (catch SQLException e (boolean (re-find #"permission denied" (str (.getMessage e)))))))

(defn- as-role
  "Runs (f conn) on one connection with SET ROLE to role, always reset after."
  [ds role f]
  (with-open [c (jdbc/get-connection ds)]
    (jdbc/execute! c [(str "SET ROLE " role)])
    (try (f c)
         (finally (jdbc/execute! c ["RESET ROLE"])))))

(defn- rollback-all!
  [kind ds]
  (repl/rollback {:datastore (rjdbc/sql-database ds) :migrations (migrate/migrations kind)}
                 (count (migrate/migrations kind))))

(deftest tables-and-keys
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-migrated [ds kind]
        (let [live (spec/live-schema ds)]
          (is (= 22 (count live)))
          (is (empty? (spec/schema-problems (spec/load-spec) live {:complete? true})))
          (is (= pks (primary-keys ds)))
          (doseq [t tenant-tables]
            (is (contains? (get live t) "tenant_id") t)
            (is (:null? (get-in live [t "tenant_id"])) t)))
        (testing "definition versions are unique with a null tenant"
          (let [ins #(jdbc/execute! ds ["INSERT INTO wf.definitions
                       (definition_id, kind, model_key, version, deployment_id, file_id)
                       VALUES (?, 'process', 'k', 1, ?, ?)" %1 %1 %1])]
            (ins (random-uuid))
            (is (thrown? SQLException (ins (random-uuid))))))))))

(deftest ^:docker postgres-partitions
  (when (some #{:postgres} (test-db/kinds))
    (with-migrated [ds :postgres]
      (let [parts (fn [parent]
                    (into #{}
                          (map :relname)
                          (q ds "SELECT c.relname FROM pg_inherits i
                                 JOIN pg_class c ON c.oid = i.inhrelid
                                 WHERE i.inhparent = ?::regclass" parent)))
            this-month (str/replace (subs (str (java.time.LocalDate/now)) 0 7) "-" "_")]
        (testing "ten partitioned tables, none partitioned elsewhere"
          (is (= #{"events" "files" "notes" "decisions" "runs" "steps" "variables" "tasks"
                   "participants" "incidents"}
                 (into #{} (map :relname)
                       (q ds "SELECT c.relname FROM pg_partitioned_table p
                              JOIN pg_class c ON c.oid = p.partrelid
                              JOIN pg_namespace n ON n.oid = c.relnamespace
                              WHERE n.nspname = 'wf'")))))
        (testing "open and closed sides"
          (is (= #{"tasks_open" "tasks_closed"} (parts "wf.tasks")))
          (is (contains? (parts "wf_part.tasks_closed") (str "tasks_" this-month)))
          (is (contains? (parts "wf_part.tasks_closed") "tasks_1970_01")))
        (testing "migration made base, current and three months ahead"
          (is (= 5 (count (parts "wf.events"))))
          (is (contains? (parts "wf.events") "events_1970_01")
              "no default partition")
          (is (not-any? #(str/includes? % "default") (parts "wf.events"))))
        (testing "idempotent"
          (is (= 0 (:n (first (q ds "SELECT wf.create_partitions() AS n")))))
          (is (= 10 (:n (first (q ds "SELECT wf.create_partition(date '2031-05-17') AS n")))))
          (is (= 0 (:n (first (q ds "SELECT wf.create_partition(date '2031-05-01') AS n")))))
          (is (contains? (parts "wf.events") "events_2031_05"))
          (is (contains? (parts "wf_part.runs_closed") "runs_2031_05")))
        (testing "closing a row moves it to the closed side and its month"
          (let [id (random-uuid)
                where #(:p (first (q ds "SELECT tableoid::regclass::text AS p FROM wf.runs")))]
            (jdbc/execute! ds ["INSERT INTO wf.definitions
              (definition_id, kind, model_key, version, deployment_id, file_id)
              VALUES (?, 'process', 'p', 1, ?, ?)" id id id])
            (jdbc/execute! ds ["INSERT INTO wf.runs (run_id, open, period, root_id, definition_id,
              status, started_at, seq) VALUES (?, true, date '2031-05-01', ?, ?, 'active', now(), 1)"
                               id id id])
            (is (= "wf_part.runs_open" (where)))
            (jdbc/execute! ds ["UPDATE wf.runs SET open = false WHERE run_id = ?" id])
            (is (= "wf_part.runs_2031_05" (where)))))
        (testing "open variables are unique per scope and name"
          (let [scope (random-uuid)
                ins #(jdbc/execute! ds ["INSERT INTO wf.variables (variable_id, open, period,
                  scope_id, name, type, status, created_at)
                  VALUES (?, true, date '2031-05-01', ?, 'x', 'string', 'created', now())"
                                        (random-uuid) scope])]
            (ins)
            (is (thrown? SQLException (ins)))))))))

(deftest ^:docker postgres-role-rights
  (when (some #{:postgres} (test-db/kinds))
    (with-migrated [ds :postgres]
      (let [ev (fn [c]
                 (jdbc/execute! c ["INSERT INTO wf.events (period, event_id, stream_kind, stream_id,
                   seq, type, version, at, recorded_at, op_id, data_hash, hash)
                   VALUES (date_trunc('month', now())::date, nextval('wf.event_ids'), 'run', ?, 1,
                   'run/started', 1, now(), now(), ?, '\\x00', '\\x00')"
                                   (random-uuid) (random-uuid)]))]
        (testing "service reads and inserts"
          (as-role ds "wf_service"
                   (fn [c]
                     (ev c)
                     (is (= 1 (:n (jdbc/execute-one! c ["SELECT count(*) AS n FROM wf.events"]
                                                     {:builder-fn rs/as-unqualified-lower-maps})))))))
        (testing "service cannot change or remove log rows"
          (as-role ds "wf_service"
                   (fn [c]
                     (doseq [[t col] [["events" "hash"] ["files" "sha256"] ["seals" "hash"]]
                             stmt [(str "UPDATE wf." t " SET " col " = " col)
                                   (str "DELETE FROM wf." t)
                                   (str "TRUNCATE wf." t)]]
                       (is (denied? #(jdbc/execute! c [stmt])) stmt)))))
        (testing "service has no access to wf_part"
          (as-role ds "wf_service"
                   (fn [c]
                     (is (denied? #(jdbc/execute! c ["SELECT * FROM wf_part.events_1970_01"])))
                     (is (denied? #(jdbc/execute! c ["CREATE TABLE wf_part.x (a int)"]))))))
        (testing "service may call the partition function and use other tables"
          (as-role ds "wf_service"
                   (fn [c]
                     (is (= 0 (:n (jdbc/execute-one! c ["SELECT wf.create_partitions() AS n"]
                                                     {:builder-fn rs/as-unqualified-lower-maps}))))
                     (jdbc/execute! c ["INSERT INTO wf.filters (filter_id, resource_type, name, query)
                                        VALUES (?, 'Task', 'f', '{}'::jsonb)" (random-uuid)])
                     (jdbc/execute! c ["DELETE FROM wf.filters"])
                     (is (denied? #(jdbc/execute! c ["TRUNCATE wf.filters"]))))))
        (testing "maintenance may update and delete log rows, not truncate, and sees wf_part"
          (as-role ds "wf_maintenance"
                   (fn [c]
                     (jdbc/execute! c ["UPDATE wf.events SET data = NULL, data_salt = NULL"])
                     (jdbc/execute! c ["SELECT * FROM wf_part.events_1970_01"])
                     (is (denied? #(jdbc/execute! c ["TRUNCATE wf.events"])))
                     (is (denied? #(jdbc/execute! c ["UPDATE wf.seals SET hash = hash"])))
                     (jdbc/execute! c ["DELETE FROM wf.events"]))))))))

(deftest down-then-up
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-migrated [ds kind]
        (let [ids (migrate/migration-ids kind)]
          (is (= 18 (count ids)))
          (rollback-all! kind ds)
          (is (empty? (spec/live-schema ds)))
          (is (= ids (migrate/migrate! kind ds)))
          (is (empty? (spec/schema-problems (spec/load-spec) (spec/live-schema ds)
                                            {:complete? true}))))))))
