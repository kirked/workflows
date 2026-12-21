;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.engine.evolve
  "Total fold step over events; no decisions. Works on stored (headed) and decided events alike.

   Conventions shared with wf.engine.decide:
   - :step/started creates a token (waiting :none); a scope is created lazily when a token names
     a scope that does not exist yet, as a child of that step's own scope.
   - :flow/taken whose :to-step is an already existing token is an arrival at a join: the source
     step is recorded in :joins. For ordinary flows the target is started after the flow event.
   - completing or cancelling a step removes its token, scope and join.
   - compensation subscriptions are explicit: they outlive the step that made them.
   - other subscriptions and jobs have no closing event of their own: they close with the :step/completed
     or :step/cancelled of their step-id (and :job/completed when a job is consumed).
   - an incident of a job is remembered on the token waiting for that job.
   - :variable/set with a scope id that is a live token but no scope yet (input mappings) creates
     that scope, as for a child step.")

(defmulti ^:private apply-event (fn [_ e] (:type e)))

(defmethod apply-event :default [state _] state)

(defmethod apply-event :run/started [state {:keys [data]}]
  (-> (or state
          {:run/id (:root-id data) :run/status :active :scopes {(:root-id data) {:parent nil}}
           :tokens {} :joins {} :compensations []})
      (assoc :definition/id (:definition-id data) :run/status :active)
      (cond-> (:business-key data) (assoc :run/business-key (:business-key data))
              (:parent data) (assoc :run/parent (:parent data)))))

(defmethod apply-event :run/ended [state {:keys [data]}]
  (assoc state :run/status (:status data)))

(defmethod apply-event :run/suspension-set [state {{:keys [suspended]} :data}]
  (cond-> state
    (#{:active :suspended} (:run/status state)) (assoc :run/status (if suspended :suspended :active))))

(defn- ensure-scope
  [state sc]
  (if (contains? (:scopes state) sc)
    state
    (let [t (get-in state [:tokens sc])]
      (assoc-in state [:scopes sc]
                (cond-> {:parent (:scope t)}
                  (:process-step t) (assoc :process-step (:process-step t)))))))

(defmethod apply-event :step/started
  [state {{:keys [step-id process-step scope thrown-by records]} :data}]
  (-> state
      (ensure-scope scope)
      (assoc-in [:tokens step-id] (cond-> {:process-step process-step :scope scope :waiting {:kind :none}}
                                    thrown-by (assoc :thrown-by thrown-by)
                                    records (assoc :records records)))))

(defmethod apply-event :compensation/subscribed
  [state {{:keys [subscription-id scope-id activity process-step holder]} :data}]
  (update state :compensations (fnil conj [])
          (cond-> {:id subscription-id :scope scope-id :activity activity :process-step process-step}
            holder (assoc :holder holder))))

(defmethod apply-event :compensation/removed [state {{:keys [subscription-id]} :data}]
  (update state :compensations (fn [cs] (filterv #(not= subscription-id (:id %)) cs))))

(defn- remove-step
  [state id]
  (-> state
      (update :tokens dissoc id)
      (update :scopes dissoc id)
      (update :joins dissoc id)))

(defmethod apply-event :step/completed [state {{:keys [step-id]} :data}]
  (remove-step state step-id))

(defmethod apply-event :step/cancelled [state {{:keys [step-id]} :data}]
  (remove-step state step-id))

;; scopes keep their id across a migration; only their element and parent change
(defmethod apply-event :run/migrated
  [state {{:keys [to-definition-id mapping tokens added removed]} :data}]
  (let [rn (fn [ps] (get mapping ps ps))
        state (reduce (fn [st {:keys [step-id process-step scope]}]
                        (-> st
                            (ensure-scope scope)
                            (assoc-in [:tokens step-id] {:process-step process-step :scope scope
                                                         :waiting {:kind :none}})))
                      state added)
        state (reduce (fn [st {:keys [step-id process-step scope]}]
                        (if-not (get-in st [:tokens step-id])
                          st
                          (let [st (cond-> st scope (ensure-scope scope))]
                            (cond-> (assoc-in st [:tokens step-id :process-step] process-step)
                              scope (assoc-in [:tokens step-id :scope] scope)
                              (and scope (contains? (:scopes st) step-id))
                              (assoc-in [:scopes step-id :parent] scope)
                              (contains? (:scopes st) step-id)
                              (assoc-in [:scopes step-id :process-step] process-step)))))
                      state tokens)
        state (reduce remove-step state removed)]
    (-> state
        (assoc :definition/id to-definition-id)
        (update :joins (fn [js] (into {} (map (fn [[id j]]
                                                [id (assoc j :process-step (rn (:process-step j))
                                                           :scope (or (get-in state [:tokens id :scope])
                                                                      (:scope j)))]))
                                      js)))
        (update :compensations (fn [cs] (mapv #(-> % (update :process-step rn) (update :activity rn)) cs))))))

(defmethod apply-event :flow/taken [state {{:keys [from-step to-step]} :data}]
  (if-let [t (get-in state [:tokens to-step])]
    (update-in state [:joins to-step]
               (fn [j] (-> (or j {:process-step (:process-step t) :scope (:scope t) :arrived []})
                           (update :arrived conj from-step))))
    state))

(defn- wait
  [state step-id w]
  (if (contains? (:tokens state) step-id)
    (assoc-in state [:tokens step-id :waiting] w)
    state))

(def ^:private task-fields
  [:name :description :assignee :owner :delegation :priority :due :follow-up])

(defn- task-data
  [data]
  (into {} (map (fn [[k v]] [k (if (instance? java.time.Instant v) (str v) v)]))
        (select-keys data task-fields)))

(defmethod apply-event :task/created [state {{:keys [step-id task-id] :as data} :data}]
  (wait state step-id {:kind :user-task :task-id task-id
                       :task (merge {:priority 50} (task-data data))}))

(defmethod apply-event :job/created
  [state {{:keys [step-id job-id kind repeat phase flows listener]} :data}]
  (if listener
    ;; a timeout listener's job: the task keeps waiting as before
    (if (contains? (:tokens state) step-id)
      (assoc-in state [:tokens step-id :waiting :timeouts job-id]
                (cond-> {:listener listener} repeat (assoc :repeat repeat)))
      state)
    (wait state step-id (cond-> {:kind kind :job-id job-id}
                          (and (= :timer kind) repeat) (assoc :repeat repeat)
                          phase (assoc :phase phase)
                          flows (assoc :flows flows)))))

(defmethod apply-event :call/started [state {{:keys [step-id called-run-id]} :data}]
  (wait state step-id {:kind :call-activity :run-id called-run-id}))

(defn- waiting-on
  [state k v]
  (some (fn [[id t]] (when (= v (get (:waiting t) k)) id)) (:tokens state)))

(defn- timeout-on
  "[step-id job-id] of the timeout job matching (pred job-id waiting)."
  [state pred]
  (some (fn [[id t]]
          (some (fn [[j w]] (when (pred j w) [id j])) (:timeouts (:waiting t))))
        (:tokens state)))

(defn- assignment
  [state task-id assignee]
  (if-let [id (waiting-on state :task-id task-id)]
    (assoc-in state [:tokens id :waiting :task :assignee] assignee)
    state))

(defmethod apply-event :task/assigned [state {{:keys [task-id assignee action]} :data}]
  (assignment (if-let [id (and (= :delegate action) (waiting-on state :task-id task-id))]
                (update-in state [:tokens id :waiting :task]
                           (fn [t] (assoc t :owner (or (:owner t) (:assignee t)) :delegation "pending")))
                state)
              task-id assignee))

(defmethod apply-event :task/updated [state {{:keys [task-id] :as data} :data}]
  (if-let [id (waiting-on state :task-id task-id)]
    (update-in state [:tokens id :waiting :task] merge (task-data data))
    state))

(defmethod apply-event :job/completed [state {{:keys [job-id]} :data}]
  (if-let [id (waiting-on state :job-id job-id)]
    (wait state id {:kind :none})
    (if-let [[id j] (timeout-on state (fn [j _] (= j job-id)))]
      (update-in state [:tokens id :waiting :timeouts] dissoc j)
      state)))

(defmethod apply-event :incident/raised [state {{:keys [incident-id job-id]} :data}]
  (if-let [id (and job-id (waiting-on state :job-id job-id))]
    (assoc-in state [:tokens id :waiting :incident-id] incident-id)
    (if-let [[id j] (timeout-on state (fn [j _] (= j job-id)))]
      (assoc-in state [:tokens id :waiting :timeouts j :incident-id] incident-id)
      state)))

(defmethod apply-event :incident/resolved [state {{:keys [incident-id]} :data}]
  (if-let [id (waiting-on state :incident-id incident-id)]
    (update-in state [:tokens id :waiting] dissoc :incident-id)
    (if-let [[id j] (timeout-on state (fn [_ w] (= incident-id (:incident-id w))))]
      (update-in state [:tokens id :waiting :timeouts j] dissoc :incident-id)
      state)))

(defmethod apply-event :subscription/opened
  [state {{:keys [step-id subscription-id kind name correlation-key]} :data}]
  (if (#{:message :signal :conditional} kind)
    (wait state step-id (cond-> {:kind kind :subscription-id subscription-id}
                          name (assoc :name name)
                          correlation-key (assoc :correlation-key correlation-key)))
    state))

(defmethod apply-event :variable/set [state {{:keys [scope]} :data}]
  (if (and (not (contains? (:scopes state) scope)) (contains? (:tokens state) scope))
    (ensure-scope state scope)
    state))

(defn evolve-variables
  "Variable store fold over headed events: {scope {name {:value typed :seq n}}}. Separate from
   `evolve` because variables live outside the run state."
  [vs {:keys [type data] sq :seq}]
  (case type
    :variable/set (assoc-in vs [(:scope data) (:name data)] {:value (:value data) :seq sq})
    :variable/removed (let [vs (update vs (:scope data) dissoc (:name data))]
                        (cond-> vs (empty? (get vs (:scope data))) (dissoc (:scope data))))
    vs))

(defn evolve
  "state + event => state. Unknown or state-neutral events (variables, incidents, ...) are no-ops."
  [state event]
  (apply-event state event))
