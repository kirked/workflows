;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.history
  "History deletion (DESIGN 6.7). A deletion is a :history/deleted event on the stream it covers,
   projected as removal of the derived rows (wf.projection); the events stay in :hide mode.

   Config (`service`): :ds :kind, :history-mode (:hide default), :project! :notify! :clock :ids as
   wf.service.definition. `apply-mode!` is the place for what :erase and :purge add: a `removal` job
   in the same transaction, which `wf.service.removal` (the `clean` process) carries out. `redact!`
   is the operator's deletion in a chosen mode, of items that may already be hidden.

   Failures are ex-info with :type
     :history/not-found   :what :run, :variable or :decision, and :id; also a run that has not ended
     :history/mode-unsupported  :mode"
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.history.ttl :as ttl]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.schema.event :as ev]
            [wf.service.definition :as definition]
            [wf.store.events :as events]
            [wf.store.removal :as removal]
            [wf.store.sql :as sql]))

(defn service
  "Service map; see the namespace doc."
  [cfg]
  (merge {:history-mode :hide} (definition/service cfg)))

(defmulti apply-mode!
  "Work a deletion in `mode` needs beyond removing derived rows, inside the deleting transaction;
   `stored` are its :history/deleted events."
  (fn [_svc _tx mode _stored] mode))

(defmethod apply-mode! :hide [_ _ _ _] nil)

(defmethod apply-mode! :erase [svc tx mode stored] (removal/enqueue! svc tx mode stored))

(defmethod apply-mode! :purge [svc tx mode stored] (removal/enqueue! svc tx mode stored))

(defmethod apply-mode! :default [_ _ mode _]
  (throw (ex-info (str "history deletion mode " mode " is not supported") {:type :history/mode-unsupported :mode mode})))

(defn- q
  [{:keys [store]} tx name params]
  (sql/call (:stmts store) name tx params))

(defn- not-found
  [what id]
  (ex-info (str "no such " (clojure.core/name what)) {:type :history/not-found :what what :id id}))

(defn- deleted-event
  [{:keys [history-mode]} stream-id seqs reason]
  (ev/decided :history/deleted (cond-> {:target-stream-id stream-id :seqs (vec seqs)
                                        ;; one event of a stream cannot be purged without breaking its chain
                                        :mode (removal/event-mode history-mode seqs)}
                                 reason (assoc :reason reason))))

(defn- run-deletions
  "The deletions [[stream decided] ...] of a run's history: on its own stream and, when its
   history was imported (D11.5), on that stream too, so that rebuild and erasure cover it."
  [svc run-id period root-id reason]
  (let [hid (id/history-stream-id run-id)]
    (cond-> [[{:kind :run :id run-id :period period :root-id root-id}
              (deleted-event svc run-id [] reason)]]
      (q svc (:ds svc) :history-stream {:period period :stream-id hid})
      (conj [{:kind :run-history :id hid :period period :root-id root-id}
             (deleted-event svc hid [] reason)]))))

(defn- project-by-run!
  "Projects events as the run commands do, a run's events together, so that `runs.seq` follows."
  [svc tx stored]
  (let [runs (group-by #(when (= :run (:stream/kind %)) (:stream/id %)) stored)]
    (doseq [[run-id evs] runs]
      ((:project! svc) tx (cond-> {:events evs}
                            run-id (assoc :run-id run-id :root-id (:root-id (first evs))))))))

(defn- append-in!
  "Appends the events [[stream decided] ...] in one transaction; `after` gets the stored events.
   Without `by-run?` they are projected as one batch."
  [svc actor streams after & [by-run?]]
  (let [r (definition/run-tx
           svc
           (fn [tx]
             (let [now (definition/micros ((:clock svc)))
                   op-id ((:ids svc))
                   ctx {:now now :actor actor :op-id op-id}
                   stored (into [] (mapcat (fn [[stream decided]]
                                             (definition/append! svc tx stream [decided] ctx)))
                                streams)]
               (if by-run?
                 (project-by-run! svc tx stored)
                 ((:project! svc) tx {:events stored}))
               (after tx stored)
               {:op-id op-id :events stored})))]
    (count (:events r))))

(defn- delete-in!
  "Appends the deletions [[stream decided] ...] in one transaction and applies the mode."
  [svc actor streams]
  (append-in! svc actor streams #(apply-mode! svc %1 (:history-mode svc) %2)))

;;; Annotations

(defn annotate-operation!
  "Sets (or with a nil `annotation` clears) the annotation of every entry of the user operation
   `op-id`. Not found when no run holds the operation."
  [svc op-id annotation {:keys [actor]}]
  (authz/check! :operation-log/update {:any "*"})
  (let [rows (q svc (:ds svc) :operation-runs {:op-id op-id})]
    (when (empty? rows) (throw (not-found :operation op-id)))
    (append-in! svc actor
                (for [r rows]
                  [{:kind :run :id (:stream_id r) :period (events/->date (:period r)) :root-id (:root_id r)}
                   (ev/decided :operation/annotated {:target-op-id op-id :annotation annotation})])
                (fn [_ _]))
    nil))

;;; Runs

(defn delete-run!
  "Deletes the history of an ended run. A run that does not exist, has not ended or was deleted is
   not found; the caller needs delete-history on its definition, checked before that."
  [svc run-id {:keys [actor reason]}]
  (let [row (q svc (:ds svc) :get-run {:run-id run-id})]
    (when-not row (throw (not-found :run run-id)))
    (authz/check! :history/delete {:definition-key (:model_key row)})
    (when (:open row) (throw (not-found :run run-id)))
    (delete-in! svc actor
                (run-deletions svc run-id (events/->date (:period row)) (:root_id row) reason))))

;;; Variables

(defn- variable-seqs
  "Seqs of every set and removal of `name` in `scope`, or of every variable when name is nil."
  [{:keys [store]} tx period stream-id {:keys [scope name]}]
  (into [] (comp (filter #(#{:variable/set :variable/removed} (:type %)))
                 (filter #(or (nil? name)
                              (and (= scope (get-in % [:data :scope])) (= name (get-in % [:data :name])))))
                 (map :seq))
        (events/stream-events store tx period stream-id)))

(defn- variable-deletions
  "The deletions [[stream decided] ...] of a variable row's events: on its run's (or task's) own
   stream and on the imported history stream of the run (D11.5), whichever hold them."
  [svc row reason]
  (let [period (events/->date (:period row))
        run-id (:run_id row)
        streams (cond-> [{:kind (if run-id :run :task) :id (or run-id (:task_id row))}]
                  run-id (conj {:kind :run-history :id (id/history-stream-id run-id)}))]
    (for [s streams
          :let [seqs (variable-seqs svc (:ds svc) period (:id s)
                                    {:scope (:scope_id row) :name (:name row)})]
          :when (seq seqs)]
      [(assoc s :period period :root-id (:root_id row))
       (deleted-event svc (:id s) seqs reason)])))

(defn delete-variable!
  "Deletes the history of one variable and its details; its current value is unaffected."
  [svc variable-id {:keys [actor]}]
  (let [row (q svc (:ds svc) :get-variable {:variable-id variable-id})]
    (when-not row (throw (not-found :variable variable-id)))
    (when (:run_id row) (authz/check! :history/delete {:definition-key (:model_key row)}))
    (when-let [ds (seq (variable-deletions svc row nil))]
      (delete-in! svc actor ds))
    nil))

(defn delete-run-variables!
  "Deletes the history of every variable of a run, ended or not."
  [svc run-id {:keys [actor]}]
  (let [row (q svc (:ds svc) :get-run {:run-id run-id})]
    (when-not row (throw (not-found :run run-id)))
    (authz/check! :history/delete {:definition-key (:model_key row)})
    (let [period (events/->date (:period row))
          hid (id/history-stream-id run-id)]
      (when-let [ds (seq (for [[kind sid] [[:run run-id] [:run-history hid]]
                               :let [seqs (variable-seqs svc (:ds svc) period sid {})]
                               :when (seq seqs)]
                           [{:kind kind :id sid :period period :root-id (:root_id row)}
                            (deleted-event svc sid seqs nil)]))]
        (delete-in! svc actor ds))
      nil)))

;;; Decisions

(defn delete-decision!
  "Deletes the history of one decision evaluation."
  [svc decision-id {:keys [actor]}]
  (let [row (q svc (:ds svc) :get-decision {:decision-id decision-id})]
    (when-not row (throw (not-found :decision decision-id)))
    (authz/check! :history/delete-decision {:definition-key (:model_key row)})
    (delete-in! svc actor [[(cond-> {:kind (if (:run_id row) :run :decision) :id (:stream_id row)
                                     :period (events/->date (:period row))}
                              (:root_id row) (assoc :root-id (:root_id row)))
                            (deleted-event svc (:stream_id row) [(:seq row)] nil)]])
    nil))

;;; Removal times

(defn- removal-event
  [at decision-id]
  (ev/decided :history/removal-time-set (cond-> {:removal-time at :strategy :absolute}
                                          decision-id (assoc :decision-id decision-id))))

(defn set-removal-time!
  "Sets the removal time of the ended runs, decisions or batches `items` ([kind id] pairs, kind
   :run, :decision or :batch); `how` is :cleared, :calculated (from the time to live of the
   definition) or an instant. A run with `hierarchical?` sets that of its root. Items that are gone,
   or runs and batches that have not ended, are skipped; returns how many were set."
  [svc items {:keys [actor how hierarchical?]}]
  (let [targets
        (into []
              (keep
               (fn [[kind id]]
                 (case kind
                   :run
                   (let [row (q svc (:ds svc) :get-run {:run-id id})
                         row (if (and row hierarchical? (not= id (:root_id row)))
                               (q svc (:ds svc) :get-run {:run-id (:root_id row)})
                               row)]
                     (when (and row (not (:open row)))
                       [{:kind :run :id (:run_id row) :period (events/->date (:period row))
                         :root-id (:root_id row)}
                        (removal-event (case how
                                         :cleared nil
                                         :calculated (ttl/removal-time (coerce/->instant (:ended_at row))
                                                                       (:time_to_live row))
                                         how)
                                       nil)]))
                   :decision
                   (when-let [row (q svc (:ds svc) :get-decision {:decision-id id})]
                     [(cond-> {:kind (if (:run_id row) :run :decision) :id (:stream_id row)
                               :period (events/->date (:period row))}
                        (:root_id row) (assoc :root-id (:root_id row)))
                      (removal-event (case how
                                       :cleared nil
                                       :calculated (ttl/removal-time (coerce/->instant (:evaluated_at row))
                                                                     (:time_to_live row))
                                       how)
                                     id)])
                   :batch
                   (when-let [row (q svc (:ds svc) :get-batch {:batch-id id})]
                     (when (:ended_at row)
                       [{:kind :batch :id id :period (events/->date (:period row))}
                        (removal-event (when (instance? java.time.Instant how) how) nil)])))))
              items)]
    (when (seq targets) (append-in! svc actor targets (fn [_ _]) true))
    (count targets)))

;;; Redaction (operator)

(defn redact!
  "Deletes in `mode` (:erase or :purge, whatever the configured one) one run, variable or
   decision evaluation, including one that is already hidden; `reason` is required. `target` is
   {:run-id id}, {:variable-id id} or {:decision-id id}. No caller check: the operator command.
   A run that has not ended is refused for a whole-run deletion; for a variable the erasure waits
   until it has ended. Returns the number of events appended."
  [svc target {:keys [mode reason actor]}]
  (when-not (#{:erase :purge} mode)
    (throw (ex-info "redact needs :erase or :purge" {:type :history/mode-unsupported :mode mode})))
  (when (str/blank? reason)
    (throw (ex-info "redact needs a reason" {:type :history/reason-required})))
  (let [svc (assoc svc :history-mode mode)
        run-stream (fn [id head]
                     {:kind (keyword (:stream_kind head)) :id id
                      :period (events/->date (:period head)) :root-id (:root_id head)})]
    (authz/internal
     (cond
       (:run-id target)
       (let [id (:run-id target)
             head (or (q svc (:ds svc) :stream-head {:stream-id id}) (throw (not-found :run id)))]
         (when (:open (q svc (:ds svc) :get-run-any {:run-id id})) (throw (not-found :run id)))
         (delete-in! svc actor [[(run-stream id head) (deleted-event svc id [] reason)]]))

       (:variable-id target)
       (let [row (or (q svc (:ds svc) :get-variable-any {:variable-id (:variable-id target)})
                     (throw (not-found :variable (:variable-id target))))
             ds (variable-deletions svc row reason)]
         (if (seq ds) (delete-in! svc actor ds) 0))

       (:decision-id target)
       (let [row (or (q svc (:ds svc) :get-decision {:decision-id (:decision-id target)})
                     (throw (not-found :decision (:decision-id target))))
             head (q svc (:ds svc) :stream-head {:stream-id (:stream_id row)})]
         (delete-in! svc actor [[(run-stream (:stream_id row) head)
                                 (deleted-event svc (:stream_id row) [(:seq row)] reason)]]))

       :else (throw (ex-info "redact needs :run-id, :variable-id or :decision-id" {:type :history/not-found}))))))

;;; Cleanup (wf.service.cleanup)

(defn delete-expired!
  "Deletes `runs` (rows of :tree-runs) and `decisions` (rows of :due-decisions) in `mode`, in one
   transaction; no caller check."
  [svc {:keys [runs decisions]} mode]
  (authz/internal
   (delete-in! (assoc svc :history-mode mode) nil
               (concat
                (mapcat (fn [r]
                          (run-deletions (assoc svc :history-mode mode) (:run_id r)
                                         (events/->date (:period r)) (:root_id r) "time to live"))
                        runs)
                (for [d decisions]
                  [{:kind :decision :id (:stream_id d) :period (events/->date (:period d))}
                   (deleted-event (assoc svc :history-mode mode) (:stream_id d) [(:seq d)] "time to live")])))))
