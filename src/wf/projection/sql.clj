(ns wf.projection.sql
  "Loads the projection statements and executes operations from wf.projection.row. The two
  dialect statements (jsonb columns) are chosen from the connection, since project! receives only
  a transaction."
  (:require [next.jdbc :as jdbc]
            [wf.codec :as codec]
            [wf.store.dialect :as dialect]
            [wf.store.sql :as sql])
  (:import (java.sql Connection)
           (java.time Instant LocalDate)))

(defn- product-kind [^Connection conn]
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

(defn- coerce [x]
  (cond (instance? Instant x) (java.sql.Timestamp/from x)
        (instance? LocalDate x) (java.sql.Date/valueOf ^LocalDate x)
        :else x))

(defn- call [stmts tx name params]
  (if-let [f (get stmts name)]
    (f tx (update-vals params coerce))
    (throw (ex-info "Unknown projection statement" {:name name}))))

(defn- tables-with-steps
  "Open rows that follow a run when it migrates: table, id column."
  [] [["wf.steps" "step_id" true] ["wf.tasks" "task_id" true] ["wf.incidents" "incident_id" true]
      ["wf.jobs" "job_id" false] ["wf.subscriptions" "subscription_id" false]])

(defn- migrate-open-rows! [tx {:keys [run-id definition-id mapping]}]
  (doseq [[t idc open?] (tables-with-steps)]
    (doseq [r (jdbc/execute! tx [(str "SELECT " idc " AS id, process_step_id FROM " t
                                      " WHERE run_id = ?" (when open? " AND open"))
                                 run-id])]
      (let [new (get mapping (:process_step_id r) (:process_step_id r))]
        (jdbc/execute! tx [(str "UPDATE " t " SET definition_id = ?, process_step_id = ? WHERE "
                                idc " = ?")
                           definition-id new (:id r)])))))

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
  (call stmts tx :delete-stream-identity {:stream-id stream-id})
  (call stmts tx :delete-rule {:access-rule-id stream-id})
  (call stmts tx :delete-filter {:filter-id stream-id}))

(defn- delete-history! [stmts tx {:keys [target-stream-id seqs]}]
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

(defn- upsert-variable! [stmts tx p]
  (when (zero? (call stmts tx :update-variable p))
    (call stmts tx :insert-variable p))
  (call stmts tx :set-variable-meta p))

(defn- upsert! [stmts tx update insert p]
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
      :migrate-open-rows (migrate-open-rows! tx p)
      :fn (p tx stmts)
      (call stmts tx op p))))

(defn for-tx
  "Statement map for the connection's dialect."
  [tx]
  (statements (kind tx)))

(def call-stmt call)
