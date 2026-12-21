;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry.otlp-test
  "The OTLP JSON encoder against hand-written expected documents, and configuration checks."
  (:require [charred.api :as c]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [wf.telemetry.otlp :as otlp]))

(def ^:private resource {"service.name" "wf" "service.instance.id" "node-1"})

(def ^:private resource-json
  "{\"attributes\":[{\"key\":\"service.instance.id\",\"value\":{\"stringValue\":\"node-1\"}},
                    {\"key\":\"service.name\",\"value\":{\"stringValue\":\"wf\"}}]}")

(defn- encode
  [snapshot]
  (otlp/export-json {:resource resource :snapshot snapshot :start 1000 :now 2000}))

(defn- doc
  "Expected request JSON with `metrics` (a JSON array body) inside the usual envelope."
  [metrics]
  (str "{\"resourceMetrics\":[{\"resource\":" resource-json ",\"scopeMetrics\":[{\"scope\":{\"name\":\"wf\"},"
       "\"metrics\":[" metrics "]}]}]}"))

(defn- same?
  [expected actual]
  (= (c/read-json expected) (c/read-json actual)))

(deftest empty-snapshot
  (is (same? (doc "") (encode {}))))

(deftest counter
  (let [json (encode {:counters {["wf.job.retries" {}] 3}})]
    (is (same? (doc "{\"name\":\"wf.job.retries\",
                      \"description\":\"Failed job and external task attempts that will be retried\",
                      \"unit\":\"{retry}\",
                      \"sum\":{\"dataPoints\":[{\"attributes\":[],\"startTimeUnixNano\":\"1000\",
                                               \"timeUnixNano\":\"2000\",\"asInt\":\"3\"}],
                               \"aggregationTemporality\":2,\"isMonotonic\":true}}")
               json))
    (is (str/includes? json "\"asInt\":\"3\"") "64-bit integers are strings")))

(deftest counter-with-fractional-value-and-attributes
  (is (same? (doc "{\"name\":\"wf.incidents.raised\",\"description\":\"Incidents raised\",\"unit\":\"{incident}\",
                    \"sum\":{\"dataPoints\":[
                      {\"attributes\":[{\"key\":\"type\",\"value\":{\"stringValue\":\"failed-job\"}}],
                       \"startTimeUnixNano\":\"1000\",\"timeUnixNano\":\"2000\",\"asDouble\":2.5},
                      {\"attributes\":[{\"key\":\"type\",\"value\":{\"stringValue\":\"timer\"}}],
                       \"startTimeUnixNano\":\"1000\",\"timeUnixNano\":\"2000\",\"asInt\":\"1\"}],
                     \"aggregationTemporality\":2,\"isMonotonic\":true}}")
             (encode {:counters {["wf.incidents.raised" {"type" "timer"}] 1
                                 ["wf.incidents.raised" {"type" "failed-job"}] 2.5}}))))

(deftest gauge
  (is (same? (doc "{\"name\":\"wf.job.queue.depth\",\"description\":\"Jobs that are due and unlocked\",
                    \"unit\":\"{job}\",
                    \"gauge\":{\"dataPoints\":[
                      {\"attributes\":[{\"key\":\"kind\",\"value\":{\"stringValue\":\"timer\"}}],
                       \"timeUnixNano\":\"2000\",\"asInt\":\"5\"}]}},
                   {\"name\":\"wf.seal.age\",\"description\":\"Age of the latest seal\",\"unit\":\"s\",
                    \"gauge\":{\"dataPoints\":[{\"attributes\":[],\"timeUnixNano\":\"2000\",\"asDouble\":7.25}]}}")
             (encode {:gauges {["wf.seal.age" {}] 7.25
                               ["wf.job.queue.depth" {"kind" "timer"}] 5}}))))

(deftest histogram
  (let [json (encode {:histograms {["wf.command.duration" {"command" "start" "outcome" "ok"}]
                                   {:count 2 :sum 712 :min 12 :max 700 :buckets {25 1 1000 1}}}})]
    (is (same? (doc "{\"name\":\"wf.command.duration\",\"description\":\"Time to run one command in its transaction\",
                      \"unit\":\"ms\",
                      \"histogram\":{\"dataPoints\":[
                        {\"attributes\":[{\"key\":\"command\",\"value\":{\"stringValue\":\"start\"}},
                                         {\"key\":\"outcome\",\"value\":{\"stringValue\":\"ok\"}}],
                         \"startTimeUnixNano\":\"1000\",\"timeUnixNano\":\"2000\",
                         \"count\":\"2\",\"sum\":712.0,
                         \"bucketCounts\":[\"0\",\"0\",\"0\",\"0\",\"1\",\"0\",\"0\",\"0\",\"0\",\"1\",\"0\",\"0\",\"0\",\"0\"],
                         \"explicitBounds\":[1.0,2.0,5.0,10.0,25.0,50.0,100.0,250.0,500.0,1000.0,2500.0,5000.0,10000.0]}],
                       \"aggregationTemporality\":2}}")
               json))
    (is (str/includes? json "\"count\":\"2\""))))

(deftest histogram-overflow-bucket
  (let [p (-> (c/read-json (encode {:histograms {["wf.command.duration" {}] {:count 1 :sum 30000 :buckets {:inf 1}}}}))
              (get-in ["resourceMetrics" 0 "scopeMetrics" 0 "metrics" 0 "histogram" "dataPoints" 0]))]
    (is (= (concat (repeat 13 "0") ["1"]) (get p "bucketCounts")))))

(deftest metrics-are-ordered-by-name
  (let [names (->> (encode {:counters {["wf.job.retries" {}] 1}
                            :gauges {["wf.seal.age" {}] 1}
                            :histograms {["wf.command.duration" {}] {:count 1 :sum 1 :buckets {1 1}}}})
                   c/read-json
                   (#(get-in % ["resourceMetrics" 0 "scopeMetrics" 0 "metrics"]))
                   (map #(get % "name")))]
    (is (= ["wf.command.duration" "wf.job.retries" "wf.seal.age"] names))))

(deftest endpoint-path
  (is (= "http://c:4318/v1/metrics" (otlp/endpoint-url "http://c:4318")))
  (is (= "http://c:4318/v1/metrics" (otlp/endpoint-url "http://c:4318/")))
  (is (= "https://c/x/v1/metrics" (otlp/endpoint-url "https://c/x/v1/metrics"))))

(deftest configuration-errors
  (doseq [[cfg part] [[{} ":endpoint is required"]
                      [{:endpoint "collector:4318"} "must be an http or https URL"]
                      [{:endpoint "ftp://x"} "must be an http or https URL"]
                      [{:endpoint "http://x:4318" :headers {"a" 1}} ":headers must map strings"]
                      [{:endpoint "http://x:4318" :headers {"Host" "x"}} ":headers has an invalid header"]
                      [{:endpoint "http://x:4318" :resource {:a "b"}} ":resource must map strings"]
                      [{:endpoint "http://x:4318" :interval-ms 0} ":interval-ms must be a positive integer"]
                      [{:endpoint "http://x:4318" :max-attempts -1} ":max-attempts must be a positive integer"]]]
    (let [e (try (otlp/open cfg) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (some-> e ex-message (.contains ^String part)) (pr-str cfg))
      (is (= :telemetry/config (:type (ex-data e)))))))
