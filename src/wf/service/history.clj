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

(defn- q [{:keys [store]} tx name params] (sql/call (:stmts store) name tx params))

(defn- not-found [what id]
  (ex-info (str "no such " (clojure.core/name what)) {:type :history/not-found :what what :id id}))

(defn- deleted-event
  [{:keys [history-mode]} stream-id seqs reason]
  (ev/decided :history/deleted (cond-> {:target-stream-id stream-id :seqs (vec seqs)
                                        ;; one event of a stream cannot be purged without breaking its chain
                                        :mode (removal/event-mode history-mode seqs)}
                                 reason (assoc :reason reason))))

(defn- delete-in!
  "Appends the deletions [[stream decided] ...] in one transaction and applies the mode."
  [svc actor streams]
  (let [r (definition/run-tx
           svc
           (fn [tx]
             (let [now (definition/micros ((:clock svc)))
                   op-id ((:ids svc))
                   ctx {:now now :actor actor :op-id op-id}
                   stored (into [] (mapcat (fn [[stream decided]]
                                             (definition/append! svc tx stream [decided] ctx)))
                                streams)]
               ((:project! svc) tx {:events stored})
               (apply-mode! svc tx (:history-mode svc) stored)
               {:op-id op-id :events stored})))]
    (count (:events r))))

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
                [[{:kind :run :id run-id :period (events/->date (:period row)) :root-id (:root_id row)}
                  (deleted-event svc run-id [] reason)]])))

;;; Variables

(defn- variable-seqs
  "Seqs of every set and removal of `name` in `scope`, or of every variable when name is nil."
  [{:keys [store]} tx period stream-id {:keys [scope name]}]
  (into [] (comp (filter #(#{:variable/set :variable/removed} (:type %)))
                 (filter #(or (nil? name)
                              (and (= scope (get-in % [:data :scope])) (= name (get-in % [:data :name])))))
                 (map :seq))
        (events/stream-events store tx period stream-id)))

(defn delete-variable!
  "Deletes the history of one variable and its details; its current value is unaffected."
  [svc variable-id {:keys [actor]}]
  (let [row (q svc (:ds svc) :get-variable {:variable-id variable-id})]
    (when-not row (throw (not-found :variable variable-id)))
    (when (:run_id row) (authz/check! :history/delete {:definition-key (:model_key row)}))
    (let [stream-id (or (:run_id row) (:task_id row))
          period (events/->date (:period row))
          seqs (variable-seqs svc (:ds svc) period stream-id {:scope (:scope_id row) :name (:name row)})]
      (when (seq seqs)
        (delete-in! svc actor [[{:kind (if (:run_id row) :run :task) :id stream-id :period period
                                 :root-id (:root_id row)}
                                (deleted-event svc stream-id seqs nil)]]))
      nil)))

(defn delete-run-variables!
  "Deletes the history of every variable of a run, ended or not."
  [svc run-id {:keys [actor]}]
  (let [row (q svc (:ds svc) :get-run {:run-id run-id})]
    (when-not row (throw (not-found :run run-id)))
    (authz/check! :history/delete {:definition-key (:model_key row)})
    (let [period (events/->date (:period row))
          seqs (variable-seqs svc (:ds svc) period run-id {})]
      (when (seq seqs)
        (delete-in! svc actor [[{:kind :run :id run-id :period period :root-id (:root_id row)}
                                (deleted-event svc run-id seqs nil)]]))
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
             stream-id (or (:run_id row) (:task_id row))
             head (q svc (:ds svc) :stream-head {:stream-id stream-id})
             seqs (variable-seqs svc (:ds svc) (events/->date (:period row)) stream-id
                                 {:scope (:scope_id row) :name (:name row)})]
         (if (seq seqs)
           (delete-in! svc actor [[(run-stream stream-id head) (deleted-event svc stream-id seqs reason)]])
           0))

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
                (for [r runs]
                  [{:kind :run :id (:run_id r) :period (events/->date (:period r)) :root-id (:root_id r)}
                   (deleted-event (assoc svc :history-mode mode) (:run_id r) [] "time to live")])
                (for [d decisions]
                  [{:kind :decision :id (:stream_id d) :period (events/->date (:period d))}
                   (deleted-event (assoc svc :history-mode mode) (:stream_id d) [(:seq d)] "time to live")])))))
