;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.standalone
  "Tasks outside a process, subtasks among them: one :task stream each, changed without the
   engine. `svc` is the command service; `ctx` is {:now :actor :op-id}; `task` is a row of wf.tasks
   in kebab keys. Functions taking `tx` run inside the caller's transaction."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.id :as id]
            [wf.schema.event :as ev]
            [wf.service.files :as files]
            [wf.service.identity :as identity]
            [wf.store.events :as events])
  (:import (java.sql SQLException Timestamp)
           (java.time Instant LocalDate OffsetDateTime ZoneOffset)
           (java.time.temporal ChronoUnit)))

;;; Rows

(defn- value-in
  [x]
  (cond
    (instance? Timestamp x) (.toInstant ^Timestamp x)
    (instance? OffsetDateTime x) (.toInstant ^OffsetDateTime x)
    (instance? java.sql.Date x) (.toLocalDate ^java.sql.Date x)
    :else x))

(defn query
  "Rows with kebab keys and java.time values."
  [db sql-params]
  (mapv #(update-vals % value-in)
        (jdbc/execute! db sql-params {:builder-fn rs/as-unqualified-kebab-maps})))

(defn task-row
  "The task, open or closed, or nil."
  [db task-id]
  (first (query db ["SELECT * FROM wf.tasks WHERE task_id = ?" task-id])))

(defn api-id
  "The id clients know the task by."
  [{:keys [task-id client-id]}]
  (or client-id (id/uuid->text task-id)))

;;; Transactions and events

(defn- retryable?
  [^Throwable t]
  (loop [t t]
    (cond (nil? t) false
          ;; 23505: two appends to one stream drew the same seq
          (and (instance? SQLException t) (#{"40001" "23505"} (.getSQLState ^SQLException t))) true
          :else (recur (.getCause t)))))

(defn now-ctx
  [{:keys [clock ids]} actor]
  {:now (.truncatedTo ^Instant (clock) ChronoUnit/MICROS) :actor actor :op-id (ids)})

(defn transact
  "Runs (f tx ctx) in a transaction, retried on a concurrent change."
  [{:keys [ds store] :as svc} actor f]
  (let [attempt #(jdbc/with-transaction [tx ds]
                   (events/txid! store tx)
                   (f tx (now-ctx svc actor)))]
    (events/call-with-commit-lock
     store
     (fn []
       (loop [n 0]
         (let [r (try {:ok (attempt)}
                      (catch Throwable t
                        (if (and (< n 2) (retryable? t)) {:retry true} (throw t))))]
           (if (:retry r) (recur (inc n)) (:ok r))))))))

(defn month-start
  ^LocalDate [^Instant at]
  (.withDayOfMonth (LocalDate/ofInstant at ZoneOffset/UTC) 1))

(defn stream-of
  "The stream that holds a task's events: its run's, or its own."
  [{:keys [store]} tx {:keys [task-id run-id root-id period]}]
  (if run-id
    {:stream-kind :run :stream-id run-id :run-id run-id :root-id root-id
     :period (:period (events/find-run store tx run-id))}
    {:stream-kind :task :stream-id task-id :period period}))

(defn emit!
  "Chains [type data] pairs onto a stream, inserts, projects and grants. Returns the events."
  [{:keys [store project! identity]} tx {:keys [now actor op-id]}
   {:keys [stream-kind stream-id run-id root-id period]} pairs]
  (if (empty? pairs)
    []
    (let [stored (loop [[[type data :as p] & more] pairs
                        prev (peek (events/stream-events store tx period stream-id))
                        out []]
                   (if-not p
                     out
                     (let [e (chain/chain-event
                              (:hash prev)
                              (assoc (ev/decided type data)
                                     :stream/kind stream-kind :stream/id stream-id
                                     :seq (inc (or (:seq prev) 0)) :op-id op-id :actor actor
                                     :at now :recorded-at now :tenant-id nil :root-id root-id))
                           e (events/insert-event! store tx period e)]
                       (recur more e (conj out e)))))]
      (project! tx {:run-id run-id :root-id root-id :events stored})
      (identity/task-grants! identity tx stored {:now now :actor actor :op-id op-id})
      stored)))

(defn lock!
  "Locks the open row of a standalone task; nil when there is none."
  [tx task-id]
  (when (first (query tx ["SELECT task_id FROM wf.tasks WHERE task_id = ? AND open FOR UPDATE" task-id]))
    (task-row tx task-id)))

;;; Ending

(defn end!
  "Ends a task and, as Camunda, its subtasks. status: :completed or :deleted."
  [svc tx ctx task status]
  (emit! svc tx ctx (stream-of svc tx task) [[:task/ended {:task-id (:task-id task) :status status}]])
  (doseq [child (query tx [(str "SELECT * FROM wf.tasks WHERE parent_id = ? AND open"
                                " AND run_id IS NULL ORDER BY task_id")
                           (:task-id task)])]
    ;; a parent loop would otherwise end a task twice
    (when (:open (task-row tx (:task-id child)))
      (end! svc tx ctx child status))))

(def ^:private closing #{:step/completed :step/cancelled :run/ended :job/created})

(defn close-orphans!
  "Ends the subtasks of the process tasks that the events of a run closed."
  [svc tx run-id stored ctx]
  (when (some (comp closing :type) stored)
    (doseq [child (query tx [(str "SELECT c.*, p.status AS parent_status FROM wf.tasks c"
                                  " JOIN wf.tasks p ON p.task_id = c.parent_id"
                                  " WHERE c.open AND c.run_id IS NULL AND p.run_id = ? AND NOT p.open"
                                  " ORDER BY c.task_id")
                             run-id])]
      (end! svc tx ctx child (keyword (:parent-status child))))))

;;; Changes

(defn- changed
  "Events for new field values and, unless action is nil, an assignment."
  [task changes action assignee]
  (let [t (merge task changes)]
    (cond-> [[:task/updated (cond-> {:task-id (:task-id task) :name (:name t)
                                     :description (:description t) :owner (:owner t)
                                     :delegation (:delegation t) :priority (long (:priority t))
                                     :due (:due-at t) :follow-up (:follow-up-at t)}
                              (contains? changes :parent-id) (assoc :parent-id (:parent-id t)))]]
      action (conj [:task/assigned {:task-id (:task-id task) :assignee assignee :action action}]))))

(defn events-for
  "[type data] pairs for a task command on a standalone task, other than those that end it."
  [task {:keys [user-id group-id op role] :as c}]
  (let [user (not-empty user-id)
        tid (:task-id task)
        add? (= :add op)]
    (case (:type c)
      :task/claim
      (do (when (and user (:assignee task) (not= user (:assignee task)))
            (throw (ex-info (str "Task '" (api-id task) "' is already claimed by someone else.")
                            {:type :engine/task-claimed})))
          (changed task {} (if user :claim :unclaim) user))
      :task/assign (changed task {} (if user :assign :unclaim) user)
      :task/delegate (changed task {:owner (or (:owner task) (:assignee task)) :delegation "pending"}
                              :delegate user)
      :task/resolve (changed task {:delegation "resolved"} :resolve (:owner task))
      :task/update
      (let [assignee (not-empty (:assignee c))]
        (changed task
                 (cond-> {:name (:name c) :description (:description c) :owner (:owner c)
                          :delegation (:delegation c) :priority (:priority c)
                          :due-at (:due c) :follow-up-at (:follow-up c)}
                   (contains? c :parent-id) (assoc :parent-id (:parent-id c)))
                 (when (not= assignee (:assignee task)) (if assignee :assign :unclaim))
                 assignee))
      :task/link
      (case role
        "assignee" (changed task {} (if add? :assign :unclaim) (when add? user))
        "owner" (changed task {:owner (when add? user)} nil nil)
        [[(if add? :task/identity-added :task/identity-removed)
          (cond-> {:task-id tid :role role}
            user (assoc :user-id user)
            group-id (assoc :group-id group-id))]]))))

;;; Variables

(defn write-variables!
  "Sets and removes variables in the task's own scope."
  [{:keys [store] :as svc} tx ctx task {:keys [variables] rm :remove}]
  (let [tid (:task-id task)
        stream (stream-of svc tx task)
        set-seqs (into {}
                       (comp (filter #(= :variable/set (:type %)))
                             (map (fn [e] [(:name (:data e)) (:seq e)])))
                       (events/stream-events store tx (:period stream) tid))
        [command stored-files] (files/extract svc {:variables variables})
        vs (:variables command)]
    (emit! svc tx ctx stream
           (concat
            (for [[n v] (sort-by key vs)]
              [:variable/set (cond-> {:name n :scope tid :task-id tid :value v}
                               (set-seqs n) (assoc :replaces (set-seqs n)))])
            (for [n (sort (distinct rm))
                  :when (set-seqs n)]
              [:variable/removed {:name n :scope tid :set-seq (set-seqs n)}])))
    (files/store! svc tx {:period (:period stream) :owner-id tid} stored-files
                  (keep (comp :ref val) vs) (:now ctx))))

;;; Creating

(def ^:private max-id-length 64)

(defn- persistence-error
  "Camunda's code is 10002 for an id too long for its column, 0 for a duplicate."
  [code]
  (ex-info (str "An exception occurred in the persistence layer. Please check the server logs for a "
                "detailed message and the entire exception stack trace.")
           {:type :task/persistence :code code}))

(defn create!
  "fields: :id (the client's, optional) :name :description :assignee :owner :delegation :due
   :follow-up :priority :parent-id (API text). Returns the new task's row."
  [{:keys [ids] :as svc} actor {:keys [parent-id] :as fields}]
  (transact
   svc actor
   (fn [tx ctx]
     (let [text (not-empty (:id fields))
           tid (if text (id/text->uuid text) (ids))
           client-id (when (and text (not= text (id/uuid->text tid))) text)
           parent (not-empty parent-id)]
       (when (> (count text) max-id-length)
         (throw (persistence-error 10002)))
       (when (or (task-row tx tid)
                 (seq (query tx ["SELECT seq FROM wf.events WHERE stream_id = ? FETCH FIRST 1 ROWS ONLY" tid])))
         (throw (persistence-error 0)))
       (when (and parent (not (:open (task-row tx (id/text->uuid parent)))))
         (throw (ex-info (str "Could not save task: Parent task with id '" parent
                              "' does not exist: parentTask is null")
                         {:type :task/no-parent})))
       (emit! svc tx ctx {:stream-kind :task :stream-id tid :period (month-start (:now ctx))}
              [[:task/created
                (cond-> {:task-id tid :name (:name fields) :description (:description fields)
                         :assignee (not-empty (:assignee fields)) :owner (not-empty (:owner fields))
                         :delegation (:delegation fields) :priority (long (or (:priority fields) 0))
                         :due (:due fields) :follow-up (:follow-up fields)}
                  client-id (assoc :client-id client-id)
                  parent (assoc :parent-id (id/text->uuid parent)))]])
       (assoc (task-row tx tid) :op-id (:op-id ctx))))))
