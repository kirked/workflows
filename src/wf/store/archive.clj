;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.archive
  "Partition and row operations behind `archive` (DESIGN 6.6), PostgreSQL only. The DDL runs as
   the owner of the tables: DETACH PARTITION ... CONCURRENTLY cannot run inside a function, so it
   cannot be delegated to a definer function the way partition creation is. Table names come from
   constants and a validated month, never from input."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.archive.export :as export])
  (:import (java.time LocalDate)))

(defn parent-of
  "The table a month's partition of `t` hangs from."
  [t]
  (if (#{"events" "files" "notes" "decisions"} t)
    (str "wf." t)
    (str "wf_part." t "_closed")))

(defn- q
  [ds sql & params]
  (jdbc/execute! ds (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- ddl!
  [ds sql]
  (with-open [c (jdbc/get-connection ds)]
    (.setAutoCommit c true)
    (jdbc/execute! c [sql])))

(defn partitions
  "{table {:attached? bool :pending? bool}} for the tables of the month that exist."
  [ds ^LocalDate p]
  (let [names (into {} (map (fn [t] [(str t "_" (export/suffix p)) t])) export/table-names)
        rows (q ds (str "SELECT c.relname, c.relispartition AS attached, COALESCE(i.inhdetachpending, false) AS pending"
                        " FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                        " LEFT JOIN pg_inherits i ON i.inhrelid = c.oid"
                        " WHERE n.nspname = 'wf_part' AND c.relname IN ("
                        (str/join "," (map #(str "'" % "'") (keys names))) ")"))]
    (into {} (map (fn [r] [(get names (:relname r)) {:attached? (:attached r) :pending? (:pending r)}])) rows)))

(defn detach!
  "Detaches the month's partition of `t` without blocking readers or writers of the rest; picks
   up a detach that an earlier run left pending."
  [ds t ^LocalDate p {:keys [pending?]}]
  (ddl! ds (str "ALTER TABLE " (parent-of t) " DETACH PARTITION " (export/table-of t p)
                (if pending? " FINALIZE" " CONCURRENTLY"))))

(defn attach!
  "Attaches the month's table of `t`; a CHECK on the bounds spares the scan that validating them
   would hold the table for."
  [ds t ^LocalDate p]
  (let [tbl (export/table-of t p)
        lo (str p)
        hi (str (.plusMonths p 1))
        c (str "attach_" t "_" (export/suffix p))]
    (ddl! ds (str "ALTER TABLE " tbl " ADD CONSTRAINT " c " CHECK (period >= DATE '" lo "' AND period < DATE '" hi "')"))
    (ddl! ds (str "ALTER TABLE " (parent-of t) " ATTACH PARTITION " tbl
                  " FOR VALUES FROM ('" lo "') TO ('" hi "')"))
    (ddl! ds (str "ALTER TABLE " tbl " DROP CONSTRAINT " c))))

(defn drop-table!
  [ds t ^LocalDate p]
  (ddl! ds (str "DROP TABLE IF EXISTS " (export/table-of t p))))

;;; What stands in the way

(defn open-roots
  "Ids of the open runs that started in the month (every open run has an open root in its own
   month or an earlier one, so the roots are the runs whose root is themselves) and of the open
   standalone tasks created in it."
  [ds ^LocalDate p]
  {:runs (mapv :run_id (q ds "SELECT run_id FROM wf.runs WHERE open AND period = ? AND root_id = run_id ORDER BY started_at"
                          (java.sql.Date/valueOf p)))
   :tasks (mapv :task_id (q ds "SELECT task_id FROM wf.tasks WHERE open AND period = ? AND run_id IS NULL"
                            (java.sql.Date/valueOf p)))})

(defn pending-removal
  "The items of waiting `removal` jobs that name the month."
  [ds ^LocalDate p]
  (into []
        (comp (map :payload)
              (mapcat #(get (json/read-json %) "items"))
              (filter #(= (str p) (get % "period"))))
        (q ds "SELECT CAST(payload AS text) AS payload FROM wf.jobs WHERE kind = 'removal'")))

(defn last-sealed-event
  [ds]
  (or (:last_event_id (first (q ds "SELECT last_event_id FROM wf.seals ORDER BY seal_id DESC LIMIT 1"))) 0))

(defn period-max-event
  [ds ^LocalDate p]
  (:m (first (q ds "SELECT max(event_id) AS m FROM wf.events WHERE period = ?" (java.sql.Date/valueOf p)))))

;;; Moving open work forward

(defn move-run-tree!
  "Moves the rows of the run tree under `root-id` from month `from` to `to` in one transaction,
   after locking the root as every command does. Hashes exclude `period`, so nothing else changes."
  [ds root-id ^LocalDate from ^LocalDate to]
  (jdbc/with-transaction [tx ds]
    (when (seq (q tx "SELECT 1 FROM wf.runs WHERE run_id = ? AND open AND period = ? FOR UPDATE"
                  root-id (java.sql.Date/valueOf from)))
      (let [f (java.sql.Date/valueOf from)
            t (java.sql.Date/valueOf to)
            by-root (fn [table] (jdbc/execute-one! tx [(str "UPDATE wf." table " SET period = ? WHERE period = ? AND root_id = ?") t f root-id]))]
        (jdbc/execute-one! tx ["UPDATE wf.files SET period = ? WHERE period = ? AND (owner_id IN (SELECT stream_id FROM wf.events WHERE root_id = ? AND period = ?) OR owner_id IN (SELECT task_id FROM wf.tasks WHERE root_id = ? AND period = ?))"
                               t f root-id f root-id f])
        (jdbc/execute-one! tx ["UPDATE wf.participants SET period = ? WHERE period = ? AND task_id IN (SELECT task_id FROM wf.tasks WHERE root_id = ? AND period = ?)"
                               t f root-id f])
        (doseq [table ["runs" "steps" "variables" "tasks" "incidents" "notes" "decisions" "events"]]
          (by-root table))
        true))))

(defn move-task!
  "As move-run-tree!, for an open standalone task."
  [ds task-id ^LocalDate from ^LocalDate to]
  (jdbc/with-transaction [tx ds]
    (when (seq (q tx "SELECT 1 FROM wf.tasks WHERE task_id = ? AND open AND period = ? FOR UPDATE"
                  task-id (java.sql.Date/valueOf from)))
      (let [f (java.sql.Date/valueOf from)
            t (java.sql.Date/valueOf to)]
        (doseq [[table col] [["files" "owner_id"] ["participants" "task_id"] ["notes" "task_id"]
                             ["variables" "task_id"] ["events" "stream_id"] ["tasks" "task_id"]]]
          (jdbc/execute-one! tx [(str "UPDATE wf." table " SET period = ? WHERE period = ? AND " col " = ?") t f task-id]))
        true))))

;;; Detached tables

(defn erase-in-detached!
  "What `clean` does to events and files, applied to a month's detached tables. `item`:
   {:stream-id :seqs :mode}."
  [ds ^LocalDate p {:keys [stream-id seqs mode]}]
  (let [ev (export/table-of "events" p)
        fl (export/table-of "files" p)
        exists? (fn [t] (some? (:r (first (q ds "SELECT to_regclass(?) AS r" t)))))]
    (when (exists? ev)
      (cond
        (= :purge mode)
        (do (jdbc/execute! ds [(str "DELETE FROM " fl " WHERE owner_id = ?") stream-id])
            (jdbc/execute! ds [(str "DELETE FROM " ev " WHERE stream_id = ?") stream-id]))

        (empty? seqs)
        (do (jdbc/execute! ds [(str "UPDATE " ev " SET data = NULL, data_salt = NULL WHERE stream_id = ?"
                                    " AND data IS NOT NULL AND type NOT IN ('history/deleted', 'stream/purged')") stream-id])
            (jdbc/execute! ds [(str "DELETE FROM " fl " WHERE owner_id = ?") stream-id]))

        :else
        (let [refs (into #{}
                         (comp (mapcat #(re-seq #"\"(?:ref|file-id)\"\s*:\s*\"([0-9a-f-]{36})\"" (:data %)))
                               (keep #(some-> (second %) parse-uuid)))
                         (jdbc/execute! ds (into [(str "SELECT CAST(data AS text) AS data FROM " ev " WHERE stream_id = ? AND data IS NOT NULL AND seq IN ("
                                                       (str/join "," (repeat (count seqs) "?")) ")") stream-id] seqs)
                                        {:builder-fn rs/as-unqualified-lower-maps}))]
          (jdbc/execute! ds (into [(str "UPDATE " ev " SET data = NULL, data_salt = NULL WHERE stream_id = ? AND seq IN ("
                                        (str/join "," (repeat (count seqs) "?")) ")"
                                        " AND data IS NOT NULL AND type NOT IN ('history/deleted', 'stream/purged')") stream-id] seqs))
          (when (seq refs)
            (jdbc/execute! ds (into [(str "DELETE FROM " fl " WHERE owner_id = ? AND file_id IN ("
                                          (str/join "," (repeat (count refs) "?")) ")") stream-id] refs))))))))
