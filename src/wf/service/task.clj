;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.task
  "Operations on user tasks. A change to a process task is one engine command on its run; a
   standalone task is changed by wf.service.standalone. `svc` needs :ds and :command
   (wf.service.command); actor may be nil.
   Failures are ex-info with :type :task/*, and those of the command service and engine."
  (:require [wf.authz.context :as authz]
            [wf.id :as id]
            [wf.service.command :as cmd]
            [wf.service.standalone :as standalone]))

(def ^:private select
  (str "SELECT t.*, d.model_key AS definition_key FROM wf.tasks t"
       " LEFT JOIN wf.definitions d ON d.definition_id = t.definition_id WHERE t.task_id = ?"))

(defn find-any
  "The task row, open or closed, with :definition-key and :id (API text), or nil."
  [{:keys [ds]} task-id]
  (when task-id
    (when-let [t (first (standalone/query ds [select task-id]))]
      (assoc t :id (standalone/api-id t)))))

(defn lookup
  "`find-any` of an open task, or nil."
  [svc task-id]
  (let [t (find-any svc task-id)]
    (when (:open t) t)))

(defn not-found
  [task-id]
  (ex-info (str "Cannot find task with id " task-id ": task is null")
           {:type :task/not-found :task-id task-id}))

;;; Variable scopes

(defn lineage
  "The task and the tasks it is a subtask of, nearest first, stopping at a process task."
  [svc task]
  (loop [out [task] seen #{(:task-id task)}]
    (let [t (peek out)
          p (when-not (:run-id t) (lookup svc (:parent-id t)))]
      (if (and p (not (seen (:task-id p))))
        (recur (conj out p) (conj seen (:task-id p)))
        out))))

(defn- variable-names
  [{:keys [ds]} scope]
  (into #{} (map :name)
        (standalone/query ds ["SELECT name FROM wf.variables WHERE scope_id = ? AND open AND status = 'created'"
                              scope])))

(defn- variable-plan
  "Which tasks of the lineage take which changes: {:local [[task changes]] :run changes-or-nil}.
   A name goes where it is already set, else to the outermost scope."
  [svc line {:keys [variables local?] rm :remove}]
  (let [names (mapv #(variable-names svc (:task-id %)) line)
        top (peek line)
        owner (fn [n] (or (when local? 0)
                          (first (keep-indexed (fn [i s] (when (and (not (:run-id (line i))) (s n)) i))
                                               names))
                          (if (:run-id top) :run (dec (count line)))))
        by-set (group-by (comp owner key) variables)
        by-rm (group-by owner rm)
        changes (fn [k] {:variables (into {} (by-set k)) :remove (by-rm k)})]
    {:local (vec (for [[i t] (map-indexed vector line)
                       :when (or (by-set i) (by-rm i))]
                   [t (changes i)]))
     :run (when (or (by-set :run) (by-rm :run)) (changes :run))}))

(defn- run-standalone!
  "Writes the lineage's variables and then (more tx ctx), all in one transaction; a run at the top
   of the lineage takes its share through an engine command."
  [{:keys [command] :as svc} line c actor more]
  (let [{:keys [local run]} (variable-plan svc line c)
        write (fn [tx ctx]
                (doseq [[t changes] local]
                  (standalone/write-variables! command tx ctx t changes))
                (more tx ctx))]
    (if run
      (let [p (peek line)
            ctx (standalone/now-ctx command actor)]
        (authz/internal
         (cmd/execute! command (:run-id p)
                       (cond-> {:type :variables/set :task-id (:task-id p)
                                :variables (:variables run)}
                         (seq (:remove run)) (assoc :remove (vec (:remove run)))
                         actor (assoc :actor actor))
                       {:before-commit (fn [tx _] (write tx ctx))}))
        {:op-id (:op-id ctx)})
      (standalone/transact command actor
                           (fn [tx ctx]
                             (write tx ctx)
                             {:op-id (:op-id ctx)})))))

(defn- standalone-command!
  [{:keys [command] :as svc} task c actor]
  (authz/check! (if (= :variables/set (:type c)) :task-variables/set (:type c))
                {:task-id (:id task)})
  (let [line (lineage svc task)
        current (fn [tx] (or (standalone/lock! tx (:task-id task)) (throw (not-found (:id task)))))
        change (fn [tx ctx]
                 (let [t (current tx)]
                   (standalone/emit! command tx ctx (standalone/stream-of command tx t)
                                     (standalone/events-for t c))))]
    (case (:type c)
      :variables/set (run-standalone! svc line c actor (fn [tx _] (current tx)))
      :task/resolve (run-standalone! svc line (select-keys c [:variables]) actor change)
      :task/complete (run-standalone! svc line (select-keys c [:variables]) actor
                                      (fn [tx ctx]
                                        (standalone/end! command tx ctx (current tx) :completed)))
      :task/bpmn-error (throw (ex-info (str "ENGINE-13033 Propagation of bpmn error " (:error-code c)
                                            " failed. ")
                                       {:type :task/propagation}))
      :task/escalate (throw (ex-info (str "ENGINE-13033 Propagation of bpmn escalation "
                                          (:escalation-code c) " failed. ")
                                     {:type :task/propagation}))
      (standalone/transact command actor
                           (fn [tx ctx]
                             (change tx ctx)
                             {:op-id (:op-id ctx)})))))

;;; Operations

(defn execute!
  "Runs `command` (without :task-id) on the task."
  [{:keys [command] :as svc} task-id c actor]
  (let [{:keys [run-id] :as task} (or (lookup svc task-id)
                                      (throw (not-found (id/uuid->text task-id))))]
    (if-not run-id
      (standalone-command! svc task c actor)
      (try
        (cmd/execute! command run-id (cond-> (assoc c :task-id task-id)
                                       actor (assoc :actor actor)))
        (catch clojure.lang.ExceptionInfo e
          ;; completed since the lookup
          (if (#{:engine/no-such-step :command/run-ended} (:type (ex-data e)))
            (throw (not-found (:id task)))
            (throw e)))))))

(defn create!
  "See wf.service.standalone/create!."
  [{:keys [command]} fields actor]
  (authz/check! :task/create {})
  (standalone/create! command actor fields))

(defn delete!
  "Deletes a standalone task and its subtasks; a missing one is no error. Returns {:op-id}."
  [{:keys [command] :as svc} task-id actor]
  (let [t (find-any svc task-id)]
    (authz/check! :task/delete {:task-id (or (:id t) (id/uuid->text task-id))})
    (cond
      (not (:open t)) {}
      (:run-id t) (throw (ex-info "The task cannot be deleted because is part of a running process"
                                  {:type :task/in-process}))
      :else (standalone/transact
             command actor
             (fn [tx ctx]
               (when-let [row (standalone/lock! tx task-id)]
                 (standalone/end! command tx ctx row :deleted))
               {:op-id (:op-id ctx)})))))

(defn identity-links
  "[{:user-id :group-id :role}]: the links, then the assignee and the owner."
  [{:keys [ds]} task]
  (concat (standalone/query ds [(str "SELECT user_id, group_id, role FROM wf.participants"
                                     " WHERE task_id = ? AND open ORDER BY added_at, participant_id")
                                (:task-id task)])
          (for [[k role] [[:assignee "assignee"] [:owner "owner"]]
                :when (k task)]
            {:user-id (k task) :group-id nil :role role})))
