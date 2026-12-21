;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry.otlp-export-test
  "The OTLP/HTTP JSON exporter against an in-JVM receiver: request shape, cumulative values over
   several exports, retry and drop behaviour, and the flush on close."
  (:require [charred.api :as c]
            [clojure.test :refer [deftest is testing]]
            [wf.telemetry :as t]
            [wf.telemetry.otel :as otel]
            [wf.telemetry.otlp :as otlp])
  (:import (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.net InetSocketAddress)
           (java.nio.charset StandardCharsets)))

(defn- receiver
  "Records every request; `status` (an atom holding a fn of the request index) picks the response."
  []
  (let [seen (atom [])
        status (atom (constantly 200))
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (let [^HttpExchange ex ex
                              hs (.getRequestHeaders ex)
                              body (String. (.readAllBytes (.getRequestBody ex)) StandardCharsets/UTF_8)
                              [_ n] (swap-vals! seen conj {:path (.getPath (.getRequestURI ex))
                                                           :method (.getRequestMethod ex)
                                                           :content-type (.getFirst hs "Content-Type")
                                                           :api-key (.getFirst hs "X-Api-Key")
                                                           :body body})]
                          (.sendResponseHeaders ex (@status (count n)) -1)
                          (.close ex)))))
    (.start server)
    {:seen seen :status status :port (.getPort (.getAddress server)) :stop #(.stop server 0)}))

(defn- await-true
  [f]
  (let [end (+ (System/currentTimeMillis) 15000)]
    (loop []
      (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 20) (recur))))))

(defn- cfg
  [rx & {:as more}]
  (merge {:endpoint (str "http://127.0.0.1:" (:port rx)) :interval-ms 100 :retry-backoff-ms 10
          :headers {"X-Api-Key" "k1"} :resource {"service.instance.id" "node-1"}}
         more))

(defn- parsed
  [req]
  (c/read-json (:body req)))

(defn- metric
  [req n]
  (some #(when (= n (get % "name")) %)
        (get-in (parsed req) ["resourceMetrics" 0 "scopeMetrics" 0 "metrics"])))

(defn- point
  [req n kind]
  (get-in (metric req n) [kind "dataPoints" 0]))

(defn- event
  [b metric value & [attrs]]
  (otel/apply-event! b {:metric metric :value value :attrs attrs}))

(deftest exports-cumulative-values-over-several-intervals
  (let [rx (receiver)
        b (otlp/open (cfg rx))]
    (try
      (event b "wf.job.retries" 1)
      (event b "wf.command.duration" 12 {:command "start" :outcome :ok})
      (event b "wf.seal.age" 7)
      (is (await-true #(pos? (count @(:seen rx)))))
      (let [first-req (first @(:seen rx))]
        (testing "request shape"
          (is (= "/v1/metrics" (:path first-req)) "path added to the base URL")
          (is (= "POST" (:method first-req)))
          (is (= "application/json" (:content-type first-req)))
          (is (= "k1" (:api-key first-req)))
          (let [res (get-in (parsed first-req) ["resourceMetrics" 0 "resource" "attributes"])]
            (is (= {"service.name" "wf" "service.instance.id" "node-1"}
                   (into {} (map (fn [a] [(get a "key") (get-in a ["value" "stringValue"])])) res))))
          (is (= {"name" "wf"} (get-in (parsed first-req) ["resourceMetrics" 0 "scopeMetrics" 0 "scope"]))))
        (testing "first export"
          (is (= "1" (get (point first-req "wf.job.retries" "sum") "asInt")))
          (is (= "1" (get (point first-req "wf.command.duration" "histogram") "count")))
          (is (= "7" (get (point first-req "wf.seal.age" "gauge") "asInt"))))
        (event b "wf.job.retries" 2)
        (event b "wf.command.duration" 700 {:command "start" :outcome :ok})
        (event b "wf.seal.age" 9)
        (testing "later exports carry totals since open"
          (is (await-true #(some (fn [r] (= "3" (get (point r "wf.job.retries" "sum") "asInt"))) @(:seen rx))))
          (let [r (last @(:seen rx))
                s (point r "wf.job.retries" "sum")
                h (point r "wf.command.duration" "histogram")]
            (is (= "3" (get s "asInt")))
            (is (= ["2" 712.0] [(get h "count") (get h "sum")]))
            (is (= 2 (reduce + (map #(Long/parseLong %) (get h "bucketCounts")))))
            (is (= 14 (count (get h "bucketCounts"))))
            (is (= 13 (count (get h "explicitBounds"))))
            (is (= "9" (get (point r "wf.seal.age" "gauge") "asInt")))
            (is (= 2 (get-in (metric r "wf.job.retries") ["sum" "aggregationTemporality"])))
            (is (true? (get-in (metric r "wf.job.retries") ["sum" "isMonotonic"])))
            (is (= (get (point first-req "wf.job.retries" "sum") "startTimeUnixNano") (get s "startTimeUnixNano"))
                "start time is fixed at open")
            (is (< (Long/parseLong (get (point first-req "wf.job.retries" "sum") "timeUnixNano"))
                   (Long/parseLong (get s "timeUnixNano"))))))
        (testing "an idle interval repeats the totals"
          (let [n (count @(:seen rx))]
            (is (await-true #(> (count @(:seen rx)) (inc n))))
            (is (= "3" (get (point (last @(:seen rx)) "wf.job.retries" "sum") "asInt")))))
        (is (every? #(= "/v1/metrics" (:path %)) @(:seen rx)))
        (is (= 0 (:dropped (otlp/stats b)))))
      (finally
        (otel/close! b)
        ((:stop rx))))))

(deftest nothing-is-sent-without-data
  (let [rx (receiver)
        b (otlp/open (cfg rx))]
    (try
      (Thread/sleep 400)
      (is (empty? @(:seen rx)))
      (finally
        (otel/close! b)
        ((:stop rx))))
    (is (empty? @(:seen rx)) "not even on close")))

(deftest retries-then-succeeds
  (let [rx (receiver)
        _ (reset! (:status rx) (fn [i] (if (<= i 2) 503 200)))
        b (otlp/open (cfg rx :max-attempts 3))]
    (try
      (event b "wf.job.retries" 4)
      (is (await-true #(= 1 (:exported (otlp/stats b)))))
      (is (= 0 (:dropped (otlp/stats b))))
      (is (>= (count @(:seen rx)) 3) "two failed attempts then the success")
      (finally
        (otel/close! b)
        ((:stop rx))))))

(deftest drops-after-the-attempts-and-recovers-with-totals
  (let [rx (receiver)
        _ (reset! (:status rx) (constantly 500))
        b (otlp/open (cfg rx :max-attempts 2))]
    (try
      (event b "wf.job.retries" 1)
      (is (await-true #(>= (:dropped (otlp/stats b)) 2)))
      (is (zero? (:exported (otlp/stats b))))
      (is (>= (count @(:seen rx)) 4) "two attempts per dropped export")
      (event b "wf.job.retries" 1)
      (reset! (:status rx) (constantly 200))
      (is (await-true #(pos? (:exported (otlp/stats b)))))
      (is (= "2" (get (point (last @(:seen rx)) "wf.job.retries" "sum") "asInt"))
          "the next export carries everything; nothing was queued")
      (finally
        (otel/close! b)
        ((:stop rx))))))

(deftest client-errors-are-not-retried
  (let [rx (receiver)
        _ (reset! (:status rx) (constantly 400))
        b (otlp/open (cfg rx :max-attempts 5))]
    (try
      (event b "wf.job.retries" 1)
      (is (await-true #(>= (:dropped (otlp/stats b)) 2)))
      (is (= (:dropped (otlp/stats b)) (count @(:seen rx))) "one request per dropped export")
      (finally
        (otel/close! b)
        ((:stop rx))))))

(deftest unreachable-collector-drops-without-blocking
  (let [rx (receiver)
        port (:port rx)
        _ ((:stop rx))
        b (otlp/open {:endpoint (str "http://127.0.0.1:" port) :interval-ms 100 :retry-backoff-ms 10
                      :timeout-ms 500 :max-attempts 2})]
    (event b "wf.job.retries" 1)
    (is (await-true #(pos? (:dropped (otlp/stats b)))))
    (let [t0 (System/currentTimeMillis)]
      (otel/close! b)
      (is (< (- (System/currentTimeMillis) t0) 5000)))))

(deftest close-flushes
  (let [rx (receiver)
        b (otlp/open (cfg rx :interval-ms 600000))]
    (try
      (event b "wf.eval.timeouts" 4)
      (is (empty? @(:seen rx)) "the interval has not elapsed")
      (otel/close! b)
      (is (= 1 (count @(:seen rx))) "final export is synchronous")
      (is (= "4" (get (point (first @(:seen rx)) "wf.eval.timeouts" "sum") "asInt")))
      (finally ((:stop rx))))))

(deftest through-the-publisher-and-mu-log
  (let [rx (receiver)
        running (otel/start! (assoc (cfg rx :interval-ms 100) :enabled? true))]
    (try
      (t/record! "wf.job.retries" 2)
      (is (await-true #(some (fn [r] (= "2" (get (point r "wf.job.retries" "sum") "asInt"))) @(:seen rx))))
      (finally
        ((:stop running))
        ((:stop rx))))))
