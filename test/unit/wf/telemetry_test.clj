;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.config :as config]
            [wf.telemetry :as t]
            [wf.telemetry.otel :as otel]))

(defn- await-true
  [f]
  (let [end (+ (System/currentTimeMillis) 10000)]
    (loop []
      (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 20) (recur))))))

(deftest catalog-is-consistent
  (doseq [[n {:keys [kind unit description attrs buckets]}] t/catalog]
    (testing n
      (is (re-matches #"wf(\.[a-z]+)+" n))
      (is (#{:counter :gauge :histogram} kind))
      (is (string? unit))
      (is (seq description))
      (is (every? keyword? attrs))
      (is (= (= :histogram kind) (boolean (seq buckets)))))))

(deftest every-metric-is-documented
  (let [docs (slurp (io/file "docs/OPERATIONS.md"))]
    (doseq [n (keys t/catalog)]
      (is (str/includes? docs (str "`" n "`")) (str n " is missing from docs/OPERATIONS.md")))))

(deftest events-map-to-instruments
  (let [b (otel/memory-backend)
        feed #(otel/apply-event! b {:metric %1 :value %2 :attrs %3})]
    (testing "counters add, gauges keep the last value, histograms bucket"
      (feed "wf.job.retries" 1 nil)
      (feed "wf.job.retries" 2 nil)
      (feed "wf.seal.age" 5 nil)
      (feed "wf.seal.age" 7 nil)
      (feed "wf.command.duration" 3 {:command "run/start" :outcome :ok})
      (feed "wf.command.duration" 30000 {:command "run/start" :outcome :ok})
      (let [s (otel/snapshot b)]
        (is (= 3 (get-in s [:counters ["wf.job.retries" {}]])))
        (is (= 7 (get-in s [:gauges ["wf.seal.age" {}]])))
        (is (= {:count 2 :sum 30003.0 :min 3 :max 30000 :buckets {5 1 :inf 1}}
               (get-in s [:histograms ["wf.command.duration" {"command" "run/start" "outcome" "ok"}]])))))
    (testing "attributes outside the catalog are dropped"
      (feed "wf.incidents.raised" 1 {:type "failed-job" :run-id "r1"})
      (is (= 1 (get-in (otel/snapshot b) [:counters ["wf.incidents.raised" {"type" "failed-job"}]]))))
    (testing "bad events are refused"
      (is (= :unknown (feed "wf.nope" 1 nil)))
      (is (= :invalid (feed "wf.job.retries" -1 nil)))
      (is (= :invalid (feed "wf.seal.age" "x" nil))))))

(deftest publisher-through-mu-log
  (let [b (otel/memory-backend)
        _ (is (false? (t/enabled?)))
        _ (t/record! "wf.job.retries" 1)
        running (otel/start! {:enabled? true :backend b})]
    (try
      (is (true? (t/enabled?)))
      (t/record! "wf.job.retries" 1)
      (t/record! "wf.job.retries" 1)
      (t/record! "wf.bogus" 1)
      (is (await-true #(= 2 (get-in (otel/snapshot b) [:counters ["wf.job.retries" {}]]))))
      (is (await-true #(= {:unknown 1} @(:dropped running))))
      (finally ((:stop running))))
    (is (false? (t/enabled?)) "off again after stop")
    (is (= 2 (get-in (otel/snapshot b) [:counters ["wf.job.retries" {}]])) "only what was emitted while on")))

(deftest disabled-by-default
  (is (nil? (otel/start! {:enabled? false})))
  (is (false? (t/enabled?)))
  (is (false? (get-in (config/load-config :local) [:telemetry :otel :enabled?]))))

(deftest enabling-with-a-bad-configuration-fails-clearly
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid :telemetry :otel configuration"
                        (otel/start! {:enabled? true :endpoint "collector:4318"})))
  (is (false? (t/enabled?))))
