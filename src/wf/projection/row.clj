;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.projection.row
  "Pure mapping from events to projection operations. An operation is [statement-name params]
   for a statement of resources/sql/*/projection.sql, or [:upsert-variable p] / [:delete-history p]
   / [:fn f] for the few that need more than one statement (see wf.projection.sql/exec!).
   Instants stay instants here; the executor converts. Mapping depends only on the event and the
   context {:run-id :root-id :definition-id :period :stream-kind}, never on current table contents,
   so incremental projection and rebuild agree."
  (:require [charred.api :as c]
            [clojure.walk :as walk]
            [wf.codec :as codec]
            [wf.job-definition :as jobdef])
  (:import (java.time Instant LocalDate ZoneOffset)
           (java.util Base64 UUID)))

(defmulti project-event
  "Operations for one event. Extension point: add a method per event type of a table that is not
   projected yet (see wf.projection/unprojected). Default: no operations."
  (fn [_ctx event] (:type event)))

(defmethod project-event :default [_ _] [])

(defn derived-id
  "Deterministic UUID for derived rows whose id is not in the log."
  ^UUID [& parts]
  (UUID/nameUUIDFromBytes (.getBytes ^String (apply str (interpose "|" parts)) "UTF-8")))

(defn month-start
  "First day of the month (UTC) of an instant."
  ^LocalDate [^Instant at]
  (.withDayOfMonth (LocalDate/ofInstant at ZoneOffset/UTC) 1))

(def ^:dynamic *step-type*
  "(fn [definition-id process-step-id]) giving Camunda's activity type, or nil. The log does not
   carry it; wf.service may bind or set this from the deployed model. Refined by wait events."
  (fn [_ _] nil))

(defn- sorted-deep
  [x]
  (walk/postwalk (fn [v] (if (map? v) (into (sorted-map-by #(compare (str %1) (str %2))) v) v)) x))

(defn canonical-json
  "JSON text with sorted keys, so equal data gives equal text."
  [x]
  (when (some? x) (c/write-json-str (sorted-deep x))))

(defn- b64
  ^String [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))

(defn value-columns
  "Typed value => {:type :text-value :num-value :file-id :meta}; meta is JSON text or nil."
  [{:keys [type value] :as v}]
  (let [t (name type)
        m (fn [x] (canonical-json (not-empty (into {} (remove (comp nil? val)) x))))]
    (merge {:type t :text-value nil :num-value nil :file-id nil :meta nil}
           (case type
             :null {}
             :boolean {:num-value (if value 1M 0M)}
             (:short :integer :long :double) {:num-value (bigdec value)}
             :string {:text-value value}
             :date {:num-value (bigdec (.toEpochMilli ^Instant value))}
             :bytes {:text-value (b64 value)}
             :file {:file-id (:ref v)
                    :meta (m (select-keys v [:filename :mime :size :sha256 :encoding]))}
             :json {:text-value (or (:raw v) (canonical-json value))}
             :xml {:text-value (or (:raw v) value)}
             :object {:text-value (:raw v)
                      :meta (m {:format (:format v) :class (:class v)})}))))

(defn run-status
  "Camunda's run states for the engine's end statuses."
  [status]
  (case status
    :completed "completed"
    :canceled "terminated-externally"
    :failed "terminated-internally"))

(defn state->json
  "Text for runs.state: nil once the run has ended."
  [state]
  (when (and state (#{:active :suspended} (:run/status state)))
    (canonical-json (c/read-json (codec/encode-state state :json)))))

(defn- step-ctx
  [ctx]
  (select-keys ctx [:run-id :root-id :definition-id :period]))

(defn next-ctx
  "Context after an event."
  [ctx {:keys [type data]}]
  (case type
    :run/migrated (assoc ctx :definition-id (:to-definition-id data))
    :run/imported (assoc ctx :held true)
    :run/import-activated (assoc ctx :held false)
    ctx))

;; a held run (D11.3) has held jobs; rows made after the marker inherit the flag from the context
(defmethod project-event :run/imported [ctx _]
  [[:set-run-held {:run-id (:run-id ctx) :held true}]
   [:set-run-jobs-held {:run-id (:run-id ctx) :held true}]])

(defmethod project-event :run/import-activated [ctx _]
  [[:set-run-held {:run-id (:run-id ctx) :held false}]
   [:set-run-jobs-held {:run-id (:run-id ctx) :held false}]])

;;; run

(defmethod project-event :run/started [ctx {:keys [data at actor seq] :as e}]
  (let [run-id (or (:run-id ctx) (:stream/id e))] ; an imported history stream is not the run's
    (cond-> [[:insert-run {:run-id run-id :period (:period ctx) :root-id (:root-id data)
                           :parent-id (get-in data [:parent :run-id])
                           :definition-id (:definition-id data)
                           :business-key (:business-key data)
                           :restarted-from (:restarted-from data)
                           :started-at at :started-by actor :seq seq}]]
      (:parent data) (conj [:link-call-step {:step-id (get-in data [:parent :step-id])
                                             :called-run-id run-id}]))))

(defmethod project-event :run/ended [ctx {:keys [data at]}]
  (let [p {:run-id (:run-id ctx) :period (:period ctx) :ended-at at}
        reason (or (:reason data) "deleted")
        incident (if (= :completed (:status data)) "resolved" "deleted")]
    [[:close-run (assoc p :status (run-status (:status data)) :end-reason (:reason data))]
     [:close-run-steps p]
     [:close-run-variables p]
     [:close-run-participants p]
     [:close-run-tasks (assoc p :end-reason reason)]
     [:close-run-incidents (assoc p :status incident)]
     [:delete-run-jobs p]
     [:delete-run-subscriptions p]]))

(defmethod project-event :run/suspension-set [ctx {:keys [data]}]
  [[:set-run-status {:run-id (:run-id ctx) :status (if (:suspended data) "suspended" "active")}]
   [:set-run-jobs-suspended {:run-id (:run-id ctx) :suspended (boolean (:suspended data))}]])

(declare end-step)

(defmethod project-event :run/migrated [ctx {:keys [data at seq]}]
  (let [to (:to-definition-id data)
        run (:run-id ctx)
        ctx' (assoc ctx :definition-id to)]
    (-> [[:set-run-definition {:run-id run :definition-id to}]]
        (into (for [{:keys [step-id process-step scope]} (:added data)]
                [:insert-step (assoc (step-ctx ctx') :step-id step-id :process-step process-step
                                     :parent-id (when (not= scope run) scope)
                                     :step-type (or (*step-type* to process-step) "activity")
                                     :started-at at :seq seq)]))
        (into (for [{:keys [step-id process-step scope]} (:tokens data)]
                [:migrate-step {:step-id step-id :definition-id to :process-step process-step
                                :move? (some? scope)
                                :parent-id (when (and scope (not= scope run)) scope)}]))
        (into (mapcat (fn [id] (end-step ctx' {:data {:step-id id} :at at}
                                         "cancelled" "deleted" nil "deleted"))
                      (:removed data)))
        (into (mapcat (fn [id] [[:delete-step-jobs {:step-id id}]
                                [:delete-step-subscriptions {:step-id id}]])
                      (:retrigger data))))))

(defmethod project-event :history/removal-time-set [ctx {:keys [data] :as e}]
  (let [at (:removal-time data)]
    (cond
      (:decision-id data) [[:set-decision-removal {:decision-id (:decision-id data) :removal-at at}]]
      (= :batch (:stream-kind ctx)) [[:set-batch-removal {:batch-id (:stream/id e) :removal-at at}]]
      :else [[:set-tree-removal {:run-id (or (:run-id ctx) (:stream/id e)) :period (:period ctx)
                                 :removal-at at}]])))

;;; steps

(defmethod project-event :step/started [ctx {:keys [data at seq]}]
  (let [{:keys [step-id process-step scope]} data]
    [[:insert-step (assoc (step-ctx ctx)
                          :step-id step-id :process-step process-step
                          :parent-id (when (not= scope (:run-id ctx)) scope)
                          :step-type (or (*step-type* (:definition-id ctx) process-step) "activity")
                          :started-at at :seq seq)]
     [:set-run-start-step {:run-id (:run-id ctx) :period (:period ctx) :process-step process-step}]]))

(defn- end-step
  [_ctx {:keys [data at]} status task-status task-reason incident-status]
  (let [id (:step-id data)]
    [[:close-step {:step-id id :status status :ended-at at}]
     [:close-step-task-variables {:step-id id}]
     [:close-scope-variables {:scope-id id}]
     [:close-step-participants {:step-id id :ended-at at}]
     [:close-step-task {:step-id id :status task-status :ended-at at :end-reason task-reason}]
     [:close-step-incidents {:step-id id :status incident-status :ended-at at}]
     [:delete-step-jobs {:step-id id}]
     [:delete-step-subscriptions {:step-id id}]]))

(defmethod project-event :step/completed [ctx e]
  (end-step ctx e "completed" "completed" nil "resolved"))

(defmethod project-event :step/cancelled [ctx {:keys [data] :as e}]
  ;; Camunda reports a task cancelled by a modification as plain deleted
  (end-step ctx e "cancelled" "deleted" (some-> (:reason data) (#(when-not (= :modified %) (name %)))) "deleted"))

;;; variables

(def ^:private no-run {:run-id nil :root-id nil :definition-id nil})

(defmethod project-event :variable/set [ctx {:keys [data at seq] :as e}]
  (let [{:keys [name scope value]} data
        cols (value-columns value)
        step-id (or (:step-id data)
                    (when (and (:run-id ctx) (not= scope (:run-id ctx))) scope))]
    [[:upsert-variable
      (merge no-run
             (step-ctx ctx)
             (select-keys cols [:type :text-value :num-value :file-id :meta])
             {:variable-id (or (:variable-id data) (derived-id "variable" (:stream/id e) scope name seq))
              :scope-id scope :step-id step-id :task-id (:task-id data) :name name :created-at at})]]))

(defmethod project-event :variable/removed [_ {:keys [data]}]
  [[:remove-variable {:scope-id (:scope data) :name (:name data)}]])

;;; tasks

(defmethod project-event :task/created [ctx {:keys [data at actor seq] :as e}]
  (let [{:keys [task-id step-id process-step name assignee due priority follow-up description
                form-key candidate-users candidate-groups]} data
        cand (fn [k id] [:insert-participant
                         (assoc (select-keys ctx [:period])
                                :participant-id (derived-id "candidate" (:stream/id e) seq k id)
                                :task-id task-id :role "candidate"
                                :user-id (when (= k :user) id)
                                :group-id (when (= k :group) id)
                                :added-at at :added-by actor)])]
    (into [[:insert-task (merge no-run
                                (step-ctx ctx)
                                {:task-id task-id :step-id step-id :process-step process-step
                                 :client-id (:client-id data) :parent-id (:parent-id data)
                                 :name name :assignee assignee :owner (:owner data)
                                 :delegation (:delegation data) :priority (or priority 50)
                                 :description description :form-key form-key
                                 :due-at due :follow-up-at follow-up :created-at at})]
           (when step-id [:set-step-task {:step-id step-id :task-id task-id}])]
          (concat (map #(cand :user %) candidate-users)
                  (map #(cand :group %) candidate-groups)))))

(defmethod project-event :task/assigned [_ctx {:keys [data at actor seq] :as e}]
  (let [{:keys [task-id assignee action]} data
        p {:participant-id (derived-id "assignee" (:stream/id e) seq) :task-id task-id
           :assignee assignee :at at :by actor}]
    [(if assignee [:insert-former-assignee-if-changed p] [:insert-former-assignee p])
     [(if (= :delegate action) :set-task-delegate :set-task-assignee) p]]))

(defmethod project-event :task/updated [_ {:keys [data at actor seq] :as e}]
  (let [{:keys [task-id name description owner delegation priority due follow-up]} data
        p {:participant-id (derived-id "owner" (:stream/id e) seq) :task-id task-id :name name
           :description description :owner owner :delegation delegation :priority priority
           :due-at due :follow-up-at follow-up :at at :by actor}]
    [[:insert-former-owner p]
     [:set-task-fields p]
     (when (contains? data :parent-id)
       [:set-task-parent {:task-id task-id :parent-id (:parent-id data)}])]))

(defmethod project-event :task/ended [_ {:keys [data at]}]
  (let [p {:task-id (:task-id data) :status (name (:status data)) :ended-at at}]
    [[:close-task p]
     [:close-task-participants p]
     [:close-scope-variables {:scope-id (:task-id data)}]]))

(defmethod project-event :task/identity-added [ctx {:keys [data at actor seq] :as e}]
  [[:insert-participant {:period (:period ctx)
                         :participant-id (derived-id "link" (:stream/id e) seq)
                         :task-id (:task-id data) :role (:role data) :user-id (:user-id data)
                         :group-id (:group-id data) :added-at at :added-by actor}]
   [:touch-task {:task-id (:task-id data) :at at}]])

(defmethod project-event :task/identity-removed [_ {:keys [data at actor]}]
  [[(if (:user-id data) :remove-user-participant :remove-group-participant)
    {:task-id (:task-id data) :role (:role data) :user-id (:user-id data)
     :group-id (:group-id data) :at at :by actor}]
   [:touch-task {:task-id (:task-id data) :at at}]])

;;; comments and attachments

(defmethod project-event :note/added [ctx {:keys [data at actor]}]
  [[:insert-note {:period (:period ctx) :note-id (:note-id data) :kind (name (:kind data))
                  :run-id (:process-instance-id data) :root-id (:root-id ctx)
                  :task-id (:task-id data) :author actor :name (:name data) :type (:type data)
                  :text (:text data) :url (:url data) :file-id (:file-id data) :created-at at}]
   [:touch-task {:task-id (:task-id data) :at at}]])

(defmethod project-event :note/changed [_ {:keys [data at]}]
  [[:set-note-text {:note-id (:note-id data) :text (:text data) :at at}]
   [:touch-note-task {:note-id (:note-id data) :at at}]])

;; Camunda marks the task updated by any change to its notes
(defmethod project-event :note/removed [_ {:keys [data at]}]
  [[:touch-note-task {:note-id (:note-id data) :at at}]
   [:delete-note {:note-id (:note-id data)}]])

;;; jobs, subscriptions, incidents

(def ^:private job-kinds {:timer "timer" :async "async" :external-task "external"})

(defn- definition-of
  "Events of a definition stream (start timers) name no run; the stream is the definition."
  [ctx e]
  (case (:stream/kind e)
    :definition (assoc (step-ctx ctx) :run-id nil :root-id nil :definition-id (:stream/id e))
    :batch (assoc (step-ctx ctx) :run-id nil :root-id nil :definition-id nil)
    (step-ctx ctx)))

(defmethod project-event :job/created [ctx {:keys [data at] :as e}]
  (let [{:keys [job-id step-id process-step kind due topic retries priority exclusive phase]} data
        d (definition-of ctx e)]
    (cond-> [[:insert-job (assoc d :job-id job-id :step-id step-id
                                 :job-definition-id
                                 (when-let [v (and process-step (jobdef/variant kind phase (:listener data)))]
                                   (jobdef/id (:definition-id d) process-step v))
                                 :suspended (boolean (:suspended data))
                                 :held (boolean (:held ctx))
                                 :process-step process-step :kind (job-kinds kind) :topic topic
                                 :priority (or priority 0) :retries retries
                                 :exclusive (boolean exclusive) :due-at due :created-at at)]]
      ;; the event was received; only its async-after continuation is left
      (= :after phase) (conj [:delete-step-subscriptions {:step-id step-id}])
      (and (= :async kind) (= :before phase)) (conj [:hold-step {:step-id step-id}])
      ;; an asyncAfter user task is done once completed, though its step is not
      (= :after phase) (into [[:finish-step-row {:step-id step-id :ended-at at}]
                              [:close-step-task-variables {:step-id step-id}]
                              [:close-step-participants {:step-id step-id :ended-at at}]
                              [:close-step-task {:step-id step-id :status "completed" :ended-at at
                                                 :end-reason nil}]])
      (= :external-task kind)
      (conj [:set-step-type {:step-id step-id :step-type (:activity-type data "serviceTask")}])
      (and (nil? step-id) (:repeat data))
      (conj [:set-job-payload {:job-id job-id :payload (canonical-json {"repeat" (:repeat data)})}]))))

(defmethod project-event :job/failed [_ {:keys [data]}]
  [[:fail-job {:job-id (:job-id data) :retries (:retries data) :message (:message data)
               :due-at (:retry-at data)}]])

(defmethod project-event :job/updated [_ {:keys [data]}]
  [[:update-job {:job-id (:job-id data) :retries (:retries data) :due-at (:due data)
                 :priority (:priority data) :suspended (:suspended data)}]])

(defmethod project-event :job/completed [_ {:keys [data at]}]
  [[:release-step {:job-id (:job-id data) :started-at at}]
   [:delete-job {:job-id (:job-id data)}]])

(defmethod project-event :job-definition/updated [_ {:keys [data]}]
  (let [{:keys [job-definition-id include-jobs]} data
        p {:job-definition-id job-definition-id}]
    [(when (contains? data :suspended)
       [:set-job-definition-suspended (assoc p :suspended (:suspended data))])
     (when (and include-jobs (contains? data :suspended))
       [:set-start-jobs-suspended-by-job-definition (assoc p :suspended (:suspended data))])
     (when (contains? data :priority)
       [:set-job-definition-priority (assoc p :priority (:priority data))])
     (when (:priority data)
       [:set-start-jobs-priority (assoc p :priority (:priority data))])]))

(defmethod project-event :incident/annotated [_ {:keys [data]}]
  [[:set-incident-annotation data]])

(def ^:private subscription-kinds {:message "message" :signal "signal" :conditional "condition"})

(defmethod project-event :subscription/opened [ctx {:keys [data at]}]
  (if-let [k (subscription-kinds (:kind data))]
    [[:insert-subscription (assoc (step-ctx ctx) :subscription-id (:subscription-id data)
                                  :kind k :name (:name data) :step-id (:step-id data)
                                  :created-at at)]]
    []))

(defmethod project-event :compensation/subscribed [ctx {:keys [data at]}]
  [[:insert-compensation-subscription
    (assoc (step-ctx ctx) :subscription-id (:subscription-id data)
           :process-step-id (:process-step data) :created-at at)]])

(defmethod project-event :compensation/removed [_ {:keys [data]}]
  [[:delete-subscription {:subscription-id (:subscription-id data)}]])

(def ^:private incident-types
  {:failed-job "failedJob" :failed-external-task "failedExternalTask"
   :unhandled-error "unhandledError" :expression "expression"})

(defmethod project-event :incident/raised [ctx {:keys [data at] :as e}]
  (let [{:keys [incident-id step-id process-step kind message job-id incident-type configuration]} data]
    [[:insert-incident (assoc (definition-of ctx e) :incident-id incident-id :step-id step-id
                              :process-step process-step
                              :job-id job-id :type (if (= :custom kind) incident-type (incident-types kind))
                              :configuration (if (= :custom kind) configuration (some-> job-id str))
                              :message message
                              :created-at at)]]))

(defmethod project-event :incident/resolved [_ {:keys [data at]}]
  [[:resolve-incident {:incident-id (:incident-id data) :ended-at at
                       :status (name (or (:reason data) :resolved))}]])

;;; batches (stream id is the batch id)

(def ^:private batch-retries 3)

(defn- batch-job-definition
  [batch-id role]
  (jobdef/id batch-id "batch" role))

(defn- batch-job
  "Operations adding a batch job of `role` (seed, execute, monitor)."
  [batch-id job-id role {:keys [items due at]}]
  [[:insert-batch-job {:job-id job-id :batch-id batch-id :retries batch-retries :due-at due
                       :suspended false :created-at at
                       :job-definition-id (batch-job-definition batch-id (if (= "execute" role) "batch" role))}]
   [:set-job-payload {:job-id job-id
                      :payload (canonical-json (cond-> {"role" role} items (assoc "items" items)))}]])

(defmethod project-event :batch/created [ctx {:keys [data at actor] :as e}]
  (let [batch-id (:stream/id e)
        {:keys [type config total-jobs jobs-per-seed items-per-job seed-job-id]} data]
    (into [[:insert-batch {:batch-id batch-id :period (:period ctx) :type type :total-jobs total-jobs
                           :jobs-per-seed jobs-per-seed :items-per-job items-per-job :config config
                           :started-by actor :started-at at}]
           [:insert-batch-job-definition {:job-definition-id (batch-job-definition batch-id "seed")
                                          :batch-id batch-id :type "batch-seed-job"}]
           [:insert-batch-job-definition {:job-definition-id (batch-job-definition batch-id "monitor")
                                          :batch-id batch-id :type "batch-monitor-job"}]
           [:insert-batch-job-definition {:job-definition-id (batch-job-definition batch-id "batch")
                                          :batch-id batch-id :type type}]]
          (batch-job batch-id seed-job-id "seed" {:at at}))))

(defmethod project-event :batch/seeded [_ {:keys [data at] :as e}]
  (let [batch-id (:stream/id e)
        {:keys [seed-job-id created-jobs jobs monitor-job-id]} data]
    (-> [[:set-batch-created-jobs {:batch-id batch-id :created-jobs created-jobs}]]
        (into (mapcat (fn [{:keys [job-id items]}]
                        (batch-job batch-id job-id "execute" {:items items :at at}))
                      jobs))
        (into (if monitor-job-id
                (cons [:delete-job {:job-id seed-job-id}]
                      (batch-job batch-id monitor-job-id "monitor" {:at at}))
                [])))))

(defmethod project-event :batch/executed [_ {:keys [data at] :as e}]
  [[:start-batch-execution {:batch-id (:stream/id e) :at at}]
   [:delete-job {:job-id (:job-id data)}]])

(defmethod project-event :batch/monitored [_ {:keys [data at] :as e}]
  (into [[:delete-job {:job-id (:job-id data)}]]
        (batch-job (:stream/id e) (:next-job-id data) "monitor" {:due (:due data) :at at})))

(defn- batch-teardown
  [batch-id]
  [[:delete-batch-incidents {:batch-id batch-id}]
   [:delete-batch-jobs {:batch-id batch-id}]
   [:delete-batch-job-definitions {:batch-id batch-id}]])

(defmethod project-event :batch/ended [_ {:keys [at] :as e}]
  (into [[:end-batch {:batch-id (:stream/id e) :ended-at at}]] (batch-teardown (:stream/id e))))

(defmethod project-event :batch/suspension-set [_ {:keys [data] :as e}]
  (let [p {:batch-id (:stream/id e) :suspended (:suspended data)}]
    [[:set-batch-suspended p] [:set-batch-jobs-suspended p] [:set-batch-job-definitions-suspended p]]))

(defmethod project-event :batch/deleted [_ {:keys [data at] :as e}]
  (let [batch-id (:stream/id e)]
    (into (batch-teardown batch-id)
          (if (:cascade data)
            [[:delete-batch-row {:batch-id batch-id}]]
            [[:end-batch {:batch-id batch-id :ended-at at}]]))))

;;; decisions

(defmethod project-event :decision/evaluated [ctx {:keys [data at actor seq subject-id] :as e}]
  (let [run? (some? (:run-id ctx))]
    [[:insert-decision {:period (:period ctx)
                        :decision-id (or subject-id (derived-id "decision" (:stream/id e) seq))
                        :run-id (:run-id ctx) :root-id (:root-id ctx)
                        :definition-id (:definition-id data)
                        :parent-id (:parent-id data) :step-id (:step-id data)
                        :process-step-id (:process-step data)
                        :stream-id (:stream/id e) :seq seq
                        :user-id (when-not run? actor) :evaluated-at at
                        :removal-at (:removal-time data)}]]))

;;; deployments and definitions

(defmethod project-event :deployment/created [_ {:keys [data at] :as e}]
  [[:upsert-deployment {:deployment-id (:stream/id e) :name (:name data) :source (:source data)
                        :created-at at}]])

(defmethod project-event :deployment/deleted [_ e]
  [[:delete-deployment {:deployment-id (:stream/id e)}]])

(defmethod project-event :definition/created [_ {:keys [data] :as e}]
  (into [[:upsert-definition
          {:definition-id (:stream/id e) :kind (name (:kind data)) :model-key (:key data)
           :version (:version data) :version-tag (:version-tag data) :name (:name data)
           :category (:category data) :deployment-id (:deployment-id data) :file-id (:file-id data)
           :parent-id (:parent-id data) :suspended (boolean (:suspended data))
           :startable (get data :startable true) :time-to-live (:time-to-live data)}]]
        (map (fn [{:keys [process-step variant type configuration]}]
               [:insert-job-definition
                {:job-definition-id (jobdef/id (:stream/id e) process-step variant)
                 :definition-id (:stream/id e) :process-step process-step :type type
                 :configuration configuration :suspended (boolean (:suspended data))}]))
        (:jobs data)))

(defmethod project-event :definition/hidden [_ e]
  [[:hide-definition {:definition-id (:stream/id e)}]])

(defmethod project-event :definition/time-to-live-set [_ {:keys [data] :as e}]
  [[:set-definition-time-to-live {:definition-id (:stream/id e)
                                  :time-to-live (:time-to-live data)}]])

(defmethod project-event :definition/suspension-set [_ {:keys [data] :as e}]
  (let [p {:definition-id (:stream/id e) :suspended (boolean (:suspended data))}]
    [[:set-definition-suspended p]
     [:set-definition-job-definitions-suspended p]
     [:set-start-jobs-suspended p]]))

(defmethod project-event :definition/subscribed [_ {:keys [data at] :as e}]
  (vec (for [{:keys [subscription-id element-id kind] :as s} (:subscriptions data)]
         [:insert-start-subscription {:subscription-id subscription-id :kind (subscription-kinds kind)
                                      :name (:name s) :definition-id (:stream/id e)
                                      :process-step-id element-id :created-at at}])))

(defmethod project-event :definition/unsubscribed [_ {:keys [at] :as e}]
  [[:delete-start-subscriptions {:definition-id (:stream/id e)}]
   [:close-start-incidents {:definition-id (:stream/id e) :ended-at at}]
   [:delete-start-jobs {:definition-id (:stream/id e)}]])

;;; identity and access

(defn- identity-row
  [{:keys [stream/id seq]} kind identity-id]
  {:kind kind :identity-id identity-id :stream-id id :revision seq
   :name nil :type nil :first-name nil :last-name nil :email nil})

(defn- user-row
  [{:keys [data] :as e}]
  [[:upsert-identity (merge (identity-row e "user" (:user-id data))
                            (select-keys data [:first-name :last-name :email]))]])

(defmethod project-event :identity/user-created [_ e] (user-row e))
(defmethod project-event :identity/user-updated [_ e] (user-row e))

(defn- group-row
  [{:keys [data] :as e}]
  [[:upsert-identity (assoc (identity-row e "group" (:group-id data))
                            :name (:name data) :type (:group-type data))]])

(defmethod project-event :identity/group-created [_ e] (group-row e))
(defmethod project-event :identity/group-updated [_ e] (group-row e))

(defmethod project-event :identity/password-changed [_ {:keys [data seq]}]
  [[:set-identity-revision {:kind "user" :identity-id (:user-id data) :revision seq}]])

(defmethod project-event :identity/user-deleted [_ {:keys [data]}]
  [[:delete-identity {:kind "user" :identity-id (:user-id data)}]])

(defmethod project-event :identity/group-deleted [_ {:keys [data]}]
  [[:delete-identity {:kind "group" :identity-id (:group-id data)}]])

(defmethod project-event :identity/membership-added [_ {:keys [data]}]
  (let [m (select-keys data [:user-id :group-id])]
    [[:delete-membership m] [:insert-membership m]]))

(defmethod project-event :identity/membership-removed [_ {:keys [data]}]
  [[:delete-membership (select-keys data [:user-id :group-id])]])

(defn- rule-row
  [{:keys [data stream/id]}]
  [[:upsert-rule {:access-rule-id id :effect (name (:effect data))
                  :user-id (:user-id data) :group-id (:group-id data)
                  :resource-type (:resource-type data) :resource-id (:resource-id data)
                  :resource-uuid (parse-uuid (:resource-id data))
                  :permissions (into-array String (:permissions data))}]])

(defmethod project-event :access-rule/created [_ e] (rule-row e))
(defmethod project-event :access-rule/updated [_ e] (rule-row e))

(defmethod project-event :access-rule/deleted [_ {:keys [stream/id]}]
  [[:delete-rule {:access-rule-id id}]])

(defn- filter-row
  [{:keys [data stream/id]}]
  [[:upsert-filter {:filter-id id :resource-type (:resource-type data) :name (:name data)
                    :owner (:owner data) :query (:query data) :properties (:properties data)}]])

(defmethod project-event :filter/created [_ e] (filter-row e))
(defmethod project-event :filter/updated [_ e] (filter-row e))

(defmethod project-event :filter/deleted [_ {:keys [stream/id]}]
  [[:delete-filter {:filter-id id}]])

;;; deletion

(defmethod project-event :history/deleted [_ {:keys [data]}]
  [[:delete-history {:target-stream-id (:target-stream-id data) :seqs (:seqs data)}]])

;; Event types with no derived row of their own: :flow/taken (no column records it),
;; :run/modified (its effects arrive as step events), :run/import-withdrawn (the run then ends and
;; its history is deleted), :operation/annotated (user operation log is a query on
;; events), :stream/purged (tombstone; rows went with the earlier :history/deleted).
