;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.import-test
  "Runs are driven to each wait state in Camunda 7.24, imported, and finished in both engines; the
   imported run must take the same path and end with the same variables as the one left in Camunda
   (DESIGN 11, IMPL Phase 11). Needs Docker: Camunda runs in a container on a PostgreSQL one."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.import.camunda :as cam]
            [wf.import.core :as core]
            [wf.import.ids :as ids]
            [wf.import.source :as source]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)))

(def ^:private models
  ["imp-user" "imp-ext" "imp-timer" "imp-boundary" "imp-catch" "imp-async" "imp-sub" "imp-mi"
   "imp-call" "imp-callee" "imp-gw" "imp-wait" "imp-incl" "imp-comp" "imp-micomp"
   "imp-compesp" "imp-tx"])

;; :key process key, :vars start variables, :before actions in Camunda before the import,
;; :after actions in both engines afterwards, :watch the steps whose visits are compared (not
;; gateways nor events already armed at import: Camunda counts them again when they fire)
(def ^:private scenarios
  [{:id "user" :key "impUser" :vars {"x" 1} :after [[:task "ut"]] :watch #{"ut" "e"}}
   {:id "ext" :key "impExt" :before [[:lock "imp-a" "w1"]]
    :after [[:ext "imp-a" "w1"] [:ext "imp-b"]] :watch #{"a" "b"}}
   {:id "timer-join" :key "impTimer" :before [[:task "ut"]]
    :after [[:timer "t1"] [:ext "imp-after"]] :watch #{"t1" "after"}}
   {:id "boundary-message" :key "impBoundary"
    :after [[:message "imp-bm"] [:ext "imp-note"] [:task "ut"]] :watch #{"note" "ut"}}
   {:id "boundary-timer" :key "impBoundary"
    :after [[:timer "bt"] [:ext "imp-esc"]] :watch #{"esc" "ut"}}
   {:id "catch" :key "impCatch"
    :after [[:message "imp-m1"] [:message "imp-m2"] [:signal "imp-s1"]] :watch #{"rt" "mc" "sc"}}
   {:id "async-before" :key "impAsync" :after [[:async "a1"] [:async "a2"] [:ext "imp-aw"]]
    :watch #{"a2" "w"}}
   {:id "async-after" :key "impAsync" :before [[:async "a1"]]
    :after [[:async "a2"] [:ext "imp-aw"]] :watch #{"a2" "w"}}
   {:id "sub" :key "impSub" :after [[:ext "imp-sa"]] :watch #{"ea" "sub" "e"}}
   {:id "sub-timer" :key "impSub" :after [[:timer "bt"] [:ext "imp-late"]] :watch #{"late"}}
   {:id "mi" :key "impMi"
    :before [[:ext "imp-mp"]]
    :after [[:ext "imp-mp"] [:ext "imp-mp"] [:task "ms"] [:task "ms"] [:task "ms"]]
    :watch #{"mp" "ms"}}
   {:id "call" :key "impCall" :vars {"x" 3} :after [[:task "ut"] [:ext "imp-after-call"]]
    :watch #{"ut" "w" "ca"}}
   {:id "gateway-timer" :key "impGw" :after [[:timer "gt"] [:ext "imp-et"]] :watch #{"et"}}
   {:id "gateway-message" :key "impGw" :after [[:message "imp-m4"] [:ext "imp-em"]]
    :watch #{"em"}}
   {:id "incident" :key "impWait" :before [[:lock "imp-w" "w3"] [:fail "imp-w" "w3"]]
    :after [[:ext "imp-w" "w3"]] :watch #{"a"}}
   ;; inclusive join waiting with tokens partly arrived; x = 2 gives three branches, 1 gives two
   {:id "incl-1-of-3" :key "impIncl" :vars {"x" 2} :before [[:ext "imp-ib"]]
    :after [[:ext "imp-ia"] [:ext "imp-ic"] [:ext "imp-iafter"]] :watch #{"ia" "ic" "iafter"}}
   {:id "incl-2-of-3" :key "impIncl" :vars {"x" 2} :before [[:ext "imp-ib"] [:ext "imp-ic"]]
    :after [[:ext "imp-ia"] [:ext "imp-iafter"]] :watch #{"ia" "iafter"}}
   {:id "incl-1-of-2" :key "impIncl" :vars {"x" 1} :before [[:ext "imp-ia"]]
    :after [[:ext "imp-ib"] [:ext "imp-iafter"]] :watch #{"ib" "iafter"}}
   ;; completed compensable activities and scopes, then a throw and a transaction cancel
   {:id "comp-throw" :key "impComp" :order? true
    :before [[:ext "imp-ca"] [:ext "imp-cb"] [:ext "imp-cc"]]
    :after [[:ext "imp-cw"] [:ext "imp-uc"] [:ext "imp-ub"] [:ext "imp-ua"] [:ext "imp-cafter"]]
    :watch #{"ua" "ub" "uc" "cafter"}}
   {:id "comp-before-scope" :key "impComp" :order? true
    :before [[:ext "imp-ca"] [:ext "imp-cb"]]
    :after [[:ext "imp-cc"] [:ext "imp-cw"] [:ext "imp-uc"] [:ext "imp-ub"] [:ext "imp-ua"]
            [:ext "imp-cafter"]]
    :watch #{"ua" "ub" "uc" "cafter"}}
   {:id "comp-mi" :key "impMiComp" :order? true :before [[:ext "imp-m"] [:ext "imp-m"]]
    :after [[:ext "imp-w"] [:ext "imp-um"] [:ext "imp-um"] [:ext "imp-z"]]
    :watch #{"um" "z"}}
   {:id "comp-esp" :key "impCompEsp" :order? true :before [[:ext "imp-in"]]
    :after [[:ext "imp-w"] [:ext "imp-h"] [:ext "imp-z"]] :watch #{"h" "z"}}
   {:id "tx-cancel" :key "impTx" :vars {"no" true} :order? true
    :before [[:ext "imp-ta"] [:ext "imp-tb"]]
    :after [[:ext "imp-tc"] [:ext "imp-tub"] [:ext "imp-tua"] [:ext "imp-bad"]]
    :watch #{"tua" "tub" "bad" "good" "utx"}}
   {:id "tx-done-then-throw" :key "impTx" :vars {"no" false} :order? true
    :before [[:ext "imp-ta"] [:ext "imp-tb"] [:ext "imp-tc"]]
    :after [[:ext "imp-good"] [:ext "imp-tub"] [:ext "imp-tua"] [:ext "imp-utx"] [:ext "imp-tafter"]]
    :watch #{"tua" "tub" "utx" "tafter"}}])

;;; Camunda side

(defn- tree
  [c run]
  (into [run] (map :id) (cam/req c :get (str "/process-instance?superProcessInstance=" run))))

(def ^:private tree-ids tree)

(defn- external
  [c run topic]
  (first (filter #(= topic (:topicName %))
                 (mapcat #(cam/req c :get (str "/external-task?processInstanceId=" %)) (tree c run)))))

(defn- job-at
  [c run step kind]
  (first (for [r (tree c run)
               j (cam/req c :get (str "/job?processInstanceId=" r "&" (if (= kind :timer) "timers=true" "messages=true")))
               :let [d (cam/req c :get (str "/job-definition/" (:jobDefinitionId j)))]
               :when (= step (:activityId d))]
           j)))

(defn- camunda-act!
  [c run [op a b]]
  (case op
    :lock (let [x (external c run a)]
            (cam/req c :post (str "/external-task/" (:id x) "/lock") {:workerId b :lockDuration 3600000}))
    :fail (let [x (external c run a)]
            (cam/req c :post (str "/external-task/" (:id x) "/failure")
                     {:workerId b :errorMessage "boom" :errorDetails "d" :retries 0 :retryTimeout 0}))
    :ext (let [x (external c run a)
               worker (or b "w")]
           (when-not (:workerId x)
             (cam/req c :post (str "/external-task/" (:id x) "/lock") {:workerId worker :lockDuration 3600000}))
           (cam/complete-external! c (:id x) worker {}))
    :task (let [t (first (filter #(= a (:taskDefinitionKey %)) (mapcat #(cam/tasks c %) (tree c run))))]
            (cam/complete-task! c (:id t) {}))
    :timer (cam/execute-job! c (:id (job-at c run a :timer)))
    :async (cam/execute-job! c (:id (job-at c run a :async)))
    :message (cam/req c :post "/message" {:messageName a :processInstanceId run})
    :signal (cam/req c :post "/signal" {:name a :executionId nil})))

(defn- camunda-vars
  [c run]
  (into {} (map (fn [v] [(:name v) (:value v)]))
        (cam/req c :get (str "/history/variable-instance?processInstanceId=" run))))

(defn- camunda-visits
  [c run known watch]
  (->> (mapcat #(cam/req c :get (str "/history/activity-instance?processInstanceId=" %)) (tree c run))
       (remove #(known (:id %)))
       (map :activityId)
       (filter watch)
       frequencies))

(defn- camunda-subscriptions
  "Handler (or scope) ids of the compensation subscriptions of a run, oldest first."
  [src run]
  (mapv :activity-id
        (source/rows src "SELECT ACTIVITY_ID_ FROM {ACT_RU_EVENT_SUBSCR}
                          WHERE PROC_INST_ID_ = ? AND EVENT_TYPE_ = 'compensate' ORDER BY CREATED_, ID_"
                     run)))

(defn- camunda-known
  [c run]
  (into #{} (map :id) (mapcat #(cam/req c :get (str "/history/activity-instance?processInstanceId=" %)) (tree c run))))

;;; Target side

(defn- q*
  [ds sql ps]
  (jdbc/execute! ds (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- q
  [ds sql & ps]
  (q* ds sql ps))

(defn- run-step!
  [command run-id step-id & [vars]]
  (cmd/execute! command run-id (cond-> {:type :step/complete :step-id step-id}
                                 vars (assoc :variables vars))))

(defn- in-tree
  "Rows of `table` in the runs of the tree, with the extra condition and its parameters."
  [ds table cols tree extra & params]
  (q* ds (str "SELECT " cols " FROM wf." table " WHERE run_id IN (" (str/join "," (repeat (count tree) "?")) ") AND " extra)
      (into (vec tree) params)))

(defn- wf-act!
  [{:keys [ds command]} tree [op a]]
  (let [root (first tree)]
    (case op
      (:lock :fail) nil
      :ext (let [j (first (in-tree ds "jobs" "run_id, step_id" tree "kind = 'external' AND topic = ?" a))]
             (run-step! command (:run_id j) (:step_id j)))
      :task (let [t (first (in-tree ds "tasks" "run_id, task_id" tree "open AND process_step_id = ?" a))]
              (cmd/execute! command (:run_id t) {:type :task/complete :task-id (:task_id t)}))
      :timer (let [j (first (in-tree ds "jobs" "run_id, job_id" tree "kind = 'timer' AND process_step_id = ?" a))]
               (cmd/execute! command (:run_id j) {:type :timer/fire :job-id (:job_id j)}))
      :async (let [j (first (in-tree ds "jobs" "run_id, job_id" tree "kind = 'async' AND process_step_id = ?" a))]
               (cmd/execute! command (:run_id j) {:type :job/execute :job-id (:job_id j)}))
      :message (cmd/execute! command root {:type :message/correlate :name a})
      :signal (cmd/execute! command root {:type :signal/deliver :name a}))))

(defn- plain
  [type text num]
  (cond (= "boolean" type) (str (= 1M num))
        num (str (long num))
        :else text))

(defn- wf-vars
  [ds run]
  (->> (q ds "SELECT name, type, text_value, num_value, created_at FROM wf.variables WHERE run_id = ? AND scope_id = ? AND NOT hidden ORDER BY created_at" run run)
       (reduce (fn [m {:keys [name type text_value num_value]}] (assoc m name (plain type text_value num_value))) {})))

(defn- norm
  [v]
  (cond (number? v) (str (long v)) (boolean? v) (str v) :else (when v (str v))))

(defn- comparable
  "Process-level variables by name, without the loop bookkeeping and the locals of compensated
   scopes that Camunda keeps in history."
  [m]
  (into (sorted-map) (map (fn [[k v]] [k (norm v)]))
        (apply dissoc m ["nrOfInstances" "nrOfActiveInstances" "nrOfCompletedInstances" "loopCounter"
                         "lv" "seen"])))

(defn- run-events
  [{:keys [ds kind]} rid]
  (let [store (events/store kind)
        {:keys [period]} (events/find-run store ds rid)]
    (events/stream-events store ds period rid)))

(defn- wf-subscriptions
  [t rid]
  (->> (run-events t rid)
       (filter #(= :compensation/subscribed (:type %)))
       (mapv #(get-in % [:data :process-step]))))

(defn- wf-counts
  [t tree]
  (into {} (map (fn [r] [r (count (run-events t r))])) tree))

(defn- wf-visits
  [t tree since watch]
  (->> tree
       (mapcat (fn [rid] (drop (get since rid 0) (run-events t rid))))
       (filter #(= :step/started (:type %)))
       (map #(get-in % [:data :process-step]))
       (filter watch)
       frequencies))

;;; Environment

(defn- service-ds
  ^HikariDataSource [cfg]
  (if (= :postgres (:db/kind cfg))
    (let [c (HikariConfig.)]
      (.setJdbcUrl c (:db/url cfg))
      (.setUsername c (:db/user cfg))
      (.setPassword c (:db/password cfg))
      (.setMaximumPoolSize c 8)
      (.setConnectionInitSql c "SET ROLE wf_service")
      (HikariDataSource. c))
    (datasource/open (assoc cfg :db/pool {:max-size 8}))))

(defn- with-target
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (service-ds cfg)]
          (f {:kind kind :ds ds
              :command (cmd/service {:ds ds :kind kind :project! proj/project!
                                     :load-model (deploy/model-loader kind)})})))
      (finally (stop)))))

(defn- start-scenarios!
  [c]
  (cam/deploy! c "imp" (for [m models] [(str m ".bpmn") (str "test/models/import/" m ".bpmn")]))
  (into {} (for [s scenarios
                 :let [run (:id (cam/start-run c (:key s) (:vars s) (:id s)))]]
             (do (doseq [a (:before s)] (camunda-act! c run a))
                 [(:id s) run]))))

(deftest ^:docker running-instances-continue-as-in-camunda
  (when (cam/docker?)
    (let [c (cam/start!)]
      (try
        (let [src (source/open (:jdbc c))]
          (doseq [kind (test-db/kinds)]
            (testing (name kind)
              (with-target kind
                (fn [t]
                  (let [runs (start-scenarios! c)
                        known (into {} (map (fn [[id run]] [id (camunda-known c run)])) runs)
                        orders (into {} (for [s scenarios :when (:order? s)]
                                          [(:id s) (camunda-subscriptions src (get runs (:id s)))]))
                        cfg {:ds (:ds t) :kind kind :source src}
                        report (core/import-scope! cfg :running)]
                    (is (empty? (get-in report [:running :skipped-runs])) (pr-str report))
                    (is (empty? (filter (comp #{:compensation :wait :join :subscription}
                                              :what)
                                        (get-in report [:running :skipped])))
                        "no wait left out")
                    (core/activate! cfg)
                    (doseq [s scenarios
                            :let [cid (get runs (:id s))
                                  rid (ids/uuid cid)
                                  tree (mapv ids/uuid (tree-ids c cid))
                                  since (wf-counts t tree)]]
                      (testing (:id s)
                        (when (:order? s)
                          (is (seq (get orders (:id s))))
                          (is (= (get orders (:id s)) (wf-subscriptions t rid))
                              "compensation subscriptions in order"))
                        (doseq [a (:after s)]
                          (try (wf-act! t tree a)
                               (catch Exception e (throw (ex-info (str (:id s) " " (pr-str a)) {} e)))))
                        (doseq [a (:after s)] (camunda-act! c cid a))
                        (let [c-v (camunda-vars c cid)
                              c-p (camunda-visits c cid (get known (:id s)) (:watch s))]
                          (is (= (comparable c-v) (comparable (wf-vars (:ds t) rid)))
                              "variables")
                          (is (= c-p (wf-visits t tree since (:watch s))) "path"))))))))))
        (finally ((:stop c)))))))
