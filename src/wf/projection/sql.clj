;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.projection.sql
  "Loads the projection statements and executes operations from wf.projection.row. The two
   dialect statements (jsonb columns) are chosen from the connection, since project! receives only
   a transaction."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.codec :as codec]
            [wf.store.dialect :as dialect]
            [wf.store.sql :as sql])
  (:import (java.sql Connection)
           (java.time Instant LocalDate)))

(defn- product-kind
  [^Connection conn]
  (let [n (.getDatabaseProductName (.getMetaData conn))]
    (cond (re-find #"(?i)postgres" n) :postgres
          (re-find #"(?i)h2" n) :h2
          :else (throw (ex-info "Unsupported database" {:product n})))))

(defn kind
  "Dialect of a connection or transaction."
  [tx]
  (if (instance? Connection tx)
    (product-kind tx)
    (with-open [c (jdbc/get-connection tx)] (product-kind c))))

(def ^:private statements
  (memoize
   (fn [k]
     (let [[common dial] (dialect/sql-dirs k)]
       (into {} (map (fn [[n v]] [n (:fn v)]))
             (merge (sql/file-statements common "projection")
                    (sql/file-statements dial "projection")))))))

(defn- coerce
  [x]
  (cond (instance? Instant x) (java.sql.Timestamp/from x)
        (instance? LocalDate x) (java.sql.Date/valueOf ^LocalDate x)
        :else x))

(defn- call
  [stmts tx name params]
  (if-let [f (get stmts name)]
    (f tx (update-vals params coerce))
    (throw (ex-info "Unknown projection statement" {:name name}))))

(defn- migrate-job-definition
  "The target's job definition standing in for the one a job had."
  [tx old definition-id process-step]
  (when-let [o (when old
                 (jdbc/execute-one! tx ["SELECT type, configuration FROM wf.job_definitions WHERE job_definition_id = ?" old]
                                    {:builder-fn rs/as-unqualified-lower-maps}))]
    (let [cs (jdbc/execute! tx ["SELECT job_definition_id, configuration FROM wf.job_definitions WHERE definition_id = ? AND process_step_id = ? AND type = ?"
                                definition-id process-step (:type o)]
                            {:builder-fn rs/as-unqualified-lower-maps})]
      (:job_definition_id (or (first (filter #(= (:configuration o) (:configuration %)) cs))
                              (first cs))))))

(defn- migrate-step!
  "Open rows of a step follow it into the target definition; closed history keeps its own."
  [tx {:keys [step-id definition-id process-step move? parent-id]}]
  (jdbc/execute! tx (into [(str "UPDATE wf.steps SET definition_id = ?, process_step_id = ?"
                                (when move? ", parent_id = ?") " WHERE step_id = ? AND open")
                           definition-id process-step]
                          (concat (when move? [parent-id]) [step-id])))
  (doseq [t ["wf.tasks" "wf.incidents"]]
    (jdbc/execute! tx [(str "UPDATE " t " SET definition_id = ?, process_step_id = ? WHERE step_id = ? AND open")
                       definition-id process-step step-id]))
  (jdbc/execute! tx ["UPDATE wf.subscriptions SET definition_id = ?, process_step_id = ? WHERE step_id = ?"
                     definition-id process-step step-id])
  (doseq [j (jdbc/execute! tx ["SELECT job_id, job_definition_id FROM wf.jobs WHERE step_id = ?" step-id]
                           {:builder-fn rs/as-unqualified-lower-maps})]
    (jdbc/execute! tx ["UPDATE wf.jobs SET definition_id = ?, process_step_id = ?, job_definition_id = COALESCE(CAST(? AS uuid), job_definition_id) WHERE job_id = ?"
                       definition-id process-step
                       (some-> (migrate-job-definition tx (:job_definition_id j) definition-id process-step) str)
                       (:job_id j)])))

(def ^:private run-row-deletes
  [:delete-run-participants :delete-run-notes :delete-run-tasks :delete-run-steps
   :delete-run-variables :delete-run-incidents :delete-run-decisions :delete-run-jobs
   :delete-run-subscriptions :delete-run-row])

(defn delete-stream-rows!
  "Removes every derived row of a stream (a run, a standalone task or decision stream)."
  [stmts tx stream-id]
  (doseq [n run-row-deletes] (call stmts tx n {:run-id stream-id}))
  (doseq [n [:delete-task-stream-participants :delete-task-stream-task
             :delete-task-stream-variables :delete-task-stream-notes :delete-decision-stream]]
    (call stmts tx n {:stream-id stream-id}))
  (doseq [n [:delete-start-subscriptions :delete-start-jobs :delete-start-incidents
             :delete-definition-job-definitions]]
    (call stmts tx n {:definition-id stream-id}))
  (call stmts tx :delete-stream-memberships {:stream-id stream-id})
  (doseq [n [:delete-batch-incidents :delete-batch-jobs :delete-batch-job-definitions
             :delete-batch-row]]
    (call stmts tx n {:batch-id stream-id}))
  (call stmts tx :delete-stream-identity {:stream-id stream-id})
  (call stmts tx :delete-rule {:access-rule-id stream-id})
  (call stmts tx :delete-filter {:filter-id stream-id}))

(defn- delete-history!
  [stmts tx {:keys [target-stream-id seqs]}]
  (if (empty? seqs)
    (delete-stream-rows! stmts tx target-stream-id)
    (do
      (doseq [{:keys [type version data]} (call stmts tx :select-events-by-seqs
                                                {:stream-id target-stream-id :seqs seqs})
              :when (and data (= "variable/set" type))
              :let [d (codec/decode-data :variable/set version data :json)
                    p (select-keys d [:name :scope])
                    p {:name (:name p) :scope-id (:scope p)}]]
        (call stmts tx :hide-variable p)
        (call stmts tx :delete-closed-variable p))
      (call stmts tx :delete-decisions-by-seqs {:stream-id target-stream-id :seqs (vec seqs)}))))

(defn- upsert-variable!
  [stmts tx p]
  (when (zero? (call stmts tx :update-variable p))
    (call stmts tx :insert-variable p))
  (call stmts tx :set-variable-meta p))

(defn- upsert!
  [stmts tx update insert p]
  (when (zero? (call stmts tx update p))
    (call stmts tx insert p)))

(defn exec!
  "Runs operations (see wf.projection.row); nil operations are skipped."
  [stmts tx ops]
  (doseq [[op p] (remove nil? ops)]
    (case op
      :upsert-variable (upsert-variable! stmts tx p)
      :upsert-deployment (upsert! stmts tx :update-deployment :insert-deployment p)
      :upsert-definition (upsert! stmts tx :update-definition :insert-definition p)
      :upsert-identity (upsert! stmts tx :update-identity :insert-identity p)
      :upsert-rule (upsert! stmts tx :update-rule :insert-rule p)
      :upsert-filter (upsert! stmts tx :update-filter :insert-filter p)
      :delete-history (delete-history! stmts tx p)
      :migrate-step (migrate-step! tx p)
      :fn (p tx stmts)
      (call stmts tx op p))))

(defn for-tx
  "Statement map for the connection's dialect."
  [tx]
  (statements (kind tx)))

(def call-stmt call)
