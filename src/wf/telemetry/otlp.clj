;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry.otlp
  "OTLP/HTTP JSON metrics exporter for wf.telemetry.otel, with no OpenTelemetry SDK. Values are
   aggregated in memory (cumulative since open) and POSTed periodically as an
   ExportMetricsServiceRequest to {endpoint}/v1/metrics using hato.

   Encoding follows the OTLP JSON mapping: lowerCamelCase names, 64-bit integers (counts,
   timestamps, integer values) as decimal strings, enums as numbers, attribute values as AnyValue.

   The endpoint is the operator's own setting and is not subject to the connector private-address
   block (collectors are normally on private addresses); redirects are never followed."
  (:require [charred.api :as c]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [hato.client :as hc]
            [wf.telemetry :as t]
            [wf.telemetry.otel :as otel])
  (:import (java.net URI)
           (java.time Instant)
           (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

(def ^:private path "/v1/metrics")
(def ^:private cumulative 2)
(def ^:private retryable-status #{408 429 500 502 503 504})

;;; Encoder

(defn- attr-list
  [m]
  (mapv (fn [[k v]] {"key" k "value" {"stringValue" v}}) (sort-by key m)))

(defn- number-field
  [v]
  (if (integer? v) {"asInt" (str v)} {"asDouble" (double v)}))

(defn- series
  "Snapshot entries grouped by metric name: {metric [[attrs value] ..]} with attrs sorted."
  [m]
  (->> m
       (group-by (comp first key))
       (into {} (map (fn [[metric es]] [metric (sort-by (comp pr-str first) (map (fn [[[_ a] v]] [a v]) es))])))))

(defn- sum-metric
  [name* {:keys [unit description]} points start now]
  {"name" name* "description" description "unit" unit
   "sum" {"dataPoints" (mapv (fn [[attrs v]]
                               (merge {"attributes" (attr-list attrs)
                                       "startTimeUnixNano" (str start)
                                       "timeUnixNano" (str now)}
                                      (number-field v)))
                             points)
          "aggregationTemporality" cumulative
          "isMonotonic" true}})

(defn- gauge-metric
  [name* {:keys [unit description]} points now]
  {"name" name* "description" description "unit" unit
   "gauge" {"dataPoints" (mapv (fn [[attrs v]]
                                 (merge {"attributes" (attr-list attrs) "timeUnixNano" (str now)}
                                        (number-field v)))
                               points)}})

(defn- histogram-metric
  [name* {:keys [unit description buckets]} points start now]
  {"name" name* "description" description "unit" unit
   "histogram" {"dataPoints" (mapv (fn [[attrs {:keys [count sum] bs :buckets}]]
                                     {"attributes" (attr-list attrs)
                                      "startTimeUnixNano" (str start)
                                      "timeUnixNano" (str now)
                                      "count" (str count)
                                      "sum" (double sum)
                                      "bucketCounts" (mapv #(str (get bs % 0)) (conj (vec buckets) :inf))
                                      "explicitBounds" (mapv double buckets)})
                                   points)
                "aggregationTemporality" cumulative}})

(defn export-request
  "ExportMetricsServiceRequest as JSON-ready data from a `wf.telemetry.otel/snapshot`. `resource` is a
   map of string to string; start and now are epoch nanoseconds."
  [{:keys [resource snapshot start now]}]
  (let [metrics (concat
                 (for [[n ps] (series (:counters snapshot))] (sum-metric n (t/catalog n) ps start now))
                 (for [[n ps] (series (:gauges snapshot))] (gauge-metric n (t/catalog n) ps now))
                 (for [[n ps] (series (:histograms snapshot))] (histogram-metric n (t/catalog n) ps start now)))]
    {"resourceMetrics"
     [{"resource" {"attributes" (attr-list resource)}
       "scopeMetrics" [{"scope" {"name" "wf"}
                        "metrics" (vec (sort-by #(get % "name") metrics))}]}]}))

(defn export-json
  [args]
  (c/write-json-str (export-request args)))

;;; Configuration

(defn- fail
  [message]
  (throw (ex-info (str "Invalid :telemetry :otel configuration: " message) {:type :telemetry/config})))

(defn- string-map?
  [m]
  (and (map? m) (every? (fn [[k v]] (and (string? k) (string? v))) m)))

(defn endpoint-url
  "The configured endpoint with the OTLP metrics path added when it has none."
  [endpoint]
  (when-not (and (string? endpoint) (seq endpoint))
    (fail ":endpoint is required"))
  (let [uri (try (URI. endpoint) (catch Exception _ (fail (str ":endpoint is not a URL: " endpoint))))]
    (when-not (and (#{"http" "https"} (.getScheme uri)) (.getHost uri))
      (fail (str ":endpoint must be an http or https URL: " endpoint)))
    (if (str/ends-with? (.getPath uri) path)
      endpoint
      (str (str/replace endpoint #"/+$" "") path))))

(defn- pos-int-or-nil?
  [v]
  (or (nil? v) (and (integer? v) (pos? v))))

(defn- check!
  [{:keys [headers resource interval-ms timeout-ms max-attempts retry-backoff-ms]}]
  (when-not (string-map? (or headers {}))
    (fail ":headers must map strings to strings"))
  (when-not (string-map? (or resource {}))
    (fail ":resource must map strings to strings"))
  (doseq [[k v] {:interval-ms interval-ms :timeout-ms timeout-ms
                 :max-attempts max-attempts :retry-backoff-ms retry-backoff-ms}]
    (when-not (pos-int-or-nil? v)
      (fail (str k " must be a positive integer")))))

(defn- redact-uri
  "scheme://host:port only; userinfo and path never reach logs."
  [^String url]
  (let [u (URI. url)]
    (str (.getScheme u) "://" (.getHost u) (when (pos? (.getPort u)) (str ":" (.getPort u))))))

;;; Exporter

(defn- now-nanos
  []
  (let [i (Instant/now)]
    (+ (* (.getEpochSecond i) 1000000000) (.getNano i))))

;; Names the JDK client refuses to let callers set.
(def ^:private restricted-headers
  #{"connection" "content-length" "expect" "host" "upgrade"})

(defn- bad-header
  "Reason a header cannot be sent, or nil."
  [k v]
  (cond
    (not (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" k)) (str "bad name " (pr-str k))
    (restricted-headers (str/lower-case k)) (str "restricted name " k)
    (re-find #"[\r\n\u0000]" v) (str "bad value for " k)))

(defn- send!
  "Status code of the response, or an exception."
  [client url headers timeout-ms body]
  (try
    (:status (hc/post url {:http-client client
                           :headers (assoc headers "Content-Type" "application/json")
                           :body body
                           :timeout timeout-ms
                           :as :string
                           :throw-exceptions? false}))
    (catch Exception e e)))

(defn- drop!
  [{:keys [stats url]} reason attempts]
  (swap! stats update :dropped (fnil inc 0))
  (t/record! "wf.telemetry.export.failures" 1)
  (mu/log ::export-dropped :mulog/level :warn :endpoint (redact-uri url) :attempts attempts
          :reason (if (instance? Throwable reason)
                    (str (.getName (class reason)) ": " (ex-message reason))
                    (str "HTTP " reason))))

(defn- export!
  "Sends one cumulative snapshot with up to `attempts` tries and exponential backoff between them
   (stopped early by `closing`); drops it on failure, since the next export carries the totals."
  [{:keys [client url headers timeout-ms backoff-ms stats closing] :as ctx} body attempts]
  (loop [n 1]
    (let [r (send! client url headers timeout-ms body)
          ok? (and (integer? r) (<= 200 r 299))
          retry? (and (not ok?) (or (not (integer? r)) (retryable-status r)) (< n attempts) (not @closing))]
      (cond
        ok? (do (swap! stats update :exported (fnil inc 0)) :ok)
        retry? (if (try (Thread/sleep (long (min 5000 (* backoff-ms (bit-shift-left 1 (dec n))))))
                        true
                        (catch InterruptedException _ (.interrupt (Thread/currentThread)) false))
                 (recur (inc n))
                 (do (drop! ctx r n) :dropped))
        :else (do (drop! ctx r n) :dropped)))))

(defn- export-now!
  [{:keys [mem resource start] :as ctx} attempts]
  (let [snap (otel/snapshot mem)]
    (when (some seq (vals snap))
      (export! ctx (export-json {:resource resource :snapshot snap :start start :now (now-nanos)}) attempts))))

(deftype OtlpBackend [mem ctx ^ScheduledExecutorService scheduler]
  otel/Instruments
  (counter-add! [_ metric value attrs] (otel/counter-add! mem metric value attrs))
  (gauge-set! [_ metric value attrs] (otel/gauge-set! mem metric value attrs))
  (histogram-record! [_ metric value attrs] (otel/histogram-record! mem metric value attrs))
  (close! [_]
    (reset! (:closing ctx) true)
    (.shutdown scheduler)
    (when-not (.awaitTermination scheduler (+ (:timeout-ms ctx) 1000) TimeUnit/MILLISECONDS)
      (.shutdownNow scheduler))
    (export-now! ctx 1)
    nil))

(defn stats
  "{:exported n :dropped n}: exports that succeeded and snapshots dropped after the attempts failed."
  [^OtlpBackend b]
  (-> b .-ctx :stats deref))

(defn open
  "An `Instruments` that aggregates in memory and exports over OTLP/HTTP JSON. cfg is the
   :telemetry :otel map: :endpoint (base URL), :headers, :resource (service.name defaults to wf),
   :interval-ms (default 10000), :timeout-ms per request (10000), :max-attempts per export (3),
   :retry-backoff-ms (500, doubled per attempt, capped at 5 s). Throws ex-info {:type
   :telemetry/config} on a bad configuration. `close!` stops the exporter and sends a final export."
  [{:keys [endpoint headers resource interval-ms timeout-ms max-attempts retry-backoff-ms] :as cfg}]
  (check! cfg)
  (let [url (endpoint-url endpoint)
        ctx {:mem (otel/memory-backend)
             :url url
             :headers headers
             :resource (merge {"service.name" "wf"} resource)
             :start (now-nanos)
             :timeout-ms (or timeout-ms 10000)
             :backoff-ms (or retry-backoff-ms 500)
             :stats (atom {:exported 0 :dropped 0})
             :closing (atom false)
             :client (hc/build-http-client {:version :http-1.1
                                            :redirect-policy :never
                                            :connect-timeout (or timeout-ms 10000)})}
        _ (doseq [[k v] headers
                  :let [why (bad-header k v)]
                  :when why]
            (fail (str ":headers has an invalid header: " why)))
        scheduler (Executors/newSingleThreadScheduledExecutor
                   (reify ThreadFactory
                     (newThread [_ r] (doto (Thread. ^Runnable r "wf-otlp-export") (.setDaemon true)))))
        attempts (or max-attempts 3)
        every (or interval-ms 10000)]
    (.scheduleWithFixedDelay scheduler
                             ^Runnable (fn []
                                         (try (export-now! ctx attempts)
                                              (catch Throwable e
                                                (mu/log ::export-error :mulog/level :error :exception e))))
                             every every TimeUnit/MILLISECONDS)
    (OtlpBackend. (:mem ctx) ctx scheduler)))
