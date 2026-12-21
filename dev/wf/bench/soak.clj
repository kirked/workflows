;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.soak
  "Soak and failover on PostgreSQL with two engine nodes (IMPL section 6). Not part of any test
   run. Needs Docker, or `url=` of a running PostgreSQL 16 (required for failover).

     clojure -M:dev:local:test -m wf.bench.soak [minutes=30] [rate=40] [human=10] [failover=restart|terminate]
       [failover-at=10] [container=wfbench-pg] [url=...]

   Steady mixed load at `rate` runs per second of the work model plus `human` runs per second of a
   user task model, with a user completing tasks, task list and history queries, and the sealer at
   its default 60 s interval. Samples every 10 s: live heap after a GC, connection pools, queue
   depth, seal lag and database connections. With `failover`, at minute `failover-at` the database
   container is restarted (`restart`, needs `container=`) or every service connection is terminated
   (`terminate`). At the end the load stops, the runs drain, and the checks of `wf.bench.load`
   run (every run ended, no job or step completed twice, hash chains verify)."
  (:require [clojure.java.shell :as sh]
            [wf.audit.seal :as seal]
            [wf.bench.env :as env]
            [wf.bench.load :as load]
            [wf.query :as q]
            [wf.service.command :as cmd])
  (:import (java.util.concurrent.atomic AtomicLong)))

(defn- user-tasks!
  "Completes open user tasks, each node taking its share by task id."
  [ld node idx]
  (let [t (Thread.
           ^Runnable
           (fn []
             (while (not @(:stop ld))
               (try
                 (doseq [{:keys [task_id run_id]}
                         (env/q (:ds node) "SELECT task_id, run_id FROM wf.tasks WHERE open
                                           AND abs(hashtext(task_id::text)) % 2 = ? LIMIT 20" idx)]
                   (cmd/execute! (:command node) run_id {:type :task/complete :task-id task_id})
                   (.incrementAndGet ^AtomicLong (:completed ld)))
                 (catch Throwable t (load/failed! ld "task" t)))
               (Thread/sleep 200))))]
    (.start t)
    t))

(defn- queries!
  "A task list and a history list every 250 ms; latencies in `rec`, failures counted."
  [ld node rec]
  (let [engine (q/engine :postgres)
        specs [{:first-result 0 :max-results 50 :entity :task :filter {"candidateGroup" "g1"}
                :sort [{:by "created" :order "desc"}]}
               {:first-result 0 :max-results 50 :entity :history-process-instance :filter {}
                :sort [{:by "startTime" :order "desc"}]}]
        t (Thread.
           ^Runnable
           (fn []
             (while (not @(:stop ld))
               (doseq [spec specs]
                 (let [t0 (System/nanoTime)]
                   (try (q/fetch! (:ds node) engine spec)
                        (env/record! rec (- (System/nanoTime) t0))
                        (catch Throwable t (load/failed! ld "query" t)))))
               (Thread/sleep 250))))]
    (.start t)
    t))

(defn- seal-lags
  "Seconds from an event's commit to the seal covering it: p50, p99, max."
  [db]
  (env/q1 db "WITH s AS (SELECT created_at, last_event_id,
                                coalesce(lag(last_event_id) OVER (ORDER BY seal_id), 0) AS prev
                         FROM wf.seals)
              SELECT count(*) AS n,
                     percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM s.created_at - e.recorded_at)) AS p50,
                     percentile_cont(0.99) WITHIN GROUP (ORDER BY extract(epoch FROM s.created_at - e.recorded_at)) AS p99,
                     max(extract(epoch FROM s.created_at - e.recorded_at)) AS max
              FROM wf.events e JOIN s ON e.event_id > s.prev AND e.event_id <= s.last_event_id"))

(defn- failover!
  [opts admin kind]
  (case kind
    "restart" (let [c (get opts "container" "wfbench-pg")
                    t0 (System/nanoTime)
                    r (sh/sh "docker" "restart" "-t" "0" c)]
                (println (format "FAILOVER: docker restart %s took %.1f s, exit %s" c (/ (env/since-ms t0) 1000.0) (:exit r))))
    "terminate" (let [n (count (env/q admin "SELECT pg_terminate_backend(pid) AS t FROM pg_stat_activity
                                             WHERE datname = current_database() AND pid <> pg_backend_pid()
                                             AND application_name <> ''
                                             AND application_name NOT LIKE 'PostgreSQL%'
                                             AND application_name <> 'admin'"))]
                  (println "FAILOVER: terminated" n "service connections"))))

(defn soak
  [cfg opts]
  (let [minutes (double (env/opt opts "minutes" 30))
        rate (env/opt opts "rate" 40)
        human (env/opt opts "human" 10)
        fail (get opts "failover")
        fail-at (double (env/opt opts "failover-at" 10))
        {:keys [nodes defs admin] :as e} (load/two-nodes cfg {:pool-size 20 :lock-ms 20000})
        ld (load/load-state)
        stop-sampler (load/backlog-sampler ld admin)
        sealer (env/start-sealer (:cfg e) 60000)
        groups (load/start-load! ld nodes (get defs "work")
                                 {:rate rate :starters 3 :workers 6 :cap 600 :work-ms 20 :lock-ms 20000})
        humans (for [n nodes]
                 (Thread. ^Runnable
                  (fn []
                    (let [interval (long (/ 1e9 (/ human (count nodes))))]
                      (loop [due (System/nanoTime) k 0]
                        (when-not (or @(:stop ld) @(:stop-starts ld))
                          (let [now (System/nanoTime)]
                            (if (< now due)
                              (do (Thread/sleep (long (min 20 (max 1 (quot (- due now) 1000000))))) (recur due k))
                              (do (try (load/start-run! n (get defs "human") k)
                                       (.incrementAndGet ^AtomicLong (:started ld))
                                       (catch Throwable t (load/failed! ld "start-human" t)))
                                  (recur (+ due interval) (inc k)))))))))))
        qrec (env/recorder)
        workers (doall (concat (map-indexed (fn [i n] (user-tasks! ld n i)) nodes)
                               (map #(queries! ld % qrec) nodes)))
        samples (atom [])
        t0 (System/nanoTime)
        failed? (atom false)
        sample! (fn []
                  (System/gc)
                  (let [s {:min (/ (env/since-ms t0) 60000.0) :heap (env/heap-mb)
                           :pools (mapv (comp env/pool-stats :ds) nodes)
                           :queue (env/queue-depth admin)
                           :seal (let [st (seal/status {:ds admin :kind :postgres})]
                                   {:unsealed (:unsealed-events st) :oldest (:oldest-unsealed-age-seconds st)})
                           :conns (:n (env/q1 admin "SELECT count(*) AS n FROM pg_stat_activity WHERE datname = current_database()"))
                           :started (.get ^AtomicLong (:started ld)) :completed (.get ^AtomicLong (:completed ld))
                           :errors (.get ^AtomicLong (:errors ld))}]
                    (swap! samples conj s)
                    (println (pr-str s))
                    (flush)))
        stop-s (env/every 10000 (fn []
                                  (when (and fail (not @failed?) (> (/ (env/since-ms t0) 60000.0) fail-at))
                                    (reset! failed? true)
                                    (failover! opts admin fail))
                                  (sample!)))]
    (doseq [^Thread t humans] (.start t))
    (try
      (env/sleep (long (* minutes 60000)))
      (finally
        (stop-s)
        (load/stop-starts! ld)
        (println "drained" (load/drain! admin 300))
        (reset! (:stop ld) true)
        (doseq [^Thread t workers] (.join t 5000))
        (load/stop-load! ld groups)
        (doseq [^Thread t humans] (.join t 5000))
        (stop-sampler)
        (env/sleep 70000)
        (let [hs (map :heap @samples)
              n (count hs)
              third (max 1 (quot n 3))
              avg #(/ (reduce + %) (max 1 (count %)))]
          (println (format "heap after GC MB: first third avg %.0f, last third avg %.0f, max %d"
                           (double (avg (take third hs))) (double (avg (take-last third hs))) (apply max hs)))
          (println "max pool waiting" (apply max (map #(apply max (map :waiting (:pools %))) @samples))
                   "max connections" (apply max (map :conns @samples))
                   "max backlog" (apply max (map #(+ (-> % :queue :async) (-> % :queue :external)) @samples))
                   "max oldest unsealed s" (apply max 0 (keep (comp :oldest :seal) @samples))))
        (println "query latency" (env/fmt (env/summary qrec)))
        (println "seal lag (s)" (seal-lags admin))
        (println "integrity" (load/integrity admin (:ring sealer) (.get ^AtomicLong (:started ld))))
        (println "errors" (.get ^AtomicLong (:errors ld)) @(:first-error ld))
        (env/stop-sealer sealer)
        (load/close-env! e)))))

(defn -main
  [& args]
  (let [opts (env/opts-of args)]
    (try
      (env/with-pg opts #(soak % opts))
      (finally (shutdown-agents)))))
