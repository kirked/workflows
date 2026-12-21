;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.history
  "Background import of finished history from Camunda 7 (DESIGN 11.5).

   Every process instance of a finished root tree gets a stream of its own, kind :run-history, with
   a derived id (wf.id/history-stream-id). It opens with :history/imported, which gives the
   projection its context, then holds the run's events at their original times and actors, with
   :recorded-at the time of the import. Live streams and their hash chains are never touched. A run
   that was open at cutover and imported live gets a history stream of its closed steps and
   tasks only (selection :state :running); one that is not imported as history at all is never
   imported here. A tree is one transaction: events are loaded with COPY on PostgreSQL (plain
   inserts on H2) and projected like any others.

   Progress is in wf.import_items: kind :history (a row per root) and :history-control (the
   selection and the pause switch, which any process may flip)."
  (:refer-clojure :exclude [run!])
  (:require [clojure.edn :as edn]
            [next.jdbc :as jdbc]
            [wf.audit.chain :as chain]
            [wf.id :as id]
            [wf.import.files :as files]
            [wf.import.ids :as ids]
            [wf.import.items :as items]
            [wf.import.source :as source]
            [wf.import.tree :as tree]
            [wf.projection :as proj]
            [wf.projection.row :as row]
            [wf.schema.event :as ev]
            [wf.service.deploy :as deploy]
            [wf.store.events :as events]
            [wf.store.sql :as sql])
  (:import (java.time Instant LocalDate ZoneOffset)
           (java.time.temporal ChronoUnit)))

;;; Selection

(defn- ->instant
  [s]
  (try
    (if (re-matches #"\d{4}-\d{2}-\d{2}" (str s))
      (.toInstant (.atStartOfDay (LocalDate/parse s) ZoneOffset/UTC))
      (Instant/parse s))
    (catch Exception _ (throw (ex-info (str "bad time in the selection: " (pr-str s))
                                       {:type :import/selection})))))

(defn- bad!
  [msg data]
  (throw (ex-info msg (assoc data :type :import/selection))))

(defn parse-selection
  "Reads and checks a selection (EDN text):
   {:history [{:state :finished|:running :definitions [\"key\"] :from \"2026-01-01\" :to \"..\"}]
    :rate {:rows-per-second n :pause-when {:command-p99-ms n}}}.
   An entry selects roots by definition key and start time (from inclusive, to exclusive); :running
   entries select every run imported live. Also takes the stored map (JSON read). Returns the map with
   :from and :to as instants."
  [text]
  (let [m (try (if (string? text) (edn/read-string text) text)
               (catch Exception e (bad! (str "the selection does not parse: " (ex-message e)) {})))
        m (cond-> m
            (and (map? m) (sequential? (:history m)))
            (update :history (fn [es]
                               (mapv #(if (map? %)
                                        (cond-> % (:state %) (update :state keyword)
                                                (:definitions %) (update :definitions vec))
                                        %)
                                     es))))]
    (when-not (and (map? m) (seq (:history m)) (every? map? (:history m)))
      (bad! "the selection needs a non-empty :history vector of maps" {}))
    (when-let [k (first (remove #{:history :rate} (keys m)))]
      (bad! (str "unknown selection key " k) {}))
    (doseq [e (:history m)]
      (when-let [k (first (remove #{:state :definitions :from :to} (keys e)))]
        (bad! (str "unknown selection entry key " k) {}))
      (when-not (contains? #{nil :finished :running} (:state e))
        (bad! (str "state must be :finished or :running, not " (pr-str (:state e))) {}))
      (when-not (or (nil? (:definitions e)) (and (vector? (:definitions e)) (every? string? (:definitions e))))
        (bad! ":definitions is a vector of definition keys" {})))
    (let [{:keys [rows-per-second pause-when]} (:rate m)]
      (when-not (or (nil? rows-per-second) (pos? rows-per-second))
        (bad! ":rows-per-second must be positive" {}))
      (when-not (or (nil? pause-when) (pos? (:command-p99-ms pause-when -1)))
        (bad! ":pause-when needs a positive :command-p99-ms" {})))
    (update m :history
            (fn [es]
              (mapv #(-> (merge {:state :finished} %)
                         (update :from (fn [x] (some-> x ->instant)))
                         (update :to (fn [x] (some-> x ->instant))))
                    es)))))

(defn- selected?
  [{:keys [definitions from to]} {:keys [proc-def-key start-time]}]
  (and (or (empty? definitions) (some #{proc-def-key} definitions))
       (or (nil? from) (not (.isBefore ^Instant start-time from)))
       (or (nil? to) (.isBefore ^Instant start-time to))))

;;; Translation

(def ^:private run-status
  {"COMPLETED" :completed "EXTERNALLY_TERMINATED" :canceled "INTERNALLY_TERMINATED" :failed})

(defn- present-vals
  [m]
  (into {} (remove (comp nil? val)) m))

(defn translate
  "Events [{:at :type :data :actor}] of one process instance, in order, without the header.
   `proc` is its ACT_HI_PROCINST row; mode :finished writes the whole run, :running only the
   closed steps and tasks of a run that is live here: those that ended by `before` (the import)
   and are not in `skip-steps`.
   Returns {:events [..] :files [..] :skipped [{:what :id :reason}]}; :files are those of file
   variables (wf.import.tree/value), which have the history stream as owner."
  [{:keys [proc run-id root-id definition-id parent mode rows skip-steps before max-binary-bytes]
    :or {max-binary-bytes tree/default-max-bytes}}]
  (let [{:keys [activities tasks variables blobs incidents]} rows
        files (volatile! [])
        finished? (= :finished mode)
        proc-id (:id proc)
        end (:end-time proc)
        ai-of (into {} (map (juxt :id identity)) activities)
        sid (fn [ai-id] (ids/derived "step" run-id ai-id))
        scope-of (fn [ai-id]
                   (if (and ai-id (not= ai-id proc-id) (ai-of ai-id)) (sid ai-id) run-id))
        later (fn [a b] (if (and a b (.isBefore ^Instant a ^Instant b)) b a))
        live (remove #(or (and (not finished?)
                               (or (nil? (:end-time %)) (.isAfter ^Instant (:end-time %) ^Instant before)))
                          ((or skip-steps #{}) (sid (:id %))))
                     activities)
        live-ids (set (map :id live))
        skipped (volatile! [])
        step-evs (mapcat
                  (fn [ai]
                    (let [s (sid (:id ai))
                          canceled? (or (= 2 (:act-inst-state ai)) (nil? (:end-time ai)))
                          sc (or (:sequence-counter ai) 0)]
                      [{:at (:start-time ai) :key [1 sc] :type :step/started
                        :data {:step-id s :process-step (:act-id ai)
                               :scope (let [p (:parent-act-inst-id ai)]
                                        (if (and p (not= p proc-id) (ai-of p)) (sid p) run-id))}}
                       {:at (or (:end-time ai) end (:start-time ai)) :key [5 (- sc)]
                        :type (if canceled? :step/cancelled :step/completed)
                        :data {:step-id s :process-step (:act-id ai)}}]))
                  live)
        task-evs (for [t tasks
                       :let [ai (ai-of (:act-inst-id t))]
                       :when (and ai (live-ids (:id ai)))]
                   {:at (later (:start-time t) (:start-time ai)) :key [2 0] :type :task/created
                    :actor (:assignee t)
                    :data (present-vals {:task-id (ids/uuid (:id t)) :step-id (sid (:id ai))
                                         :process-step (:task-def-key t) :name (:name t)
                                         :assignee (:assignee t) :owner (:owner t)
                                         :due (:due-date t) :follow-up (:follow-up-date t)
                                         :priority (:priority t) :description (:description t)})})
        task-ids (set (keep (fn [e] (when (= :task/created (:type e)) (:task-id (:data e)))) task-evs))
        var-evs (when finished?
                  (for [v variables
                        :when (not= "DELETED" (:state v))
                        :let [task (some-> (:task-id v) ids/uuid)]
                        :when (or (nil? task) (task-ids task))
                        :let [[k val file] (tree/value (assoc v :type (:var-type v)) blobs
                                                       {:owner (id/history-stream-id run-id)
                                                        :max-bytes max-binary-bytes})
                              _ (when (= :skip k)
                                  (vswap! skipped conj {:what :variable :id (:id v) :reason val}))
                              _ (when file (vswap! files conj file))
                              scope (or task (scope-of (:act-inst-id v)))]]
                    {:at (later (:create-time v) (:start-time proc)) :key [3 0] :type :variable/set
                     :data (present-vals {:name (:name v) :scope scope :task-id task
                                          :variable-id (ids/uuid (:id v))
                                          :value (if (= :ok k) val {:type :null :value nil})})}))
        inc-evs (when finished?
                  (mapcat
                   (fn [i]
                     (let [iid (ids/uuid (:id i))
                           act (or (:failed-activity-id i) (:activity-id i))
                           ai (last (filter #(and (= act (:act-id %))
                                                  (not (.isAfter ^Instant (:start-time %) ^Instant (:create-time i))))
                                            (sort-by :start-time live)))]
                       (cond-> [{:at (later (:create-time i) (:start-time proc)) :key [4 0]
                                 :type :incident/raised
                                 :data (present-vals {:incident-id iid :step-id (some-> ai :id sid)
                                                      :process-step act :kind :custom
                                                      :incident-type (:incident-type i)
                                                      :message (:incident-msg i)
                                                      :configuration (:configuration i)})}]
                         (:end-time i)
                         (conj {:at (:end-time i) :key [6 0] :type :incident/resolved
                                :data {:incident-id iid
                                       :reason (if (= 1 (:incident-state i)) :resolved :deleted)}}))))
                   incidents))
        run-evs (when finished?
                  (cond-> [{:at (:start-time proc) :key [0 0] :type :run/started
                            :actor (:start-user-id proc)
                            :data (cond-> (present-vals {:definition-id definition-id :root-id root-id
                                                         :business-key (:business-key proc)})
                                    parent (assoc :parent parent))}
                           {:at end :key [9 0] :type :run/ended
                            :data (present-vals {:status (get run-status (:state proc) :completed)
                                                 :reason (:delete-reason proc)})}]
                    (:removal-time proc)
                    (conj {:at end :key [10 0] :type :history/removal-time-set
                           :data {:removal-time (:removal-time proc) :strategy :absolute}})))
        all (concat run-evs step-evs task-evs var-evs inc-evs)
        sorted (sort-by (juxt :at :key) all)
        ;; times never go backwards, and nothing is after the end of the run
        monotone (second (reduce (fn [[prev out] e]
                                   (let [at (later (:at e) prev)
                                         at (if (and finished? end (.isAfter ^Instant at ^Instant end)
                                                     (not= :history/removal-time-set (:type e)))
                                              end at)]
                                     [(later at prev) (conj out (assoc e :at at))]))
                                 [nil []] sorted))]
    {:events (mapv #(dissoc % :key) monotone) :files @files :skipped @skipped}))

;;; Source

(defn- finished-roots
  [src]
  (source/rows src "SELECT ID_, PROC_DEF_KEY_, START_TIME_ FROM {ACT_HI_PROCINST}
                    WHERE SUPER_PROCESS_INSTANCE_ID_ IS NULL AND END_TIME_ IS NOT NULL
                    ORDER BY START_TIME_, ID_"))

(defn- tree-history
  "Source rows of the process instances of a root, the root first."
  [src root-id]
  (let [procs (source/rows src "SELECT * FROM {ACT_HI_PROCINST} WHERE ID_ = ? OR ROOT_PROC_INST_ID_ = ?
                                ORDER BY START_TIME_, ID_" root-id root-id)
        procs (into (filterv #(= root-id (:id %)) procs) (remove #(= root-id (:id %))) procs)
        pids (mapv :id procs)
        by (fn [q] (source/rows-in src q pids))
        vars (by "SELECT * FROM {ACT_HI_VARINST} WHERE PROC_INST_ID_ IN %IN% ORDER BY ID_")
        blobs (source/rows-in src "SELECT ID_, BYTES_ FROM {ACT_GE_BYTEARRAY} WHERE ID_ IN %IN%"
                              (keep :bytearray-id vars))]
    {:procs procs
     :activities (by "SELECT * FROM {ACT_HI_ACTINST} WHERE PROC_INST_ID_ IN %IN% ORDER BY START_TIME_, ID_")
     :tasks (by "SELECT * FROM {ACT_HI_TASKINST} WHERE PROC_INST_ID_ IN %IN% ORDER BY START_TIME_, ID_")
     :variables vars
     :blobs (into {} (map (juxt :id :bytes)) blobs)
     :incidents (by "SELECT * FROM {ACT_HI_INCIDENT} WHERE PROC_INST_ID_ IN %IN% ORDER BY CREATE_TIME_, ID_")}))

;;; Writing

(defn- micros
  ^Instant [^Instant t]
  (.truncatedTo t ChronoUnit/MICROS))

(defn- chain-stream
  [{:keys [stream-id root-id now op-id]} evs]
  (loop [[e & more :as es] evs
         prev nil
         out []]
    (if (empty? es)
      out
      (let [full (assoc (ev/decided (:type e) (:data e))
                        :stream/kind :run-history :stream/id stream-id
                        :seq (inc (or (:seq prev) 0)) :op-id op-id :actor (:actor e)
                        :at (micros (:at e)) :recorded-at now :tenant-id nil :root-id root-id)
            c (chain/chain-event (:hash prev) full)]
        (recur more c (conj out c))))))

(defn- write-tree!
  "One transaction: chain, load and project the streams ([{:stream-id :root-id :events}], the root
   first). Returns the number of events."
  [{:keys [ds store clock ids] :as svc} period streams]
  (let [now (micros (clock))
        op-id (ids)]
    (jdbc/with-transaction [tx ds]
      (events/txid! store tx)
      (files/store! svc tx period (mapcat :files streams) now)
      (let [chained (mapv #(chain-stream (assoc % :now now :op-id op-id) (:events %)) streams)
            stored (events/insert-events! store tx period (vec (apply concat chained)))]
        (proj/project! tx {:events stored})
        (count stored)))))

;;; Planning a root

(defn- deleted-here?
  [{:keys [ds store]} period run-id]
  (boolean (sql/call (:stmts store) :import-history-deleted ds
                     {:period (java.sql.Date/valueOf ^LocalDate period) :run-id run-id
                      :tombstone-id (id/tombstone-id run-id)})))

(defn- definition-ok?
  [{:keys [ds load-model]} definition-id]
  (try (some? (load-model ds definition-id)) (catch Exception _ false)))

(defn- by-proc
  [rows k proc-id]
  (filterv #(= proc-id (get % k)) rows))

(defn- plan-streams
  "Streams for a tree: {:streams [..] :skipped [..]} or {:skip reason}. `runs` maps a source
   instance id to its run id; mode :running uses ids of runs imported live."
  [svc root-id mode runs before src]
  (let [h (tree-history src root-id)
        root (first (:procs h))
        by-id (into {} (map (juxt :id identity)) (:procs h))
        callers (into {} (for [ai (:activities h) :when (:call-proc-inst-id ai)]
                           [(:call-proc-inst-id ai) ai]))
        run-of (fn [pid] (or (get runs pid) (ids/uuid pid)))
        root-run (run-of root-id)]
    (cond
      (nil? root) {:skip "no history rows"}
      (not (:start-time root)) {:skip "no start time"}
      :else
      (let [period (row/month-start (:start-time root))
            defs (for [p (:procs h)] [p (ids/definition-uuid (:proc-def-id p))])]
        (if-let [[p _] (first (remove #(definition-ok? svc (second %)) defs))]
          {:skip (str "definition " (:proc-def-id p) " is not imported")}
          (if (and (= :finished mode)
                   (some #(deleted-here? svc period (run-of (:id %))) (:procs h)))
            {:skip "history deleted here"}
            (let [streams
                  (vec
                   (for [[p def-id] defs
                         :let [pid (:id p)
                               run-id (run-of pid)
                               caller (callers pid)
                               parent (when (and caller (by-id (:proc-inst-id caller)))
                                        {:run-id (run-of (:proc-inst-id caller))
                                         :step-id (ids/derived "step" (run-of (:proc-inst-id caller))
                                                               (:id caller))})
                               skip-steps (when (= :running mode)
                                            (into #{} (map :step_id)
                                                  (sql/call (:stmts (:store svc)) :import-run-steps (:ds svc)
                                                            {:run-id run-id})))
                               t (translate {:proc p :run-id run-id :root-id root-run
                                             :definition-id def-id :parent parent :mode mode
                                             :skip-steps skip-steps :before before
                                             :max-binary-bytes (:max-binary-bytes svc)
                                             :rows {:activities (by-proc (:activities h) :proc-inst-id pid)
                                                    :tasks (by-proc (:tasks h) :proc-inst-id pid)
                                                    :variables (by-proc (:variables h) :proc-inst-id pid)
                                                    :blobs (:blobs h)
                                                    :incidents (by-proc (:incidents h) :proc-inst-id pid)}})
                               header {:at (:start-time p) :type :history/imported
                                       :data {:source ids/source :source-id pid :run-id run-id
                                              :root-id root-run :definition-id def-id}}]]
                     {:stream-id (id/history-stream-id run-id) :root-id root-run
                      :skipped (:skipped t) :files (:files t)
                      :events (into [header] (:events t))}))]
              {:period period :streams streams
               :skipped (vec (mapcat :skipped streams))})))))))

;;; Control and progress

(defn- service
  [{:keys [ds kind clock ids max-binary-bytes]}]
  {:ds ds :kind kind :store (events/store kind)
   :clock (or clock #(Instant/now)) :ids (or ids id/uuid7)
   :max-binary-bytes (or max-binary-bytes tree/default-max-bytes)
   :load-model (deploy/model-loader kind)})

(defn- put-control!
  [svc k status data]
  (items/put! svc (:ds svc) :history-control k {:status status :data data :now (Instant/now)}))

(defn- stored-selection
  [sel]
  (update sel :history
          (fn [es] (mapv (fn [e] (-> e
                                     (update :from (fn [x] (some-> x str)))
                                     (update :to (fn [x] (some-> x str)))))
                         es))))

(defn paused?
  [cfg]
  (let [svc (service cfg)]
    (= :paused (:status (items/get-item svc (:ds svc) :history-control "control")))))

(defn pause!
  "Asks a running history import, in any process, to stop after the tree it is on."
  [cfg]
  (put-control! (service cfg) "control" :paused nil))

(defn resume!
  "Clears the pause; run! then continues where it stopped."
  [cfg]
  (put-control! (service cfg) "control" :running nil))

(defn selection
  "The stored selection, or nil."
  [cfg]
  (let [svc (service cfg)]
    (:data (items/get-item svc (:ds svc) :history-control "selection"))))

(defn plan!
  "Stores a selection to be run later (full scope: after activation)."
  [cfg sel]
  (put-control! (service cfg) "selection" :pending {:selection (stored-selection sel)}))

(defn progress
  "{:selection :status :counts {status n} :rows} of the background history, or nil if none."
  [cfg]
  (let [svc (service cfg)
        sel (items/get-item svc (:ds svc) :history-control "selection")]
    (when sel
      {:status (:status sel)
       :paused (paused? cfg)
       :updated-at (:updated-at sel)
       :selection (get-in sel [:data :selection])
       :totals (select-keys (:data sel) [:candidates :rows :throttled])
       :counts (get (items/counts svc (:ds svc)) :history {})})))

(defn latency-probe
  "A probe for :pause-when: p99 in ms of a few cheap round-trips to the target. It stands in for
   the commands' own latency, which the service does not measure in process."
  [ds]
  (fn []
    (let [ts (sort (repeatedly 20 #(let [t (System/nanoTime)]
                                     (jdbc/execute-one! ds ["SELECT 1"])
                                     (/ (- (System/nanoTime) t) 1e6))))]
      (nth ts 19))))

(defn- throttle!
  "Waits for the rate and for the commands' latency. Returns false when stopped meanwhile."
  [cfg {:keys [rate probe sleep! stop?]} st rows-done]
  (let [{:keys [rows-per-second pause-when]} rate
        sleep! (or sleep! #(Thread/sleep (long %)))]
    (when rows-per-second
      (let [due (long (* 1000 (/ (+ (:rows @st) rows-done) rows-per-second)))
            spent (long (/ (- (System/nanoTime) (:t0 @st)) 1e6))]
        (when (> due spent) (sleep! (- due spent)))))
    (loop []
      (cond
        (and stop? (stop?)) false
        (paused? cfg) false
        (and pause-when probe (> (probe) (:command-p99-ms pause-when)))
        (do (swap! st update :throttled inc) (sleep! 200) (recur))
        :else true))))

;;; Run

(defn- live-runs
  "{source-id run-id} of the instances of a root imported live (state :done)."
  [item]
  (into {} (map (fn [r] [(:source-id r) (java.util.UUID/fromString (:run-id r))])) (get-in item [:data :runs])))

(defn- process-root!
  [svc src root-id mode runs before]
  (let [p (plan-streams svc root-id mode runs before src)
        key (if (= :running mode) (str "running:" root-id) root-id)]
    (if-let [reason (:skip p)]
      (do (items/put! svc (:ds svc) :history key {:status :skipped :reason reason})
          {:status :skipped :rows 0})
      (do
        (items/ensure-partition! svc (:ds svc) (:period p))
        (let [n (write-tree! svc (:period p) (:streams p))]
          (items/put! svc (:ds svc) :history key
                      {:status :done :data {:rows n :streams (count (:streams p))
                                            :skipped (:skipped p)}})
          {:status :done :rows n})))))

(defn run!
  "Imports the history the selection names, a tree at a time, and records progress. cfg: :ds :kind
   :source :clock :ids. opts: :probe (latency fn, default wf.import.history/latency-probe),
   :sleep! and :stop? (tests). Resumes: roots with a row in wf.import_items are not redone.
   Returns {:status :done|:paused|:stopped :imported n :skipped n :rows n :throttled n}."
  ([cfg sel] (run! cfg sel nil))
  ([{:keys [source ds] :as cfg} sel opts]
   (let [svc (service cfg)
         opts (assoc opts :rate (:rate sel)
                     :probe (or (:probe opts) (when (get-in sel [:rate :pause-when]) (latency-probe ds))))
         live (items/items svc ds :run)
         done (into #{} (map :source-id) (items/items svc ds :history))
         live-ids (into #{} (map :source-id) (remove #(= :withdrawn (:status %)) live))
         finished? (some #(= :finished (:state %)) (:history sel))
         finished (when finished?
                    (for [r (finished-roots source)
                          :when (and (not (live-ids (:id r))) (not (done (:id r)))
                                     (some #(and (= :finished (:state %)) (selected? % r)) (:history sel)))]
                      {:mode :finished :root (:id r)}))
         running (for [i live
                       :when (and (= :done (:status i)) (not (done (str "running:" (:source-id i))))
                                  (some #(= :running (:state %)) (:history sel)))]
                   {:mode :running :root (:source-id i) :runs (live-runs i) :before (:updated-at i)})
         work (vec (concat finished running))
         st (atom {:t0 (System/nanoTime) :rows 0 :throttled 0 :imported 0 :skipped 0})
         record! (fn [status]
                   (put-control! svc "selection" status
                                 {:selection (stored-selection sel)
                                  :candidates (count work) :rows (:rows @st) :throttled (:throttled @st)}))
         report (fn [status] (assoc (select-keys @st [:imported :skipped :rows :throttled]) :status status))]
     (record! :running)
     (loop [[w & more :as ws] work]
       (cond
         (empty? ws) (do (record! :done) (report :done))
         (not (throttle! cfg opts st 0)) (let [s (if (paused? cfg) :paused :stopped)]
                                           (record! s)
                                           (report s))
         :else
         (let [r (process-root! svc source (:root w) (:mode w) (:runs w) (:before w))]
           (swap! st (fn [s] (-> s (update :rows + (:rows r))
                                 (update (if (= :done (:status r)) :imported :skipped) inc))))
           (record! :running)
           (recur more)))))))
