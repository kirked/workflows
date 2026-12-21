;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.projection-test
  "Projection and rebuild on H2 and PostgreSQL: events from the engine driver (plus a few
   hand-made ones for types the engine does not emit yet) are hash-chained, inserted, projected
   batch by batch, then every derived table is rebuilt and compared row by row."
  (:require [charred.api :as c]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [unit.wf.engine.support :as s]
            [wf.audit.chain :as chain]
            [wf.codec :as codec]
            [wf.engine.driver :as d]
            [wf.engine.evolve :as evolve]
            [wf.projection :as proj]
            [wf.schema.event :as ev]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.time Instant LocalDate)
           (java.util UUID)))

(def ^:private tables
  [:runs :steps :variables :tasks :participants :incidents :decisions :jobs :subscriptions])

;;; Scenario building

(defn- decided!
  [drv t data & [subject]]
  (#'d/append! drv [(ev/decided t data subject)]))

(defn- recorder
  "Returns [flush! batches]: flush! records the driver's new events as a batch with the state
   after them."
  [drv]
  (let [n (atom 0) batches (atom [])]
    [(fn flush! []
       (let [evs (vec (drop @n (d/events drv)))]
         (reset! n (count (d/events drv)))
         (when (seq evs)
           (swap! batches conj {:run-id (:run-id drv) :events evs :state-after (d/state drv)}))))
     batches]))

(defn- with-root
  [root evs]
  (mapv #(assoc % :root-id root :recorded-at (:at %)) evs))

(defn- waits-scenario
  "Everything in `waits` plus hand-made task, decision, incident and deletion events."
  []
  (let [drv (s/start "waits")
        [flush! batches] (recorder drv)
        task (get-in (first (filter #(= :task/created (:type %)) (d/events drv))) [:data :task-id])
        step! (fn [id] (d/complete! drv (first (d/waiting drv id))) (flush!))]
    (flush!)
    (swap! (:a drv) update :events
           (fn [evs] (mapv #(if (= :task/created (:type %))
                              (update % :data assoc :candidate-users ["u1" "u2"] :candidate-groups ["g1"])
                              %)
                           evs)))
    (reset! batches (mapv (fn [b] (update b :events (fn [evs] (mapv #(first (filter (fn [x] (= (:seq x) (:seq %))) (d/events drv))) evs)))) @batches))
    (doseq [[a action] [["ann" :claim] ["bob" :delegate] [nil :unclaim]]]
      (decided! drv :task/assigned {:task-id task :assignee a :action action} task)
      (flush!))
    (decided! drv :decision/evaluated
              {:decision-key "d1" :definition-id (:definition-id drv) :inputs [{:id "a" :value (d/->value 1)}]
               :outputs [{:name "b" :value (d/->value "x")}]})
    (flush!)
    (step! "ut")
    (step! "rt")
    (step! "timer")
    (step! "msg")
    (step! "sig")
    (let [svc (first (d/waiting drv "svc"))]
      (d/fail! drv svc {:message "timeout" :retries 2 :retry-timeout-ms 1000})
      (flush!)
      (d/fail! drv svc {:message "dead"})
      (flush!)
      (let [inc-id (get-in (last (filter #(= :incident/raised (:type %)) (d/events drv))) [:data :incident-id])]
        (decided! drv :incident/resolved {:incident-id inc-id})
        (flush!)))
    (step! "svc")
    (decided! drv :history/removal-time-set {:removal-time (Instant/parse "2027-01-01T00:00:00Z")})
    (flush!)
    {:drv drv :batches @batches}))

(defn- vars-scenario
  "mode: :complete, :hide-while-open, :delete-after-end or :open-hidden."
  [tag mode]
  (let [drv (s/start "vars-scope" {:x 1 :y 2} {:ids (d/id-generator tag)})
        [flush! batches] (recorder drv)
        ot (first (d/waiting drv "ot"))
        outer (get-in (d/state drv) [:tokens ot :scope])
        run! (fn [c] (d/execute! drv c) (flush!))]
    (flush!)
    (run! {:type :variables/set :scope ot :local? true
           :variables (assoc (d/->values {:l 1}) "blob" {:type :bytes :value (byte-array [1 2 3])})})
    (run! {:type :variables/set :scope ot
           :variables {"j" {:type :json :value {:b [1 2] :a nil} :raw "{\"b\":[1,2],\"a\":null}"}
                       "t" {:type :date :value (Instant/parse "2026-01-02T03:04:05Z")}
                       "f" {:type :file :filename "a.txt" :mime "text/plain" :ref (UUID. 9 9) :size 3}
                       "dd" {:type :double :value 1.5}
                       "bb" {:type :boolean :value true}
                       "nn" {:type :null :value nil}}})
    (run! {:type :variables/set :scope ot :variables (d/->values {:x "px" :y 7 :w 2})})
    (run! {:type :variables/set :scope ot :variables {} :remove ["l" "w"]})
    (let [delete! (fn []
                    (decided! drv :history/deleted
                              {:target-stream-id (:run-id drv) :mode :hide
                               :seqs (->> (d/events drv)
                                          (filter #(and (= :variable/set (:type %))
                                                        (= "x" (get-in % [:data :name]))))
                                          (mapv :seq))})
                    (flush!))
          finish! (fn []
                    (doseq [id ["ot" "it" "after"]]
                      (d/complete! drv (first (d/waiting drv id)))
                      (flush!)))]
      (case mode
        :complete (finish!)
        :hide-while-open (do (delete!) (finish!))
        :delete-after-end (do (finish!) (delete!))
        :open-hidden (delete!)))
    {:drv drv :batches @batches :outer outer}))

(defn- cancel-scenario
  [tag whole-delete?]
  (let [drv (s/start "parallel" nil {:ids (d/id-generator tag)})
        [flush! batches] (recorder drv)]
    (flush!)
    (d/execute! drv {:type :run/cancel :reason "x"})
    (flush!)
    (when whole-delete?
      (decided! drv :history/deleted {:target-stream-id (:run-id drv) :mode :hide :seqs []})
      (flush!))
    {:drv drv :batches @batches}))

(defn- child-scenario
  "A run called from the `ut` step of `parent`, built by patching a driver run."
  [parent tag]
  (let [drv (s/start "xor" {:a 1} {:ids (d/id-generator tag)})
        step (->> (d/events (:drv parent))
                  (filter #(and (= :step/started (:type %)) (= "ut" (get-in % [:data :process-step]))))
                  first :data :step-id)
        proot (:run-id (:drv parent))
        patch (fn [e]
                (cond-> (assoc e :root-id proot :recorded-at (:at e))
                  (= :run/started (:type e))
                  (update :data assoc :root-id proot :parent {:run-id proot :step-id step})))
        evs (mapv patch (d/events drv))]
    {:drv drv
     :batches [{:run-id (:run-id drv) :events evs :state-after (reduce evolve/evolve nil evs)}]}))

;;; Database

(defn- month
  [^Instant at]
  (LocalDate/ofInstant at java.time.ZoneOffset/UTC))

(defn- chain-streams
  "Adds hashes, header root and period to every event of the batches, in timeline order."
  [batches]
  (let [heads (atom {})]
    (mapv (fn [b]
            (assoc b :events
                   (mapv (fn [e]
                           (let [e (cond-> e (nil? (:root-id e)) (assoc :root-id (:stream/id e)))
                                 e (assoc e :recorded-at (:at e))
                                 ce (chain/chain-event (get @heads (:stream/id e)) e)]
                             (swap! heads assoc (:stream/id e) (:hash ce))
                             ce))
                         (:events b))))
          batches)))

(defn- insert-events!
  [ds kind batches]
  (let [n (atom 0)
        data-ph (if (= kind :postgres) "CAST(? AS json)" "?")
        sql (str "INSERT INTO wf.events (period, event_id, stream_kind, stream_id, seq, root_id,"
                 " subject_id, type, version, at, recorded_at, actor, op_id, data, data_salt,"
                 " data_hash, prev_hash, hash) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?," data-ph ",?,?,?,?)")]
    (doseq [{:keys [events]} batches, e events]
      (jdbc/execute! ds [sql (java.sql.Date/valueOf (.withDayOfMonth (month (:at e)) 1))
                         (swap! n inc) (name (:stream/kind e)) (:stream/id e) (:seq e)
                         (:root-id e) (:subject-id e) (subs (str (:type e)) 1) (:version e)
                         (java.sql.Timestamp/from (:at e)) (java.sql.Timestamp/from (:at e))
                         (:actor e) (:op-id e) (:data-json e) (:data-salt e) (:data-hash e)
                         (:prev-hash e) (:hash e)]))))

(defn- insert-definitions!
  [ds ids]
  (doseq [id ids]
    (jdbc/execute! ds ["INSERT INTO wf.definitions (definition_id, kind, model_key, version,
                          deployment_id, file_id) VALUES (?, 'process', ?, 1, ?, ?)"
                       id (str id) (UUID. 0 1) (UUID. 0 2)])))

(defn- norm
  [k x]
  (cond (and (string? x) (#{:state :meta :payload} k)) (c/read-json x)
        (instance? org.postgresql.util.PGobject x) (let [v (.getValue ^org.postgresql.util.PGobject x)]
                                                     (norm k v))
        (instance? java.time.OffsetDateTime x) (.toInstant ^java.time.OffsetDateTime x)
        (instance? java.sql.Timestamp x) (.toInstant ^java.sql.Timestamp x)
        :else x))

(defn- dump
  [ds]
  (into {}
        (map (fn [t]
               [t (->> (jdbc/execute! ds [(str "SELECT * FROM wf." (name t))]
                                      {:builder-fn rs/as-unqualified-lower-maps})
                       (mapv #(into (sorted-map) (map (fn [[k v]] [k (norm k v)])) %))
                       (sort-by pr-str)
                       vec)]))
        tables))

(defmacro ^:private with-db [[ds kind] & body]
  `(let [[cfg# stop#] (test-db/fresh-db ~kind)]
     (try
       (with-open [~ds (datasource/open cfg#)]
         (migrate/migrate! ~kind ~ds)
         (when (= :postgres ~kind)
           (jdbc/execute! ~ds ["SELECT wf.create_partitions(3, DATE '2026-01-01')"]))
         ~@body)
       (finally (stop#)))))

(defn- rows
  [dump t pred]
  (filterv pred (get dump t)))

(def ^:private id-keys
  [:run_id :step_id :variable_id :job_id :incident_id :task_id :decision_id :participant_id
   :subscription_id :name :scope_id :open])

(defn- dump-diff
  "nil when equal, else per table a few rows found on one side only, with the columns that differ
   from the row with the same identity on the other side."
  [a b]
  (not-empty
   (into {}
         (keep (fn [t]
                 (let [x (set (get a t)) y (set (get b t))
                       only-a (remove y x) only-b (remove x y)
                       match (fn [r others] (first (filter #(= (select-keys % id-keys) (select-keys r id-keys)) others)))]
                   (when (not= x y)
                     [t {:only-a (mapv #(select-keys % id-keys) (take 3 only-a))
                         :only-b (mapv #(select-keys % id-keys) (take 3 only-b))
                         :cols (when-let [p (first only-a)]
                                 (when-let [q (match p only-b)]
                                   (into {} (remove (fn [[k v]] (= v (get q k)))) p)))}])))
               tables))))

(defn- suite
  [kind]
  (with-db [ds kind]
    (let [waits (waits-scenario)
          vars (vars-scenario 3 :complete)
          vars-hid (vars-scenario 4 :hide-while-open)
          vars-del (vars-scenario 9 :delete-after-end)
          vars-open (vars-scenario 5 :open-hidden)
          cancel (cancel-scenario 6 false)
          whole (cancel-scenario 7 true)
          child (child-scenario {:drv (:drv waits)} 8)
          scenarios [waits vars vars-hid vars-del vars-open cancel whole]
          batches (chain-streams (vec (mapcat :batches scenarios)))
          child-batches (chain-streams (:batches child))]
      (is (= 8 (count (set (map (comp :definition-id :drv) (conj scenarios child))))) "distinct definitions")
      (insert-definitions! ds (distinct (map (comp :definition-id :drv) (conj scenarios child))))
      (testing "events are valid, hash-chained and carry no values outside :variable/set"
        (doseq [{:keys [events]} (concat batches child-batches), e events]
          (is (ev/valid? (select-keys e (keys (dissoc e :data-json :data-salt :data-hash :prev-hash :hash))))
              (pr-str (:type e)))
          (is (nil? (codec/check-no-embedded-values e)))))
      (insert-events! ds kind (concat batches child-batches))
      (testing "incremental projection"
        (doseq [b (concat batches child-batches)]
          (jdbc/with-transaction [tx ds]
            (proj/project! tx (select-keys b [:run-id :events :state-after])))))
      (let [inc-dump (dump ds)
            waits-id (:run-id (:drv waits))
            whole-id (:run-id (:drv whole))]
        (testing "closing rows"
          (let [of (fn [t id k] (rows inc-dump t #(= id (k %))))
                cancel-id (:run-id (:drv cancel))]
            (is (seq (of :steps waits-id :run_id)))
            (is (every? #(false? (:open %)) (of :steps waits-id :run_id)))
            (is (= #{"completed"} (set (map :status (of :steps waits-id :run_id)))))
            (is (= #{"cancelled" "completed"} (set (map :status (of :steps cancel-id :run_id)))))
            (is (= "completed" (:status (first (of :runs waits-id :run_id)))))
            (is (= "terminated-externally" (:status (first (of :runs cancel-id :run_id)))))
            (is (every? nil? (map :state (rows inc-dump :runs #(false? (:open %))))))
            (is (some? (:state (first (of :runs (:run-id (:drv vars-open)) :run_id)))) "open run keeps its state")
            (is (empty? (of :runs whole-id :run_id)) "deleted run has no rows")
            (is (empty? (of :steps whole-id :run_id)))
            (is (empty? (of :tasks whole-id :run_id)))
            (is (every? #(and (false? (:open %)) (= "deleted" (:status %))) (of :tasks cancel-id :run_id)))
            (is (= (Instant/parse "2027-01-01T00:00:00Z") (:removal_at (first (of :runs waits-id :run_id)))))
            (is (= ["completed"] (distinct (map :status (of :tasks waits-id :run_id)))))
            (is (= "ann" (:owner (first (of :tasks waits-id :run_id)))) "delegation keeps the former assignee as owner")
            (is (nil? (:assignee (first (of :tasks waits-id :run_id)))))
            (is (= {"candidate" 3 "assignee" 2} (frequencies (map :role (get inc-dump :participants))))
                "candidates, plus the replaced assignees")
            (is (every? false? (map :open (get inc-dump :participants))))
            (is (= #{"resolved" "open"} (set (map :status (of :incidents waits-id :run_id))))
                "the called run's incident is still open")
            (is (= 2 (count (of :incidents waits-id :run_id))) "its own and its called run's")
            (is (= 1 (count (of :decisions waits-id :run_id))))
            (is (empty? (get inc-dump :jobs)) "every job is consumed or cancelled")
            (is (empty? (rows inc-dump :subscriptions (constantly true))) "every subscription ended with its step")))
        (testing "variables"
          (let [by (fn [run] (group-by :name (filter #(= (:run-id (:drv run)) (:run_id %)) (get inc-dump :variables))))]
            (is (every? #(false? (:open %)) (mapcat val (by vars))) "closed with the run")
            (is (= #{"created" "deleted"} (set (map :status (mapcat val (by vars))))))
            (is (= "deleted" (:status (first (get (by vars) "w")))))
            (is (seq (get (by vars-hid) "x")))
            (is (some #(and (:hidden %) (not (:open %))) (get (by vars-hid) "x")) "hidden while open stays hidden")
            (is (not-every? :hidden (get (by vars-hid) "x")) "later variables are not hidden")
            (is (empty? (get (by vars-del) "x")) "deleted history of a closed run is gone")
            (is (seq (get (by vars-del) "y")))
            (is (= [true true] (mapv :hidden (get (by vars-open) "x"))) "hidden while the run is open")
            (is (every? true? (map :open (get (by vars-open) "x"))))
            (is (= {"filename" "a.txt" "mime" "text/plain" "size" 3} (:meta (first (get (by vars) "f")))))
            (is (= "AQID" (:text_value (first (get (by vars) "blob")))))
            (is (= 1.5 (double (:num_value (first (get (by vars) "dd")))))))
          (testing "values are in the :variable/set events only"
            (is (empty? (filter #(and (not= :variable/set (:type %)) (not= :decision/evaluated (:type %))
                                      (seq (codec/embedded-values %)))
                                (mapcat :events (concat batches child-batches)))))))
        (testing "call activity link"
          (let [step (first (rows inc-dump :steps #(= (:run-id (:drv child)) (:called_run_id %))))]
            (is (= "callActivity" (:step_type step)))
            (is (= waits-id (:run_id step)))))
        (when (= :postgres kind)
          (testing "closed rows are in closed partitions"
            (doseq [t [:runs :steps :variables :tasks :participants :incidents]]
              (let [r (jdbc/execute! ds [(str "SELECT open, tableoid::regclass::text AS part FROM wf." (name t))]
                                     {:builder-fn rs/as-unqualified-lower-maps})]
                (is (every? (fn [{:keys [open part]}] (if open (re-find #"_open$" part) (re-find #"_\d{4}_\d{2}$" part))) r))))))
        (testing "rebuild everything gives identical rows"
          (let [r (proj/rebuild! ds {})]
            (is (pos? (:events r))))
          (is (nil? (dump-diff inc-dump (dump ds)))))
        (testing "rebuild is idempotent"
          (proj/rebuild! ds {})
          (is (nil? (dump-diff inc-dump (dump ds)))))
        (testing "rebuild one stream and one tree"
          (proj/rebuild! ds {:stream-id (:run-id (:drv waits))})
          (is (nil? (dump-diff inc-dump (dump ds))))
          (proj/rebuild! ds {:run-id (:run-id (:drv child))})
          (is (nil? (dump-diff inc-dump (dump ds))))
          (proj/rebuild! ds {:root-id waits-id})
          (is (nil? (dump-diff inc-dump (dump ds))))
          (proj/rebuild! ds {:stream-id (:run-id (:drv vars-del))})
          (is (nil? (dump-diff inc-dump (dump ds))))
          (proj/rebuild! ds {:stream-id (:run-id (:drv vars-hid))})
          (is (nil? (dump-diff inc-dump (dump ds)))))
        (testing "rebuild with the derived rows damaged"
          (jdbc/execute! ds ["DELETE FROM wf.steps"])
          (jdbc/execute! ds ["UPDATE wf.tasks SET assignee = 'zed'"])
          (proj/rebuild! ds {})
          (is (nil? (dump-diff inc-dump (dump ds)))))))))

(deftest projection-h2 (suite :h2))

(deftest ^:docker projection-postgres (suite :postgres))
