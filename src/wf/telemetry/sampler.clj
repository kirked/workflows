;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry.sampler
  "Periodic sampling of the gauges that nothing emits as they change: queue depths, incidents, pool
   usage, long-poll waiters, seal state, expression pool, history cleanup and import progress.
   Cumulative sources (expression pool counters, sealing passes) are emitted as increments.

   Each probe fails on its own: a database outage logs a warning per round and does not hide the
   in-process gauges. Probes that scan large tables or only matter occasionally run every
   `:slow-every` rounds."
  (:require [com.brunobonacci.mulog :as mu]
            [wf.audit.sealer :as sealer]
            [wf.import.history :as import-history]
            [wf.import.items :as items]
            [wf.jobs :as jobs]
            [wf.lang :as lang]
            [wf.store.sql :as sql]
            [wf.telemetry :as t])
  (:import (com.zaxxer.hikari HikariDataSource)
           (java.time Duration Instant ZoneOffset)
           (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

(defn- guarded
  [what f]
  (try (f)
       (catch Throwable e
         (mu/log ::sample-failed :mulog/level :warn :probe what :exception e))))

(defn- delta!
  "Increase of a cumulative value since the previous round (zero before the first)."
  [prev k v]
  (let [d (- v (get @prev k 0))]
    (swap! prev assoc k v)
    (max 0 d)))

(defn- secs
  [^Instant from ^Instant to]
  (/ (.toMillis (Duration/between from to)) 1000.0))

(defn- q
  [{:keys [stmts ds]} name params]
  (sql/call stmts name ds params))

(defn- queues
  [s ^Instant now]
  (let [rows (q s :telemetry-job-depth {:now (.atOffset now ZoneOffset/UTC)})]
    (doseq [{:keys [kind n]} rows]
      (t/record! "wf.job.queue.depth" n {:kind kind}))
    (t/record! "wf.job.queue.oldest.age"
               (if-let [o (some-> (keep :oldest rows) seq (->> (map jobs/->instant) (apply min-key #(.toEpochMilli ^Instant %))))]
                 (max 0.0 (secs o now))
                 0.0)))
  (doseq [{:keys [topic n]} (q s :telemetry-task-depth {:now (.atOffset now ZoneOffset/UTC)})]
    (t/record! "wf.task.queue.depth" n {:topic topic}))
  (t/record! "wf.incidents.open" (:n (q s :telemetry-incidents-open {}))))

(defn- pool
  [ds]
  (when (instance? HikariDataSource ds)
    (when-let [mx (.getHikariPoolMXBean ^HikariDataSource ds)]
      (t/record! "wf.db.pool.connections" (.getActiveConnections mx) {:state :active})
      (t/record! "wf.db.pool.connections" (.getIdleConnections mx) {:state :idle})
      (t/record! "wf.db.pool.connections" (.getMaximumPoolSize ^HikariDataSource ds) {:state :max})
      (t/record! "wf.db.pool.pending" (.getThreadsAwaitingConnection mx)))))

(defn- evaluation
  [prev]
  (let [s (lang/stats)]
    (doseq [[k m] [[:active "wf.eval.active"] [:queued "wf.eval.queued"] [:stuck "wf.eval.stuck"]]]
      (t/record! m (get s k)))
    (doseq [[k m] [[:timeouts "wf.eval.timeouts"] [:rejected "wf.eval.rejected"]]]
      (t/record! m (delta! prev k (get s k))))))

(defn- seals
  [sl prev]
  (let [s (sealer/status sl)]
    (some->> (get-in s [:last-seal :seal-id]) (t/record! "wf.seal.last.id"))
    (some->> (:age-seconds s) (t/record! "wf.seal.age"))
    (t/record! "wf.seal.unsealed.events" (:unsealed-events s))
    (t/record! "wf.seal.oldest.unsealed.age" (or (:oldest-unsealed-age-seconds s) 0))
    (some->> (get-in s [:anchor :lag]) (t/record! "wf.seal.anchor.lag"))
    (t/record! "wf.seal.anchor.errors" (delta! prev :anchor-errors (get-in s [:sealer :anchor-errors] 0)))
    (doseq [[k n] (get-in s [:sealer :runs])]
      (t/record! "wf.seal.runs" (delta! prev [:runs k] n) {:result k}))
    (when-let [v (:verify s)]
      (t/record! "wf.audit.verify.ok" (if (:ok v) 1 0))
      (t/record! "wf.audit.verify.errors" (:errors v)))))

(defn- history
  [s ^Instant now]
  (t/record! "wf.history.deletions.waiting" (:n (q s :removal-count {})))
  (t/record! "wf.history.due" (:n (q s :telemetry-history-due {:now (.atOffset now ZoneOffset/UTC)})))
  (when-some [n (:n (q s :telemetry-partitions {}))]
    (t/record! "wf.partitions.available" n)))

(defn- import-progress
  [{:keys [ds kind]}]
  (let [svc {:ds ds :kind kind}]
    (when (items/get-item svc ds :import "camunda7")
      (doseq [[k by-status] (items/counts svc ds)
              [status n] by-status]
        (t/record! "wf.import.items" n {:kind k :status status}))
      (when-let [p (import-history/progress svc)]
        (some->> (get-in p [:totals :rows]) (t/record! "wf.import.history.rows"))))))

(defn sample!
  "One round. `slow?` includes the occasional probes. deps: :ds :kind :stmts, :sealer, :poller;
   :prev is the atom of earlier cumulative values."
  [{:keys [ds sealer poller prev] :as s} slow?]
  (let [now (Instant/now)]
    (guarded :queues #(queues s now))
    (guarded :pool #(pool ds))
    (guarded :evaluation #(evaluation prev))
    (when poller (guarded :longpoll #(t/record! "wf.longpoll.waiters" (count @(:waiters poller)))))
    (when sealer (guarded :seals #(seals sealer prev)))
    (when slow?
      (guarded :history #(history s now))
      (guarded :import #(import-progress s)))
    nil))

(defn start!
  "Samples every :sample-ms (default 30000); the occasional probes every :slow-every rounds
   (default 10). deps as `sample!` less :stmts and :prev. Returns a stop function."
  [{:keys [kind] :as deps} {:keys [sample-ms slow-every] :or {sample-ms 30000 slow-every 10}}]
  (let [s (assoc deps :stmts (sql/load-statements kind) :prev (atom {}))
        round (volatile! 0)
        ^ScheduledExecutorService exec
        (Executors/newSingleThreadScheduledExecutor
         (reify ThreadFactory
           (newThread [_ r] (doto (Thread. ^Runnable r "wf-telemetry-sampler") (.setDaemon true)))))]
    (.scheduleWithFixedDelay exec
                             ^Runnable (fn []
                                         (sample! s (zero? (mod @round slow-every)))
                                         (vswap! round inc))
                             1000 (long sample-ms) TimeUnit/MILLISECONDS)
    (fn []
      (.shutdown exec)
      (.awaitTermination exec 5 TimeUnit/SECONDS))))
