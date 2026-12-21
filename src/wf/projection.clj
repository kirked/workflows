;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.projection
  "Derived tables from events (STORAGE 2, DESIGN 6.3 and 6.7).

   `project!` applies a command's stored events inside the caller's transaction, including closing
   rows (`open` false, end times; PostgreSQL moves the row to the closed partition). `rebuild!`
   recreates the same rows from the events table; both run the same mapping (wf.projection.row), so
   the results are identical.

   Stored events are maps with :stream/kind :stream/id :seq :type :at :data and optionally
   :actor :op-id :subject-id :root-id :period (the unnamespaced :stream-kind and :stream-id are
   accepted too).

   Identity of derived rows that have none in the log (variables, participants, decisions without a
   subject) is a name-based UUID of stream id, seq and names.

   :history/deleted: empty :seqs deletes every derived row of the target stream; otherwise the
   named :variable/set events hide the variable (open) or delete its closed rows, and named
   :decision/evaluated events delete their decision rows. Rebuild skips streams deleted whole and
   events whose data was erased.

   Never projected: password hashes, lockout counters, job locks (lock_owner, lock_until)."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [wf.codec :as codec]
            [wf.engine.evolve :as evolve]
            [wf.projection.row :as row]
            [wf.projection.sql :as psql])
  (:import (java.sql Timestamp)
           (java.time Instant LocalDate OffsetDateTime ZonedDateTime)))

(def unprojected
  "Tables with no events in the schema yet, or no derived content, mapped to why. Add a
   `wf.projection.row/project-event` method for the new event types to project one."
  {:import_items "not derived (STORAGE 2)"
   :files "not derived (STORAGE 2)"
   :seals "not derived (STORAGE 2)"
   :partial {:runs "step_name, steps.completes_scope: no event carries them"
             :jobs "lock_owner and lock_until are never logged; exclusive and payload changes have no events"
             :tasks "only what :task/created and :task/assigned carry; no complete, resolve, edit or standalone task events"
             :participants "candidates and replaced assignees only"
             :subscriptions ":timer subscriptions have no row"}})

(defn- instant
  ^Instant [x]
  (cond (instance? Instant x) x
        (instance? Timestamp x) (.toInstant ^Timestamp x)
        (instance? OffsetDateTime x) (.toInstant ^OffsetDateTime x)
        (instance? ZonedDateTime x) (.toInstant ^ZonedDateTime x)
        :else (throw (ex-info "not a time" {:value x}))))

(defn- local-date
  ^LocalDate [x]
  (cond (nil? x) nil
        (instance? LocalDate x) x
        :else (.toLocalDate ^java.sql.Date x)))

(defn- normalize
  [e]
  (let [kind (or (:stream/kind e) (:stream-kind e))
        sid (or (:stream/id e) (:stream-id e))
        t (:type e)]
    (-> e
        (assoc :stream/kind (cond-> kind (string? kind) keyword)
               :stream/id sid
               :type (cond-> t (string? t) keyword)
               :at (instant (:at e)))
        (dissoc :stream-kind :stream-id))))

(defn- run-ctx
  "Context of a run's events: from its row, else from its :run/started in this batch."
  [stmts tx run-id root-id events]
  (let [start (first (filter #(= :run/started (:type %)) events))
        one (fn [id period]
              (or (psql/call-stmt stmts tx :select-open-run {:run-id id})
                  (if period
                    (psql/call-stmt stmts tx :select-run-in {:run-id id :period (local-date period)})
                    (psql/call-stmt stmts tx :select-run {:run-id id}))))
        row (one run-id (:period start))
        data (:data start)]
    (cond
      row {:run-id run-id :root-id (:root_id row) :definition-id (:definition_id row)
           :period (local-date (:period row)) :stream-kind :run :held (boolean (:held row))}
      start (let [root (:root-id data)
                  root-row (when (not= root run-id) (one root (:period start)))]
              {:run-id run-id :root-id root :definition-id (:definition-id data)
               :period (or (:period start) (local-date (:period root-row))
                           (row/month-start (:at start)))
               :stream-kind :run})
      :else (throw (ex-info "run unknown and not started in these events"
                            {:run-id run-id :root-id root-id})))))

(defn- other-ctx
  [e]
  {:stream-kind (:stream/kind e) :period (or (:period e) (row/month-start (:at e)))
   :root-id (:root-id e)})

(defn- caller-id
  [incident-id]
  (java.util.UUID/nameUUIDFromBytes (.getBytes (str incident-id) "UTF-8")))

(defn- propagate-incidents!
  "An incident of a called run also shows on each calling activity up the chain."
  [stmts tx {:keys [type data]}]
  (when (and (= :incident/raised type) (:step-id data))
    (loop [cause (:incident-id data)]
      (let [id (caller-id cause)]
        (when (pos? (psql/call-stmt stmts tx :insert-caller-incident
                                    {:incident-id id :cause-incident-id cause}))
          (recur id))))))

(def ^:private closes-incidents
  #{:incident/resolved :step/completed :step/cancelled :run/ended})

(defn- history-contexts
  "{stream-id ctx} for the imported-history streams in `events`: the context comes from the
   stream's :history/imported header, so its run, step and task events project as a run's do."
  [events]
  (into {}
        (keep (fn [[sid evs]]
                (when-let [h (first (filter #(= :history/imported (:type %)) evs))]
                  [sid {:run-id (get-in h [:data :run-id]) :root-id (get-in h [:data :root-id])
                        :definition-id (get-in h [:data :definition-id])
                        :period (or (:period h) (row/month-start (:at h)))
                        :stream-kind :run-history}])))
        (group-by :stream/id (filter #(= :run-history (:stream/kind %)) events))))

(defn project!
  "Applies stored events to the derived tables within transaction `tx`.
   args: :run-id the run whose stream the run events belong to (nil when none); :root-id;
   :events in order; :state-before; :state-after the run state after the last event (written to
   runs.state, null once the run ended). Events of other streams are projected with a context of
   their own. Returns the number of events projected."
  [tx {:keys [run-id root-id events state-after]}]
  (let [stmts (psql/for-tx tx)
        events (mapv normalize events)
        run-evs (filterv #(and run-id (= run-id (:stream/id %))) events)
        run-ctx0 (when (seq run-evs) (run-ctx stmts tx run-id root-id run-evs))
        ended? (boolean (some #(= :run/ended (:type %)) run-evs))
        ctx (volatile! run-ctx0)
        history (history-contexts events)]
    (doseq [e events]
      (let [run? (and run-ctx0 (= run-id (:stream/id e)))
            h (history (:stream/id e))
            c (cond run? @ctx h h :else (other-ctx e))]
        (psql/exec! stmts tx (row/project-event c e))
        (when-not h (propagate-incidents! stmts tx e)) ; the source has the callers' incidents
        (when run? (vreset! ctx (row/next-ctx c e)))))
    (when-let [e (last (filter #(closes-incidents (:type %)) run-evs))]
      (psql/call-stmt stmts tx :close-caller-incidents {:root-id (:root-id run-ctx0) :ended-at (:at e)}))
    (when run-ctx0
      (psql/exec! stmts tx
                  [[:set-run-seq {:run-id run-id :period (:period run-ctx0) :seq (apply max (map :seq run-evs))}]
                   (when (or state-after ended?)
                     [:set-run-state {:run-id run-id :period (:period run-ctx0) :state (row/state->json state-after)}])]))
    (count events)))

;;; Rebuild

(defn- row->event
  [r]
  (let [t (keyword (:type r))]
    {:stream/kind (keyword (:stream_kind r)) :stream/id (:stream_id r) :seq (:seq r)
     :type t :version (:version r) :at (instant (:at r)) :actor (:actor r) :op-id (:op_id r)
     :subject-id (:subject_id r) :root-id (:root_id r) :period (local-date (:period r))
     :data (codec/decode-data t (:version r) (:data r) :json)}))

(defn- stream-events
  [stmts tx stream-id]
  (into [] (comp (filter :data) (map row->event))
        (psql/call-stmt stmts tx :select-stream-events {:stream-id stream-id})))

(defn- deletions
  "{target-stream-id [data ...]} for every :history/deleted event, each with :in the stream that
   holds the event."
  [stmts tx]
  (reduce (fn [m r]
            (let [d (assoc (codec/decode-data :history/deleted (:version r) (:data r) :json)
                           :in (:event_stream_id r))]
              (update m (:target-stream-id d) (fnil conj []) d)))
          {} (psql/call-stmt stmts tx :select-deletion-events {})))

(defn- relink-children!
  [stmts tx run-id events]
  (when-let [root (:root-id (:data (first (filter #(= :run/started (:type %)) events))))]
    (doseq [r (psql/call-stmt stmts tx :select-child-starts {:root-id root})
            :let [d (codec/decode-data :run/started (:version r) (:data r) :json)]
            :when (= run-id (get-in d [:parent :run-id]))]
      (psql/exec! stmts tx [[:link-call-step {:step-id (get-in d [:parent :step-id])
                                              :called-run-id (:stream_id r)}]]))))

(defn- restore-secrets!
  "Password hashes and lockout counters are not in the log (STORAGE 2)."
  [stmts tx secrets]
  (doseq [r secrets]
    (psql/exec! stmts tx [[:restore-identity-secrets
                           {:kind (:kind r) :identity-id (:identity_id r)
                            :password-hash (:password_hash r) :failed-logins (:failed_logins r)
                            :locked-until (:locked_until r)}]])))

(defn- delete-history-rows!
  "The rows an imported-history stream made, by id: its run, if it holds the run itself, shares
   its id with live rows of the run, and steps and tasks of a live run do too."
  [tx evs]
  (let [ids (fn [t k] (into [] (comp (filter #(= t (:type %))) (map #(get-in % [:data k]))) evs))
        del (fn [table col xs]
              (doseq [chunk (partition-all 500 xs)]
                (jdbc/execute! tx (into [(str "DELETE FROM " table " WHERE " col " IN ("
                                              (str/join "," (repeat (count chunk) "?")) ")")]
                                        chunk))))
        header (first (filter #(= :history/imported (:type %)) evs))]
    (del "wf.variables" "variable_id"
         (for [e evs :when (= :variable/set (:type e))]
           (or (get-in e [:data :variable-id])
               (row/derived-id "variable" (:stream/id e) (get-in e [:data :scope])
                               (get-in e [:data :name]) (:seq e)))))
    (del "wf.incidents" "incident_id" (ids :incident/raised :incident-id))
    (del "wf.tasks" "task_id" (ids :task/created :task-id))
    (del "wf.steps" "step_id" (ids :step/started :step-id))
    (when (some #(= :run/started (:type %)) evs)
      (del "wf.runs" "run_id" [(get-in header [:data :run-id])]))))

(defn- replay-stream!
  [stmts tx {:keys [stream_kind stream_id]} dels relink?]
  (when-not (= "run-history" stream_kind) (psql/delete-stream-rows! stmts tx stream_id))
  (let [ds (get dels stream_id)]
    (if (some (comp empty? :seqs) ds)
      0
      (let [run? (= "run" stream_kind)
            evs (stream-events stmts tx stream_id)
            _ (when (= "run-history" stream_kind) (delete-history-rows! tx evs))
            n (project! tx {:run-id (when run? stream_id) :events evs
                            :state-after (when run? (reduce evolve/evolve nil evs))})]
        (doseq [d ds :when (not= stream_id (:in d))] ; same-stream ones ran in place
          (psql/exec! stmts tx [[:delete-history d]]))
        (when (and run? relink?) (relink-children! stmts tx stream_id evs))
        n))))

(defn- rebuild-stream!
  [stmts tx {:keys [stream_kind stream_id] :as stream} dels relink?]
  (let [secrets (when (= "identity" stream_kind)
                  (psql/call-stmt stmts tx :select-identity-secrets {:stream-id stream_id}))
        n (replay-stream! stmts tx stream dels relink?)]
    (restore-secrets! stmts tx secrets)
    n))

(def ^:private clear-order
  [:clear-notes :clear-participants :clear-tasks :clear-steps :clear-variables :clear-incidents
   :clear-decisions :clear-job-definitions :clear-batch-job-definitions :clear-jobs
   :clear-subscriptions :clear-runs :clear-batches :clear-definitions :clear-deployments :clear-memberships
   :clear-access-rules :clear-filters])

(defn rebuild!
  "Recreates the projected tables from the events table in one transaction. `ds` is a DataSource
   or connection. opts: :stream-id (or :run-id) rebuilds one stream; :root-id the streams of one
   run tree; neither, everything. Tables in `unprojected` are left alone. :progress, if given, is
   called with {:done n :total n} after every 1000 streams. Returns {:streams n :events n}."
  [ds {:keys [stream-id run-id root-id progress]}]
  (let [stream-id (or stream-id run-id)]
    (jdbc/with-transaction [tx ds]
      (let [stmts (psql/for-tx tx)
            streams (cond stream-id (psql/call-stmt stmts tx :select-one-stream {:stream-id stream-id})
                          root-id (psql/call-stmt stmts tx :select-root-streams {:root-id root-id})
                          :else (do (doseq [c clear-order] (psql/call-stmt stmts tx c {}))
                                    (psql/call-stmt stmts tx :select-streams {})))
            dels (deletions stmts tx)
            total (count streams)
            ns (into []
                     (map-indexed (fn [i s]
                                    (let [n (rebuild-stream! stmts tx s dels (some? stream-id))]
                                      (when (and progress (zero? (rem (inc i) 1000)))
                                        (progress {:done (inc i) :total total}))
                                      n)))
                     streams)]
        {:streams total :events (reduce + ns)}))))

(declare service-active)

(defn rebuild-command
  "The `rebuild` subcommand over ds. opts: :stream-id or :root-id to scope, :force? to go on
   although a node seems to be serving the database. `say` prints a line. Returns the exit code:
   0 done, 1 refused, nothing found or failed."
  [ds {:keys [stream-id root-id force?] :as opts} say]
  (let [{:keys [locked-jobs listeners]} (service-active ds)
        scope (cond stream-id (str "stream " stream-id) root-id (str "run tree " root-id) :else "all streams")]
    (cond
      (and (or (pos? locked-jobs) (pos? listeners)) (not force?))
      (do (say (str "rebuild: a node seems to be serving this database (" locked-jobs " locked jobs, "
                    listeners " job listeners); stop the service, or pass --force"))
          1)

      :else
      (try
        (say (str "rebuilding " scope))
        (let [{:keys [streams events]} (rebuild! ds (assoc opts :progress #(say (str "  " (:done %) " of " (:total %) " streams"))))]
          (if (and (or stream-id root-id) (zero? streams))
            (do (say (str "rebuild: no events for " scope)) 1)
            (do (say (str "rebuilt " streams " streams, " events " events")) 0)))
        (catch Exception e
          (say (str "rebuild failed, nothing was changed: " (ex-message e)))
          1)))))

(defn service-active
  "Evidence that a node is serving the database: {:locked-jobs n :listeners n}, the unexpired
   job locks and (PostgreSQL) sessions listening for job notifications. Both zero is not proof
   that no node runs, as an idle node holds neither when jobs are disabled."
  [ds]
  (let [stmts (psql/for-tx ds)]
    (jdbc/with-transaction [tx ds {:rollback-only true}]
      {:locked-jobs (long (:n (psql/call-stmt stmts tx :count-locked-jobs {:now (OffsetDateTime/now)})))
       :listeners (long (:n (psql/call-stmt stmts tx :count-job-listeners {})))})))
