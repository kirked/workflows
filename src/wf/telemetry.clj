;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry
  "Metrics as mu-log events. The engine calls `record!`; what happens to the events is up to the
   publishers (wf.telemetry.otel aggregates them; wf.telemetry.otlp exports OTLP JSON). Nothing here
   depends on an exporter, and while telemetry is off `record!` costs one volatile read.

   Event shape: event name :wf/metric with :metric (a name from `catalog`), :value (a number) and
   :attrs (a map of the attribute keys the catalog lists for that metric).

   Names are OpenTelemetry style. For a Prometheus backend through an OTel collector the names
   become: dots to underscores, a unit suffix (ms -> _milliseconds, s -> _seconds), _total for
   counters, and _bucket/_sum/_count for histograms (docs/OPERATIONS.md, Metrics). Dimensionless
   gauges have unit \"\" because \"1\" would add _ratio."
  (:require [com.brunobonacci.mulog :as mu]))

(def event-name :wf/metric)

(def ^:private latency-buckets [1 2 5 10 25 50 100 250 500 1000 2500 5000 10000])

(defn- m
  [kind unit description attrs & {:as more}]
  (merge {:kind kind :unit unit :description description :attrs attrs} more))

(def catalog
  "Metric name -> {:kind :counter|:gauge|:histogram, :unit, :description, :attrs [keyword], :buckets}.
   A counter event carries an increment, a gauge event the current value, a histogram event one
   observation. Attributes outside :attrs are dropped by the publisher."
  {"wf.command.duration"
   (m :histogram "ms" "Time to run one command in its transaction" [:command :outcome]
      :buckets latency-buckets)
   "wf.job.acquisition.lag"
   (m :histogram "ms" "Time between a job becoming due and a node locking it" [:kind]
      :buckets latency-buckets)
   "wf.job.queue.depth"
   (m :gauge "{job}" "Jobs that are due and unlocked" [:kind])
   "wf.job.queue.oldest.age"
   (m :gauge "s" "Age of the oldest due, unlocked job" [])
   "wf.job.retries"
   (m :counter "{retry}" "Failed job and external task attempts that will be retried" [])
   "wf.task.queue.depth"
   (m :gauge "{task}" "External tasks available to fetch, per topic" [:topic])
   "wf.incidents.raised"
   (m :counter "{incident}" "Incidents raised" [:type])
   "wf.incidents.open"
   (m :gauge "{incident}" "Open incidents" [])
   "wf.db.pool.connections"
   (m :gauge "{connection}" "Database pool connections by state (active, idle, max)" [:state])
   "wf.db.pool.pending"
   (m :gauge "{thread}" "Threads waiting for a database connection" [])
   "wf.longpoll.waiters"
   (m :gauge "{request}" "External task fetches waiting on this node" [])
   "wf.seal.last.id"
   (m :gauge "" "Id of the latest seal" [])
   "wf.seal.age"
   (m :gauge "s" "Age of the latest seal" [])
   "wf.seal.unsealed.events"
   (m :gauge "{event}" "Events not yet covered by a seal" [])
   "wf.seal.oldest.unsealed.age"
   (m :gauge "s" "Age of the oldest event not yet sealed (commit to seal delay)" [])
   "wf.seal.anchor.lag"
   (m :gauge "{seal}" "Seals not yet in the external anchor" [])
   "wf.seal.anchor.errors"
   (m :counter "{error}" "Failed anchor writes" [])
   "wf.seal.runs"
   (m :counter "{run}" "Sealing passes by result" [:result])
   "wf.audit.verify.ok"
   (m :gauge "" "1 when the last verification found nothing wrong" [])
   "wf.audit.verify.errors"
   (m :gauge "{error}" "Errors found by the last verification" [])
   "wf.eval.active"
   (m :gauge "{evaluation}" "Expression evaluations running" [])
   "wf.eval.queued"
   (m :gauge "{evaluation}" "Expression evaluations waiting for a thread" [])
   "wf.eval.stuck"
   (m :gauge "{evaluation}" "Timed-out evaluations still running" [])
   "wf.eval.timeouts"
   (m :counter "{timeout}" "Evaluations that exceeded their time limit" [])
   "wf.eval.rejected"
   (m :counter "{evaluation}" "Evaluations refused: pool full, suspended or quarantined" [])
   "wf.telemetry.export.failures"
   (m :counter "{export}" "Metric exports dropped after all attempts failed" [])
   "wf.history.deletions.waiting"
   (m :gauge "{job}" "Erasures and purges recorded but not yet carried out" [])
   "wf.history.due"
   (m :gauge "{run}" "Ended run trees past their removal time" [])
   "wf.partitions.available"
   (m :gauge "{month}" "Months from the current one that have event partitions (PostgreSQL)" [])
   "wf.import.items"
   (m :gauge "{item}" "Import items by kind and status" [:kind :status])
   "wf.import.history.rows"
   (m :gauge "{row}" "History rows imported so far" [])})

(def ^:private on? (volatile! false))

(defn enable!
  "Turns emission on or off; wf.telemetry.otel does it with the publisher."
  [on]
  (vreset! on? (boolean on)))

(defn enabled?
  []
  @on?)

(defn record!
  "Emits one metric event when telemetry is on. `value` is a number, `attrs` a small map of keywords
   to strings, keywords or booleans."
  ([metric value] (record! metric value nil))
  ([metric value attrs]
   (when @on?
     (mu/log event-name :metric metric :value value :attrs attrs))
   nil))
