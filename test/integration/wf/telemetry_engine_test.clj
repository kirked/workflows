;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry-engine-test
  "Metrics emitted by the engine and the sampler, captured by the OTel publisher over its in-memory
   backend, on H2 and, with Docker, PostgreSQL 16."
  (:require [clojure.test :refer [deftest is testing]]
            [wf.jobs :as jobs]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.sql :as sql]
            [wf.store.test-db :as test-db]
            [wf.telemetry.otel :as otel]
            [wf.telemetry.sampler :as sampler])
  (:import (java.util.concurrent.atomic AtomicBoolean)))

(def ^:private bpmn
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"p\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">
    <startEvent id=\"s\"/>
    <sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"a\"/>
    <serviceTask id=\"a\" camunda:asyncBefore=\"true\" camunda:expression=\"${probe.hit()}\"/>
    <sequenceFlow id=\"f2\" sourceRef=\"a\" targetRef=\"e\"/>
    <endEvent id=\"e\"/>
  </process></definitions>")

(defn- await-true
  [f]
  (let [end (+ (System/currentTimeMillis) 20000)]
    (loop []
      (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 25) (recur))))))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (migrate/migrate! kind ds)
        (f {:kind kind :ds ds}))
      (finally (stop)))))

(deftest engine-and-sampler-metrics
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [{:keys [ds] :as env}]
          (let [fail? (AtomicBoolean. true)
                command (cmd/service {:ds ds :kind kind
                                      :load-model (deploy/model-loader kind)
                                      :project! @(requiring-resolve 'wf.projection/project!)
                                      :beans {"probe" {"hit" true}}
                                      :invoke-handler (fn [_ _]
                                                        (when (.get fail?) (throw (ex-info "boom" {}))))})
                d (-> (deploy/deploy! (deploy/service {:ds ds :kind kind :command command})
                                      {:name "p" :resources [{:name "p.bpmn" :bytes (.getBytes ^String bpmn)}]})
                      :definitions first :definition-id)
                backend (otel/memory-backend)
                running (otel/start! {:enabled? true :backend backend})
                ex (jobs/start! command {:poll-ms 50})]
            (try
              (cmd/execute! command nil {:type :run/start :definition-id d})
              (is (await-true #(pos? (get-in (otel/snapshot backend) [:counters ["wf.incidents.raised" {"type" "failed-job"}]] 0))))
              (sampler/sample! {:ds ds :kind kind :stmts (sql/load-statements kind) :prev (atom {})
                                :poller {:waiters (atom #{:a :b})}}
                               true)
              (is (await-true #(contains? (:gauges (otel/snapshot backend)) ["wf.incidents.open" {}])))
              (let [{:keys [counters gauges histograms]} (otel/snapshot backend)]
                (testing "emitted by the engine"
                  (is (= 2 (get counters ["wf.job.retries" {}])))
                  (is (= 1 (get counters ["wf.incidents.raised" {"type" "failed-job"}])))
                  (is (pos? (:count (get histograms ["wf.command.duration" {"command" "run/start" "outcome" "ok"}]))))
                  (is (pos? (:count (get histograms ["wf.job.acquisition.lag" {"kind" "async"}])))))
                (testing "sampled"
                  (is (= 1 (get gauges ["wf.incidents.open" {}])))
                  (is (= 2 (get gauges ["wf.longpoll.waiters" {}])))
                  (is (= 8 (get gauges ["wf.db.pool.connections" {"state" "max"}])))
                  (is (= 0 (get gauges ["wf.history.deletions.waiting" {}])))
                  (is (= 0 (get gauges ["wf.history.due" {}])))
                  (is (contains? gauges ["wf.job.queue.oldest.age" {}]))
                  (is (contains? gauges ["wf.eval.active" {}])))
                (testing "dropped nothing"
                  (is (empty? @(:dropped running)))))
              (finally
                (.set fail? false)
                (jobs/stop! ex)
                ((:stop running))))
            (testing "partition probe runs on both dialects"
              (let [r (sql/call (sql/load-statements (:kind env)) :telemetry-partitions ds {})]
                (is (contains? r :n))
                (when (= :postgres kind)
                  (is (number? (:n r))))))))))))
