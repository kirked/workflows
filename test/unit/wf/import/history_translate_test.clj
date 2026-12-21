;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.history-translate-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.import.history :as hist]
            [wf.import.ids :as ids]
            [wf.schema.event :as ev]
            [wf.system :as system])
  (:import (java.time Instant)))

(defn- t
  [s]
  (Instant/parse (str "2026-03-01T10:00:" s "Z")))

(defn- thrown-selection
  [text]
  (try (hist/parse-selection text) nil
       (catch clojure.lang.ExceptionInfo e (when (= :import/selection (:type (ex-data e))) (ex-message e)))))

(deftest selection
  (testing "a valid selection"
    (let [s (hist/parse-selection
             "{:history [{:definitions [\"a\"] :from \"2026-01-01\" :to \"2026-02-01T00:00:00Z\"} {:state :running}]
               :rate {:rows-per-second 100 :pause-when {:command-p99-ms 50}}}")]
      (is (= [:finished :running] (mapv :state (:history s))))
      (is (= (Instant/parse "2026-01-01T00:00:00Z") (get-in s [:history 0 :from])))
      (is (= 100 (get-in s [:rate :rows-per-second])))))
  (testing "the stored form reads back"
    (let [stored {:history [{:state "finished" :definitions ["a"] :from "2026-01-01T00:00:00Z"}]}]
      (is (= :finished (get-in (hist/parse-selection stored) [:history 0 :state])))))
  (testing "bad selections are refused with a reason"
    (is (re-find #"does not parse" (thrown-selection "{:history [")))
    (is (re-find #"non-empty" (thrown-selection "{:history []}")))
    (is (re-find #"unknown selection key" (thrown-selection "{:history [{}] :speed 1}")))
    (is (re-find #"unknown selection entry key" (thrown-selection "{:history [{:since 1}]}")))
    (is (re-find #"state must be" (thrown-selection "{:history [{:state :open}]}")))
    (is (re-find #"bad time" (thrown-selection "{:history [{:from \"soon\"}]}")))
    (is (re-find #"positive" (thrown-selection "{:history [{}] :rate {:rows-per-second 0}}")))
    (is (re-find #"p99" (thrown-selection "{:history [{}] :rate {:pause-when {:command-p99-ms 0}}}")))))

(def ^:private run-id (ids/uuid "p1"))
(def ^:private root-id (ids/uuid "p1"))
(def ^:private def-id (ids/uuid "def"))

(defn- ai
  [id act type start end & {:as more}]
  (merge {:id id :act-id act :act-type type :start-time start :end-time end :proc-inst-id "p1"
          :parent-act-inst-id "p1" :act-inst-state 4 :sequence-counter 1}
         more))

(defn- tr
  [mode proc rows & {:as more}]
  (hist/translate (merge {:proc (merge {:id "p1" :start-time (t "00") :end-time (t "09") :state "COMPLETED"}
                                       proc)
                          :run-id run-id :root-id root-id :definition-id def-id :mode mode :rows rows
                          :before (t "05")}
                         more)))

(deftest translate-finished
  (let [rows {:activities [(ai "s:1" "s" "startEvent" (t "00") (t "00") :sequence-counter 1)
                           (ai "ut:1" "ut" "userTask" (t "01") (t "03") :sequence-counter 2 :act-inst-state 2)]
              :tasks [{:id "tk" :act-inst-id "ut:1" :start-time (t "01") :name "Review" :assignee "al"
                       :task-def-key "ut" :priority 50}]
              :variables [{:id "v1" :name "x" :var-type "integer" :long 4 :create-time (t "00")
                           :act-inst-id "p1" :state "CREATED"}
                          {:id "v2" :name "gone" :var-type "integer" :long 1 :create-time (t "00")
                           :act-inst-id "p1" :state "DELETED"}]
              :incidents [{:id "i1" :incident-type "failedJob" :create-time (t "02") :end-time (t "04")
                           :incident-state 1 :activity-id "ut"}]
              :blobs {}}
        {:keys [events]} (tr :finished {:removal-time (t "30") :business-key "bk" :start-user-id "ann"} rows)
        types (mapv :type events)]
    (testing "the run is bracketed by its start and end, removal time last"
      (is (= :run/started (first types)))
      (is (= [:run/ended :history/removal-time-set] (take-last 2 types)))
      (is (= "ann" (:actor (first events)))))
    (testing "steps, task, variable and incident are in time order"
      (is (= [:run/started :step/started :variable/set :step/completed :step/started :task/created
              :incident/raised :step/cancelled :incident/resolved :run/ended :history/removal-time-set]
             types)))
    (testing "times never go backwards"
      (is (apply <= (map #(.toEpochMilli ^Instant (:at %)) events))))
    (testing "the cancelled step is cancelled, deleted variables are not imported"
      (is (some #(= :step/cancelled (:type %)) events))
      (is (not-any? #(= "gone" (get-in % [:data :name])) events)))
    (testing "every event is valid against the schema"
      (doseq [e events]
        (is (nil? (ev/decided-explain (ev/decided (:type e) (:data e)))) (pr-str e))))))

(deftest translate-running
  (let [rows {:activities [(ai "s:1" "s" "startEvent" (t "00") (t "01"))
                           (ai "ut:1" "ut" "userTask" (t "02") (t "08"))   ; ended after the import
                           (ai "w:1" "w" "serviceTask" (t "04") nil)]       ; open at the import
              :tasks [] :variables [] :incidents [] :blobs {}}
        {:keys [events]} (tr :running {:end-time nil} rows)]
    (testing "only steps that ended by the import, and no run events"
      (is (= [:step/started :step/completed] (mapv :type events)))
      (is (= "s" (get-in (first events) [:data :process-step]))))
    (testing "steps already here are left out"
      (is (empty? (:events (tr :running {:end-time nil} rows
                               :skip-steps #{(ids/derived "step" run-id "s:1")})))))))

(deftest cli-options
  (let [parse #'system/import-opts
        action #'system/import-action]
    (testing "history options"
      (is (= {:jdbc-url "u" :history-file "f.edn" :history true}
             (parse ["--source-url" "u" "--history-file" "f.edn" "--history"])))
      (is (= :history (action (parse ["--source-url" "u" "--history"]))))
      (is (= :pause (action (parse ["--source-url" "u" "--pause"]))))
      (is (= :resume (action (parse ["--source-url" "u" "--resume"])))))
    (testing "unknown options and scopes are refused"
      (is (nil? (parse ["--source-url" "u" "--frobnicate"])))
      (is (nil? (parse ["--scope" "everything"]))))
    (testing "no action or no source is a usage error, exit 64"
      (is (= 64 (system/run ["import" "--source-url" "u"])))
      (is (= 64 (system/run ["import" "--status"])))
      (is (= 64 (system/run ["import" "--bogus"]))))))
