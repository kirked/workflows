;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.authz-test
  "Authorization predicates: for random rule sets, what wf.query returns on H2 and
   PostgreSQL equals the unfiltered rows that wf.authz/authorized? admits."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.authz :as authz]
            [wf.query :as q]
            [wf.query.integration-test :as it]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.sql Date)
           (java.time LocalDate ZoneOffset)
           (java.util UUID)))

(defn- u
  [n]
  (UUID. 0 n))
(def ^:private now (.atOffset (java.time.Instant/parse "2026-06-01T00:00:00Z") ZoneOffset/UTC))

(defn- ins!
  [ds table row]
  (#'it/ins! ds table row))

(defn- load-extra!
  [ds]
  (let [period (Date/valueOf (LocalDate/now))]
    (ins! ds "definitions" {:definition-id (u 16) :kind "requirements" :model-key "orders" :version 1
                            :deployment-id (u 2) :file-id (u 999)})
    ;; 84 is standalone, 85 closed
    (doseq [[n run d open] [[81 21 11 true] [82 22 12 true] [83 24 13 true] [84 nil nil true]
                            [85 25 12 false]]]
      (ins! ds "tasks" {:task-id (u n) :open open :period period :run-id (some-> run u)
                        :definition-id (some-> d u) :status "created" :created-at now}))
    (ins! ds "variables" {:variable-id (u 52) :open true :period period :run-id (u 22) :scope-id (u 82)
                          :task-id (u 82) :name "tv" :type "string" :text-value "x" :status "created"
                          :created-at now})
    (doseq [[n run d] [[91 21 11] [92 24 13] [93 nil 13]]]
      (ins! ds "jobs" {:job-id (u n) :kind "timer" :run-id (some-> run u) :definition-id (u d)
                       :priority 0 :retries 3 :suspended false :created-at now}))
    (doseq [[n run] [[95 21] [96 nil]]]
      (ins! ds "decisions" {:period period :decision-id (u n) :definition-id (u 15) :run-id (some-> run u)
                            :stream-id (u n) :seq 1 :evaluated-at now}))
    (doseq [[n run task] [[97 21 nil] [98 22 82] [99 nil 84]]]
      (ins! ds "notes" {:period period :note-id (u n) :kind "comment" :run-id (some-> run u)
                        :task-id (some-> task u) :created-at now}))))

;;; Expected visibility, written independently of wf.authz.mapping

(def ^:private pk
  {:deployment :deployment_id :process-definition :definition_id :definition :definition_id
   :process-instance :run_id :execution :step_id :variable-instance :variable_id
   :event-subscription :subscription_id :message-subscription :subscription_id
   :signal-subscription :subscription_id :task :task_id :incident :incident_id :job :job_id
   :decision :decision_id :note :note_id})

(defn- index
  [ds sql k]
  (into {} (map (juxt k identity))
        (jdbc/execute! ds [sql] {:builder-fn rs/as-unqualified-lower-maps})))

(defn- visible?
  [{:keys [defs runs tasks]} may? entity row]
  (let [key-of   (fn [d] (:model_key (defs d)))
        run-key  (fn [r] (key-of (:definition_id (runs r))))
        task-key (fn [t] (key-of (:definition_id (tasks t))))
        open?    (get row :open true)
        history  (fn [k] (may? :process-definition k :read-history))
        instance (fn [run k] (or (may? :process-instance run :read)
                                 (may? :process-definition k :read-instance)))]
    (case entity
      :deployment (may? :deployment (:deployment_id row) :read)
      (:process-definition :definition)
      (may? ({"process" :process-definition "decision" :decision-definition
              "requirements" :decision-requirements-definition} (:kind row "process"))
            (:model_key row) :read)
      (:process-instance :execution)
      (let [k (key-of (:definition_id row))]
        (if open? (instance (:run_id row) k) (history k)))
      :variable-instance
      (let [k (run-key (:run_id row))]
        (if open? (or (instance (:run_id row) k) (may? :task (:task_id row) :read)) (history k)))
      (:event-subscription :message-subscription :signal-subscription)
      (instance (:run_id row) (run-key (:run_id row)))
      :task
      (let [k (key-of (:definition_id row))]
        (if open?
          (or (may? :task (:task_id row) :read) (may? :process-definition k :read-task))
          (history k)))
      :incident
      (let [k (key-of (:definition_id row))]
        (if open? (instance (:run_id row) k) (history k)))
      :job (instance (:run_id row) (key-of (:definition_id row)))
      :decision (may? :decision-definition (key-of (:definition_id row)) :read-history)
      :note
      (let [{t :task_id r :run_id} row]
        (boolean
         (or (and t (or (may? :task t :read) (may? :process-definition (task-key t) :read-task)))
             (and r (instance r (run-key r)))))))))

(def ^:private unfiltered
  {:deployment "SELECT * FROM wf.deployments"
   :process-definition "SELECT * FROM wf.definitions WHERE kind = 'process' AND NOT hidden"
   :definition "SELECT * FROM wf.definitions WHERE NOT hidden"
   :process-instance "SELECT * FROM wf.runs"
   :execution "SELECT * FROM wf.steps"
   :variable-instance "SELECT * FROM wf.variables WHERE status = 'created'"
   :event-subscription "SELECT * FROM wf.subscriptions"
   :message-subscription "SELECT * FROM wf.subscriptions WHERE kind = 'message'"
   :signal-subscription "SELECT * FROM wf.subscriptions WHERE kind = 'signal'"
   :task "SELECT * FROM wf.tasks"
   :incident "SELECT * FROM wf.incidents"
   :job "SELECT * FROM wf.jobs"
   :decision "SELECT * FROM wf.decisions"
   :note "SELECT * FROM wf.notes"})

;;; Random rules over the ids in the data

(def ^:private ids
  {:process-definition ["invoice" "orders" "old" "nothing"]
   :decision-definition ["invoice"]
   :decision-requirements-definition ["orders"]
   :process-instance (mapv #(str (u %)) [21 22 23 24 25 26])
   :task (conj (mapv #(str (u %)) [81 82 83 84 85]) "not-a-uuid")
   :deployment (mapv #(str (u %)) [1 2 3])})

(def ^:private perms
  {:process-definition [:read :read-instance :read-history :read-task]
   :decision-definition [:read :read-history]})

(def ^:private gen-rule
  (gen/let [resource (gen/elements (keys ids))
            type     (gen/frequency [[4 (gen/return :grant)] [2 (gen/return :revoke)]
                                     [1 (gen/return :global)]])
            who      (if (= :global type)
                       (gen/return {:user-id "*"})
                       (gen/elements [{:user-id "kim"} {:group-id "a"} {:group-id "b"} {:user-id "lee"}]))
            id       (gen/frequency [[2 (gen/return "*")] [3 (gen/elements (ids resource))]])
            ps       (gen/not-empty (gen/vector (gen/elements (conj (get perms resource [:read]) :all)) 1 3))]
    (merge {:type type :resource-type (authz/resource-type resource) :resource-id id
            :permissions (set ps)}
           who)))

(def ^:private gen-rules (gen/vector gen-rule 0 25))

(def ^:private principal {:user-id "kim" :groups ["a" "b"]})

(defn- check!
  [ds eng facts rows rules]
  (vec
   (for [entity (keys unfiltered)
         open (if (#{:process-instance :execution :variable-instance :task :incident} entity)
                [true false :any]
                [:any])
         :let [may?     (fn [resource id permission]
                          (authz/authorized? rules principal (authz/resource-type resource)
                                             id permission))
               all      (filter #(or (= :any open) (= open (:open %))) (rows entity))
               expected (into #{} (comp (filter #(visible? facts may? entity %))
                                        (map (comp str (pk entity))))
                              all)
               spec     (cond-> {:entity entity :style :native :limit 1000
                                 :authz {:principal principal :rules rules}}
                          (not= :any open) (assoc :open open)
                          (= :any open) (assoc :open :any))
               k        (keyword (str/replace (name (pk entity)) "_" "-"))
               got      (into #{} (map (comp str k)) (:items (q/fetch! ds eng spec)))
               n        (q/count! ds eng spec)]
         :when (not (and (= expected got) (= (count expected) n)))]
     {:entity entity :open open :expected expected :got got :count n :rules rules})))

(defn- run-kind
  [kind]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open cfg)]
        (migrate/migrate! kind ds)
        (#'it/load-data! ds kind)
        (load-extra! ds)
        (let [eng   (q/engine kind)
              facts {:defs (index ds "SELECT * FROM wf.definitions" :definition_id)
                     :runs (index ds "SELECT * FROM wf.runs" :run_id)
                     :tasks (index ds "SELECT * FROM wf.tasks" :task_id)}
              rows  (update-vals unfiltered
                                 #(jdbc/execute! ds [%] {:builder-fn rs/as-unqualified-lower-maps}))
              ;; same sets on both databases
              sets  (mapv (fn [seed] (gen/generate gen-rules 30 seed)) (range 150))
              failures (into [] (comp (mapcat #(check! ds eng facts rows %)) (take 3)) sets)]
          (is (every? seq (vals rows)))
          (is (empty? failures) (str kind))
          ;; one parameter however many ids; H2 caps an array at 65536
          (let [many (for [n (range 65000)]
                       {:type :grant :user-id "kim" :resource-type 7 :resource-id (str (u (+ 81 n)))
                        :permissions #{:read}})]
            (is (= 4 (q/count! ds eng {:entity :task :authz {:principal principal :rules many}}))))))
      (finally (stop)))))

(deftest predicates-agree-with-authorized
  (doseq [kind (test-db/kinds)]
    (run-kind kind)))
