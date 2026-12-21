;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.authz.mapping
  "What Camunda 7.24 has and requires, as data.")

(def ^:private crud #{:read :update :create :delete})

(def ^:private external
  "Ours, not Camunda's: fetch, lock, complete and fail external tasks and nothing else."
  :work-external-task)

(defn- res
  [n perms]
  {:type n :permissions (into #{:none :all} perms)})

(def resources
  {:application (res 0 [:access])
   :user (res 1 crud)
   :group (res 2 crud)
   :group-membership (res 3 [:create :delete])
   :authorization (res 4 crud)
   :filter (res 5 crud)
   :process-definition
   (res 6 [:read :update :delete :retry-job :read-task :update-task :create-instance :read-instance
           :update-instance :delete-instance :read-history :delete-history :task-work :task-assign
           :migrate-instance :suspend-instance :update-instance-variable :update-task-variable
           :suspend :read-instance-variable :read-history-variable :read-task-variable
           :update-history :work-external-task])
   :task (res 7 [:read :update :create :delete :read-history :task-work :task-assign
                 :update-variable :read-variable])
   :process-instance (res 8 [:read :update :create :delete :retry-job :suspend :update-variable
                             :work-external-task])
   :deployment (res 9 [:read :create :delete])
   :decision-definition (res 10 [:read :update :create-instance :read-history :delete-history])
   :tenant (res 11 crud)
   :tenant-membership (res 12 [:create :delete])
   :batch (res 13 [:read :update :create :delete :read-history :delete-history
                   :create-batch-migrate-process-instances :create-batch-modify-process-instances
                   :create-batch-restart-process-instances
                   :create-batch-delete-running-process-instances
                   :create-batch-delete-finished-process-instances
                   :create-batch-delete-decision-instances :create-batch-set-job-retries
                   :create-batch-set-external-task-retries
                   :create-batch-update-process-instances-suspend :create-batch-set-removal-time
                   :create-batch-set-variables :create-batch-correlate-message])
   :decision-requirements-definition (res 14 [:read])
   :report (res 15 crud)
   :dashboard (res 16 crud)
   :operation-log-category (res 17 [:read :update :delete])
   :optimize (res 18 [:edit :share])
   :historic-task (res 19 [:read :read-variable])
   :historic-process-instance (res 20 [:read])
   :system (res 21 [:read :set :delete])})

;;; Commands: every clause must pass; a clause passes if any alternative does.
;;; Alternative: [resource permission id-key], :any meaning no particular resource.

(defn- one
  [resource permission id-key]
  [[[resource permission id-key]]])

(defn- instance-op
  "Instance permission or the matching one on its definition; `extra` are finer
   grained pairs Camunda also accepts."
  [pi-perm pd-perm & extra]
  [(vec (concat (for [[a b] (partition 2 extra)
                      alt [[:process-instance a :run-id] [:process-definition b :definition-key]]]
                  alt)
                [[:process-instance pi-perm :run-id] [:process-definition pd-perm :definition-key]]))])

(defn- task-op
  [task-perm pd-perm & extra]
  [(vec (concat (for [[a b] (partition 2 extra)
                      alt [[:task a :task-id] [:process-definition b :definition-key]]]
                  alt)
                [[:task task-perm :task-id] [:process-definition pd-perm :definition-key]]))])

(def ^:private update-instance (instance-op :update :update-instance))
(def ^:private read-instance (instance-op :read :read-instance))
(def ^:private suspend-instance (instance-op :update :update-instance :suspend :suspend-instance))
(def ^:private retry-job (instance-op :update :update-instance :retry-job :retry-job))
(def ^:private set-variables
  (instance-op :update :update-instance :update-variable :update-instance-variable))
(def ^:private task-work (task-op :update :update-task :task-work :task-work))
(def ^:private task-assign (task-op :update :update-task :task-assign :task-assign))

(defn- or-worker
  "A clause list, each also passed by the worker permission."
  [clauses]
  (mapv #(into % [[:process-instance external :run-id]
                  [:process-definition external :definition-key]])
        clauses))

(def ^:private work-external
  "Camunda's read and update on the instance, or the worker permission."
  (or-worker (into read-instance update-instance)))

(def ^:private start-instance
  [[[:process-instance :create :any]]
   [[:process-definition :create-instance :definition-key]]])

(defn- batch
  [permission]
  [[[:batch permission :any] [:batch :create :any]]])

(defn- crud-ops
  [resource id-key]
  {[resource :create] (one resource :create :any)
   [resource :read]   (one resource :read id-key)
   [resource :update] (one resource :update id-key)
   [resource :delete] (one resource :delete id-key)})

(def commands
  (into
   {:deployment/create (one :deployment :create :any)
    :deployment/read (one :deployment :read :deployment-id)
    :deployment/delete (one :deployment :delete :deployment-id)

    :process-definition/read (one :process-definition :read :definition-key)
    :process-definition/update (one :process-definition :update :definition-key)
    :process-definition/delete (one :process-definition :delete :definition-key)
    :process-definition/suspend
    [[[:process-definition :suspend :definition-key] [:process-definition :update :definition-key]]]

    :decision-definition/read (one :decision-definition :read :definition-key)
    :decision-definition/update (one :decision-definition :update :definition-key)
    :decision/evaluate (one :decision-definition :create-instance :definition-key)
    :decision-requirements/read (one :decision-requirements-definition :read :definition-key)

    :run/start start-instance
    :run/read read-instance
    :run/suspend suspend-instance
    :run/activate suspend-instance
    :run/modify update-instance
    :run/migrate [[[:process-definition :migrate-instance :definition-key]]
                  [[:process-definition :migrate-instance :target-definition-key]]]
    :run/cancel (instance-op :delete :delete-instance)
    :history/read (one :process-definition :read-history :definition-key)
    :history/delete (one :process-definition :delete-history :definition-key)
    :history/read-decision (one :decision-definition :read-history :definition-key)
    :history/delete-decision (one :decision-definition :delete-history :definition-key)

    :variables/read read-instance
    :variables/set set-variables

    ;; a message or signal that starts a process needs :run/start instead
    :message/correlate update-instance
    :signal/deliver update-instance
    :conditions/evaluate start-instance

    :job/read read-instance
    :job/execute update-instance
    :job/delete update-instance
    :job/recalculate update-instance
    :incident/create update-instance
    :job/set-retries retry-job
    :job/suspend suspend-instance
    :incident/resolve update-instance
    :incident/annotate update-instance

    :step/complete update-instance
    :step/bpmn-error update-instance
    :step/fail update-instance
    :external-task/fetch-and-lock work-external
    :external-task/complete (or-worker update-instance)
    :external-task/fail (or-worker update-instance)
    :external-task/lock (or-worker update-instance)
    :external-task/update update-instance
    :external-task/read read-instance

    :task/create (one :task :create :any)
    :task/read (task-op :read :read-task)
    :task/delete (one :task :delete :task-id)
    :task/claim task-work
    :task/complete task-work
    :task/resolve task-work
    :task/bpmn-error task-work
    :task/escalate task-work
    :task/assign task-assign
    :task/delegate task-assign
    :task/update task-assign
    :task/link task-assign
    :task-variables/read (task-op :read :read-task)
    :task-variables/set (task-op :update :update-task :update-variable :update-task-variable)

    :batch/read (one :batch :read :batch-id)
    :batch/read-history (one :batch :read-history :batch-id)
    :batch/suspend (one :batch :update :batch-id)
    :batch/delete (one :batch :delete :batch-id)
    :batch/delete-history (one :batch :delete-history :batch-id)
    :batch/migrate (batch :create-batch-migrate-process-instances)
    :batch/modify (batch :create-batch-modify-process-instances)
    :batch/restart (batch :create-batch-restart-process-instances)
    :batch/cancel (batch :create-batch-delete-running-process-instances)
    :batch/delete-finished (batch :create-batch-delete-finished-process-instances)
    :batch/delete-decisions (batch :create-batch-delete-decision-instances)
    :batch/set-job-retries (batch :create-batch-set-job-retries)
    :batch/set-external-task-retries (batch :create-batch-set-external-task-retries)
    :batch/suspend-instances (batch :create-batch-update-process-instances-suspend)
    :batch/set-removal-time (batch :create-batch-set-removal-time)
    :batch/set-variables (batch :create-batch-set-variables)
    :batch/correlate-message (batch :create-batch-correlate-message)

    :membership/create (one :group-membership :create :group-id)
    :membership/delete (one :group-membership :delete :group-id)
    :system/read (one :system :read :any)
    :system/delete (one :system :delete :any)
    :operation-log/update (one :operation-log-category :update :any)}
   (map (fn [[[resource op] check]]
          [(keyword (name resource) (name op)) check]))
   (merge (crud-ops :user :user-id)
          (crud-ops :group :group-id)
          (crud-ops :authorization :authorization-id)
          (crud-ops :filter :filter-id))))

;;; Query entities of resources/query/entities.edn: a row is visible if any
;;; alternative allows it. :column holds the resource id, or with :via a
;;; definition, run or task id that leads to the definition key. :read covers open
;;; rows and :history closed ones (:open names the flag).

(defn- on
  [resource permission column & {:as more}]
  (merge {:resource resource :permission permission :column column :type :uuid} more))

(defn- instance-rows
  "Rows belonging to a run: the instance itself or its definition."
  [run-col definition-col via permission]
  [(on :process-instance :read run-col)
   (on :process-definition permission definition-col :via via)])

(defn- history
  [column via]
  [(on :process-definition :read-history column :via via)])

(def ^:private subscriptions
  {:read (instance-rows "s.run_id" "s.run_id" :run :read-instance)})

(def entities
  {:user {:read [(on :user :read "u.identity_id" :type :text)]}
   :group {:read [(on :group :read "g.identity_id" :type :text)]}
   :access-rule {:read [(on :authorization :read "a.access_rule_id")]}
   :filter {:read [(on :filter :read "f.filter_id")]}
   :deployment {:read [(on :deployment :read "dp.deployment_id")]}
   :process-definition
   {:read [(on :process-definition :read "d.model_key" :type :text)]}
   :decision-definition
   {:read [(on :decision-definition :read "d.model_key" :type :text)]}
   :decision-requirements-definition
   {:read [(on :decision-requirements-definition :read "d.model_key" :type :text)]}
   :definition
   {:read (vec (for [[kind resource] [["process" :process-definition]
                                      ["decision" :decision-definition]
                                      ["requirements" :decision-requirements-definition]]]
                 (on resource :read "d.model_key" :type :text
                     :when (str "d.kind = '" kind "'"))))}
   :process-instance
   {:open "r.open"
    :read (instance-rows "r.run_id" "r.definition_id" :definition :read-instance)
    :history (history "r.definition_id" :definition)}
   :execution
   {:open "s.open"
    :read (instance-rows "s.run_id" "s.definition_id" :definition :read-instance)
    :history (history "s.definition_id" :definition)}
   :variable-instance
   {:open "v.open"
    ;; Camunda checks the task too, so a "*" task read grant shows every variable
    :read (conj (instance-rows "v.run_id" "v.run_id" :run :read-instance)
                (on :task :read "v.task_id"))
    :history (history "v.run_id" :run)}
   :history-process-instance {:read (history "r.definition_id" :definition)}
   :history-activity-instance {:read (history "s.definition_id" :definition)}
   :history-task {:read (history "t.definition_id" :definition)}
   :history-variable-instance {:read (history "v.run_id" :run)}
   :history-incident {:read (history "i.definition_id" :definition)}
   :history-decision-instance
   {:read [(on :decision-definition :read-history "dc.definition_id" :via :definition)]}
   :event-subscription subscriptions
   :message-subscription subscriptions
   :signal-subscription subscriptions
   :task
   {:open "t.open"
    :read [(on :task :read "t.task_id")
           (on :process-definition :read-task "t.definition_id" :via :definition)]
    :history (history "t.definition_id" :definition)}
   :incident
   {:open "i.open"
    :read (instance-rows "i.run_id" "i.definition_id" :definition :read-instance)
    :history (history "i.definition_id" :definition)}
   :batch {:read [(on :batch :read "b.batch_id")]}
   :history-batch {:read [(on :batch :read-history "b.batch_id")]}
   :job {:read (instance-rows "j.run_id" "j.definition_id" :definition :read-instance)}
   :job-definition {:read [(on :process-definition :read "d.model_key" :type :text)]}
   :external-task {:read (instance-rows "j.run_id" "j.definition_id" :definition :read-instance)}
   :decision
   {:read [(on :decision-definition :read-history "dc.definition_id" :via :definition)]}
   ;; Camunda does not check comments; we require sight of the task or run
   :note
   {:read [(on :task :read "n.task_id" :required true)
           (on :process-definition :read-task "n.task_id" :via :task :required true)
           (on :process-instance :read "n.run_id" :required true)
           (on :process-definition :read-instance "n.run_id" :via :run :required true)]}})
