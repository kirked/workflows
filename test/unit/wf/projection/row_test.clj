;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.projection.row-test
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :as s]
            [wf.engine.driver :as d]
            [wf.projection.row :as row]
            [wf.schema.state :as state])
  (:import (java.time Instant)
           (java.util UUID)))

(def at (Instant/parse "2026-03-04T05:06:07Z"))
(def run (UUID. 1 1))
(def ctx {:run-id run :root-id run :definition-id (UUID. 1 2) :period (row/month-start at)})
(defn id
  [n]
  (UUID. 2 n))

(defn ev
  [t data & {:as more}]
  (merge {:type t :data data :at at :seq 5 :stream/kind :run :stream/id run :actor "ann"} more))

(defn ops
  [e]
  (row/project-event ctx e))
(defn names
  [os]
  (mapv first os))

(deftest period
  (is (= (java.time.LocalDate/of 2026 3 1) (row/month-start at)))
  (is (= (java.time.LocalDate/of 2026 12 1) (row/month-start (Instant/parse "2026-12-31T23:59:59Z")))))

(deftest value-columns
  (let [vc row/value-columns]
    (is (= {:type "boolean" :num-value 1M} (select-keys (vc {:type :boolean :value true}) [:type :num-value])))
    (is (= 0M (:num-value (vc {:type :boolean :value false}))))
    (is (= 42M (:num-value (vc {:type :long :value 42}))))
    (is (= 1.5M (:num-value (vc {:type :double :value 1.5}))))
    (is (= "hi" (:text-value (vc {:type :string :value "hi"}))))
    (is (= (bigdec (.toEpochMilli at)) (:num-value (vc {:type :date :value at}))))
    (is (= "AQID" (:text-value (vc {:type :bytes :value (byte-array [1 2 3])}))))
    (testing "file keeps its reference and descriptive fields in meta"
      (let [c (vc {:type :file :filename "a" :mime "text/plain" :ref (id 9) :size 3})]
        (is (= (id 9) (:file-id c)))
        (is (= {"filename" "a" "mime" "text/plain" "size" 3} (json/read-json (:meta c))))))
    (testing "json text is canonical unless the original text was given"
      (is (= "{\"a\":1,\"b\":[2]}" (:text-value (vc {:type :json :value {:b [2] :a 1}}))))
      (is (= "{ \"b\": 1 }" (:text-value (vc {:type :json :value {:b 1} :raw "{ \"b\": 1 }"})))))
    (is (= "<a/>" (:text-value (vc {:type :xml :value "<a/>"}))))
    (is (= "{\"class\":\"X\",\"format\":\"f\"}"
           (:meta (vc {:type :object :format "f" :class "X" :raw "r"}))))
    (is (every? nil? (vals (dissoc (vc {:type :null :value nil}) :type))))))

(deftest run-status-mapping
  (is (= ["completed" "terminated-externally" "terminated-internally"]
         (map row/run-status [:completed :canceled :failed]))))

(deftest run-started
  (let [parent (id 7) step (id 8)]
    (testing "root run"
      (let [[[n p] & more] (ops (ev :run/started {:definition-id (id 1) :root-id run :business-key "bk"}))]
        (is (= :insert-run n))
        (is (= {:run-id run :root-id run :parent-id nil :business-key "bk" :restarted-from nil :started-by "ann" :seq 5
                :period (java.time.LocalDate/of 2026 3 1) :definition-id (id 1) :started-at at}
               p))
        (is (empty? more))))
    (testing "called run links the calling step"
      (let [os (ops (ev :run/started {:definition-id (id 1) :root-id parent
                                      :parent {:run-id parent :step-id step}}))]
        (is (= [:insert-run :link-call-step] (names os)))
        (is (= {:step-id step :called-run-id run} (second (second os))))
        (is (= parent (get-in os [0 1 :parent-id])))))))

(deftest run-ended
  (let [os (ops (ev :run/ended {:status :canceled :reason "x"}))]
    (is (= :close-run (ffirst os)))
    (is (= "terminated-externally" (:status (second (first os)))))
    (is (= #{:close-run-steps :close-run-variables :close-run-participants :close-run-tasks
             :close-run-incidents :delete-run-jobs :delete-run-subscriptions}
           (set (rest (names os)))))
    (testing "an incident open at the end is resolved on completion, deleted otherwise"
      (is (= "resolved" (:status (second (first (filter #(= :close-run-incidents (first %))
                                                        (ops (ev :run/ended {:status :completed}))))))))
      (is (= "deleted" (:status (second (first (filter #(= :close-run-incidents (first %)) os)))))))))

(deftest steps
  (let [sid (id 3)]
    (testing "a step directly under the run has no parent step"
      (let [os (ops (ev :step/started {:step-id sid :process-step "t" :scope run}))]
        (is (nil? (get-in os [0 1 :parent-id])))
        (is (= "activity" (get-in os [0 1 :step-type])))
        (is (= :set-run-start-step (first (second os))))))
    (testing "a step in a subprocess has the subprocess step as parent"
      (is (= (id 4) (get-in (ops (ev :step/started {:step-id sid :process-step "t" :scope (id 4)})) [0 1 :parent-id]))))
    (testing "the step type hook"
      (binding [row/*step-type* (fn [_ ps] (when (= "t" ps) "userTask"))]
        (is (= "userTask" (get-in (ops (ev :step/started {:step-id sid :process-step "t" :scope run})) [0 1 :step-type])))))
    (testing "completion and cancellation close the step and what hangs on it"
      (let [done (ops (ev :step/completed {:step-id sid :process-step "t"}))
            cancel (ops (ev :step/cancelled {:step-id sid :process-step "t" :reason :interrupted}))]
        (is (= (names done) (names cancel)))
        (is (= #{:close-step :close-scope-variables :close-step-task-variables :close-step-participants :close-step-task
                 :close-step-incidents :delete-step-jobs :delete-step-subscriptions}
               (set (names done))))
        (is (= ["completed" "cancelled"] (map #(get-in % [0 1 :status]) [done cancel])))
        (is (= ["completed" "deleted"] (map #(get-in % [4 1 :status]) [done cancel])))
        (is (= "interrupted" (get-in cancel [4 1 :end-reason])))))))

(deftest variables
  (let [data {:name "x" :scope run :value {:type :integer :value 3}}
        [[n p]] (ops (ev :variable/set data))
        [[_ p2]] (ops (ev :variable/set (assoc data :replaces 5) :seq 9))]
    (is (= :upsert-variable n))
    (is (= {:type "integer" :num-value 3M :scope-id run :step-id nil :name "x"} (select-keys p [:type :num-value :scope-id :step-id :name])))
    (testing "a step scope sets step_id"
      (is (= (id 4) (:step-id (second (first (ops (ev :variable/set (assoc data :scope (id 4))))))))))
    (testing "id is stable for the same event and differs by seq"
      (is (= (:variable-id p) (:variable-id (second (first (ops (ev :variable/set data)))))))
      (is (not= (:variable-id p) (:variable-id p2))))
    (is (= [[:remove-variable {:scope-id run :name "x"}]]
           (ops (ev :variable/removed {:name "x" :scope run :set-seq 5}))))))

(deftest tasks
  (let [t (id 5) step (id 6)
        os (ops (ev :task/created {:task-id t :step-id step :process-step "ut" :name "Approve"
                                   :candidate-users ["u1"] :candidate-groups ["g1" "g2"]}))]
    (is (= [:insert-task :set-step-task :insert-participant :insert-participant :insert-participant] (names os)))
    (is (= 50 (get-in os [0 1 :priority])) "default priority")
    (is (= [["u1" nil] [nil "g1"] [nil "g2"]] (mapv (fn [[_ p]] [(:user-id p) (:group-id p)]) (drop 2 os))))
    (is (= 3 (count (set (map #(:participant-id (second %)) (drop 2 os))))))
    (testing "claim, delegate and unclaim"
      (let [claim (ops (ev :task/assigned {:task-id t :assignee "bob" :action :claim}))
            deleg (ops (ev :task/assigned {:task-id t :assignee "bob" :action :delegate}))
            unclaim (ops (ev :task/assigned {:task-id t :assignee nil :action :unclaim}))]
        (is (= [:insert-former-assignee-if-changed :set-task-assignee] (names claim)))
        (is (= [:insert-former-assignee-if-changed :set-task-delegate] (names deleg)))
        (is (= [:insert-former-assignee :set-task-assignee] (names unclaim)))))))

(deftest waits
  (let [step (id 6) job (id 7)]
    (is (= ["timer" "async" "external"]
           (map #(get-in (ops (ev :job/created {:job-id job :step-id step :kind %})) [0 1 :kind])
                [:timer :async :external-task])))
    (is (= [:insert-job :set-step-type] (names (ops (ev :job/created {:job-id job :step-id step :kind :external-task :topic "t"})))))
    (is (= [:fail-job] (names (ops (ev :job/failed {:job-id job :retries 1})))))
    (is (= [:release-step :delete-job] (names (ops (ev :job/completed {:job-id job})))))
    (testing "subscription kinds"
      (is (= "condition" (get-in (ops (ev :subscription/opened {:subscription-id job :step-id step :kind :conditional})) [0 1 :kind])))
      (is (= "message" (get-in (ops (ev :subscription/opened {:subscription-id job :step-id step :kind :message :name "m"})) [0 1 :kind])))
      (is (empty? (ops (ev :subscription/opened {:subscription-id job :step-id step :kind :timer})))))))

(deftest incidents
  (let [os (ops (ev :incident/raised {:incident-id (id 1) :step-id (id 2) :kind :failed-job :job-id (id 3) :message "m"}))]
    (is (= "failedJob" (get-in os [0 1 :type])))
    (is (= (str (id 3)) (get-in os [0 1 :configuration]))))
  (is (= "deleted" (get-in (ops (ev :incident/resolved {:incident-id (id 1) :reason :deleted})) [0 1 :status])))
  (is (= "resolved" (get-in (ops (ev :incident/resolved {:incident-id (id 1)})) [0 1 :status]))))

(deftest history
  (is (= [[:set-tree-removal {:run-id run :period (row/month-start at) :removal-at at}]]
         (ops (ev :history/removal-time-set {:removal-time at}))))
  (is (= [[:delete-history {:target-stream-id run :seqs [3 4]}]]
         (ops (ev :history/deleted {:target-stream-id run :mode :hide :seqs [3 4]})))))

(deftest imported-runs-are-held-until-activated
  (is (= [[:set-run-held {:run-id run :held true}] [:set-run-jobs-held {:run-id run :held true}]]
         (ops (ev :run/imported {:source "camunda7" :source-id "x"}))))
  (is (= [[:set-run-held {:run-id run :held false}] [:set-run-jobs-held {:run-id run :held false}]]
         (ops (ev :run/import-activated {:source "camunda7"})))))

(deftest events-without-a-row-are-ignored
  (doseq [t [:flow/taken :run/modified :operation/annotated :stream/purged]]
    (is (= [] (ops {:type t :data {} :at at})) (str t))))

(deftest every-event-the-engine-emits-maps-to-known-statements
  (let [drv (s/start "waits")
        stmts (set (map second (re-seq #"-- :name (\S+)" (slurp (io/resource "sql/common/projection.sql")))))
        special #{:upsert-variable :upsert-identity :upsert-rule :delete-history :migrate-open-rows}]
    (doseq [t ["ut" "rt" "timer" "msg" "sig"]] (d/complete! drv (first (d/waiting drv t))))
    (let [c (assoc ctx :run-id (:run-id drv) :root-id (:run-id drv))]
      (doseq [e (d/events drv)
              [n _] (remove nil? (row/project-event c e))]
        (is (or (special n) (stmts (name n))) (str n))))))

(deftest ctx-follows-migration
  (is (= (id 9) (:definition-id (row/next-ctx ctx (ev :run/migrated {:from-definition-id (id 1) :to-definition-id (id 9) :mapping {}}))))))

(deftest state-json
  (let [st (state/initial run (id 1))]
    (is (string? (row/state->json st)))
    (is (nil? (row/state->json (assoc st :run/status :completed))))
    (is (nil? (row/state->json nil)))
    (testing "key order does not matter"
      (is (= (row/canonical-json {:b 1 :a {:d 1 :c 2}}) (row/canonical-json (into (sorted-map) {:a {:c 2 :d 1} :b 1})))))))

(deftest deployments-and-definitions
  (let [dep (id 20) def-id (id 21)
        e (fn [kind id t data] {:type t :data data :at at :seq 1 :stream/kind kind :stream/id id})]
    (testing "deployment"
      (is (= [[:upsert-deployment {:deployment-id dep :name "d" :source "s" :created-at at}]]
             (row/project-event {} (e :deployment dep :deployment/created
                                      {:name "d" :source "s" :resources []}))))
      (is (= [[:delete-deployment {:deployment-id dep}]]
             (row/project-event {} (e :deployment dep :deployment/deleted {:cascade false :mode :hide})))))
    (testing "definition"
      (let [[[op p]] (row/project-event
                      {} (e :definition def-id :definition/created
                            {:kind :decision :key "k" :version 2 :deployment-id dep :file-id (id 22)
                             :sha256 "x" :suspended true}))]
        (is (= :upsert-definition op))
        (is (= {:definition-id def-id :kind "decision" :model-key "k" :version 2 :deployment-id dep
                :file-id (id 22) :suspended true :startable true :name nil :category nil
                :version-tag nil :parent-id nil :time-to-live nil}
               p)))
      (is (= [[:hide-definition {:definition-id def-id}]]
             (row/project-event {} (e :definition def-id :definition/hidden {:deployment-id dep})))))))
