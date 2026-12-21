;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.load
  "Throughput, latency and recovery on PostgreSQL with two engine nodes (IMPL section 6).
   Not part of any test run. Needs Docker (or `url=` of a running PostgreSQL 16).

     clojure -M:dev:local:test -m wf.bench.load throughput [secs=60] [warmup=15] [rate=0] [starters=6] [workers=6]
     clojure -M:dev:local:test -m wf.bench.load wake [count=300] [rate=0]
     clojure -M:dev:local:test -m wf.bench.load recovery [lock-ms=10000]

   Each node is an in-process service instance (pool, command service, job executor, external task
   service) on its own connection pool; the load runs through the service functions, not HTTP.
   A run is: start, an external task, a background step, a gateway, the end. `rate` is runs per
   second started over both nodes (0: as fast as the backlog allows)."
  (:require [clojure.string :as str]
            [wf.audit.verify :as verify]
            [wf.bench.env :as env]
            [wf.engine.driver :as d]
            [wf.service.command :as cmd]
            [wf.service.external :as external])
  (:import (java.time Instant)
           (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.atomic AtomicLong)))

;;; Load

(defn load-state
  []
  {:stop (atom false) :stop-starts (atom false)
   :started (AtomicLong.) :completed (AtomicLong.) :errors (AtomicLong.)
   :start-rec (env/recorder) :complete-rec (env/recorder)
   :backlog (atom 0)
   :first-error (atom nil)})

(defn group
  []
  {:stop (atom false) :threads (atom [])})

(defn- stopped?
  [ld g]
  (or @(:stop ld) @(:stop g)))

(defn- thread!
  [g name f]
  (let [t (doto (Thread. ^Runnable f ^String name) .start)]
    (swap! (:threads g) conj t)
    t))

(defn failed!
  [{:keys [errors first-error]} what ^Throwable t]
  (.incrementAndGet ^AtomicLong errors)
  (compare-and-set! first-error nil (str what ": " (ex-message t))))

(defn start-run!
  [node def-id i]
  (:run-id (cmd/execute! (:command node) nil {:type :run/start :definition-id def-id
                                              :variables (d/->values {"n" i})})))

(defn- starter!
  "One thread starting runs at a steady `interval-ns` (0: whenever the backlog is under `cap`)."
  [ld g node def-id interval-ns cap]
  (loop [due (System/nanoTime) i 0]
    (when-not (or (stopped? ld g) @(:stop-starts ld))
      (let [now (System/nanoTime)]
        (cond
          (> @(:backlog ld) cap) (do (env/sleep 10) (recur (max due now) i))
          (< now due) (do (Thread/sleep (long (min 10 (max 1 (quot (- due now) 1000000))))) (recur due i))
          :else (do (let [t0 (System/nanoTime)]
                      (try (start-run! node def-id i)
                           (env/record! (:start-rec ld) (- (System/nanoTime) t0))
                           (.incrementAndGet ^AtomicLong (:started ld))
                           (catch Throwable t (failed! ld "start" t))))
                    (recur (if (zero? interval-ns) (System/nanoTime) (+ due interval-ns)) (inc i))))))))

(defn worker!
  "Fetches tasks of `topic` and completes them after `work-ms`; one call per thread. `rec` gets the
   duration of each completion."
  [ld g node topic wid {:keys [work-ms lock-ms rec max-tasks]}]
  (while (not (stopped? ld g))
    (try
      (let [tasks (external/fetch-and-lock (:external node)
                                           {:worker-id wid :max-tasks (or max-tasks 10) :wait-ms 1000
                                            :topics [{:topic topic :lock-ms (or lock-ms 60000)}]}
                                           {:client-gone? #(stopped? ld g)})]
        (doseq [t tasks]
          (when (pos? (or work-ms 0)) (Thread/sleep (long work-ms)))
          (let [t0 (System/nanoTime)]
            (external/complete! (:external node) (:job-id t) {:worker-id wid :variables {}} {})
            (when rec (env/record! rec (- (System/nanoTime) t0)))
            (.incrementAndGet ^AtomicLong (:completed ld)))))
      (catch Throwable t
        (failed! ld "complete" t)
        (Thread/sleep 50)))))

(defn start-load!
  "Starters and workers on every node. Returns the groups, one per node, keyed by node name."
  [ld nodes def-id {:keys [rate starters workers cap work-ms lock-ms max-tasks]}]
  (let [per-thread (when (pos? rate) (/ 1e9 (/ rate (* (count nodes) starters))))]
    (into {}
          (for [n nodes
                :let [g (group)]]
            (do (dotimes [i starters]
                  (thread! g (str (:name n) "-starter-" i)
                           #(starter! ld g n def-id (long (or per-thread 0)) cap)))
                (dotimes [i workers]
                  (thread! g (str (:name n) "-worker-" i)
                           #(worker! ld g n "w" (str (:name n) "-w" i)
                                     {:work-ms work-ms :lock-ms lock-ms :max-tasks max-tasks
                                      :rec (:complete-rec ld)})))
                [(:name n) g])))))

(defn stop-starts!
  "No more runs; the workers keep going. Waits for the start commands in flight."
  [ld]
  (reset! (:stop-starts ld) true)
  (env/sleep 3000))

(defn stop-load!
  [ld groups]
  (reset! (:stop ld) true)
  (doseq [g (vals groups), ^Thread t @(:threads g)] (.join t 15000)))

(defn open-runs
  [db]
  (:n (env/q1 db "SELECT count(*) AS n FROM wf.runs WHERE open")))

(defn drain!
  "Waits (up to `secs`) until no run is open; true when all ended."
  [db secs]
  (let [end (+ (System/currentTimeMillis) (* 1000 secs))]
    (loop []
      (cond (zero? (open-runs db)) true
            (> (System/currentTimeMillis) end) false
            :else (do (env/sleep 250) (recur))))))

(defn backlog-sampler
  "Keeps (:backlog ld) current; returns the stop fn."
  [ld db]
  (env/every 250 #(let [{:keys [async external]} (env/queue-depth db)]
                    (reset! (:backlog ld) (+ async external)))))

(defn integrity
  "Checks after a drained run: every run started ended, no job completed twice, hash chains and
   seals verify. Returns a map; :ok? is the conjunction."
  [db ring started]
  (let [runs (:n (env/q1 db "SELECT count(*) AS n FROM wf.runs WHERE definition_id IN (SELECT definition_id FROM wf.definitions WHERE model_key IN ('work', 'slow', 'human'))"))
        ended (:n (env/q1 db "SELECT count(*) AS n FROM wf.runs r WHERE NOT r.open AND r.status = 'completed' AND r.definition_id IN (SELECT definition_id FROM wf.definitions WHERE model_key IN ('work', 'slow', 'human'))"))
        dup-jobs (:n (env/q1 db "SELECT count(*) AS n FROM (SELECT subject_id FROM wf.events WHERE type = 'job/completed' GROUP BY subject_id HAVING count(*) > 1) x"))
        dup-steps (:n (env/q1 db "SELECT count(*) AS n FROM (SELECT stream_id, data::jsonb->>'step-id' FROM wf.events WHERE type = 'step/completed' GROUP BY 1, 2 HAVING count(*) > 1) x"))
        left (:n (env/q1 db "SELECT count(*) AS n FROM wf.jobs"))
        v (when ring (verify/verify {:ds db :kind :postgres :ring ring} {}))]
    (cond-> {:runs runs :ended ended :started started :duplicate-jobs dup-jobs
             :duplicate-step-completions dup-steps :jobs-left left}
      v (assoc :verify-ok (:ok v) :seals (:seals v) :streams (:streams v) :events (:events v)
               :unsealed (:unsealed-events v))
      true (assoc :ok? (and (= runs ended) (zero? dup-jobs) (zero? dup-steps) (zero? left)
                            (or (nil? v) (:ok v)))))))

;;; Setup

(defn two-nodes
  "Fresh database, migrated and seeded with the models; two nodes. opts: node options; with
   :existing? the database of `cfg` is used as it is."
  [cfg opts]
  (let [cfg (if (:existing? opts) cfg (env/fresh-db cfg))
        a (env/node cfg (assoc opts :name "nodeA"))
        b (env/node cfg (assoc opts :name "nodeB"))
        defs (env/deploy-models! a)]
    {:cfg cfg :nodes [a b] :defs defs :admin (env/admin cfg)}))

(defn close-env!
  [{:keys [nodes admin]}]
  (doseq [n nodes] (try (env/stop-node! n) (catch Throwable _)))
  (.close ^java.io.Closeable admin))

;;; Scenarios

(defn- top-statements
  "The statements that took the most time since the last reset."
  [db n]
  (env/q db (str "SELECT calls, round((total_exec_time + total_plan_time)::numeric) AS total_ms,
                         round(mean_exec_time::numeric, 2) AS mean_ms, round(mean_plan_time::numeric, 2) AS plan_ms,
                         rows, left(regexp_replace(query, '\\s+', ' ', 'g'), 110) AS query
                  FROM pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
                  ORDER BY total_exec_time + total_plan_time DESC LIMIT " n)))

(defn throughput
  [cfg opts]
  (let [secs (long (env/opt opts "secs" 60))
        warmup (long (env/opt opts "warmup" 15))
        rate (env/opt opts "rate" 0)
        {:keys [nodes defs admin] :as e} (two-nodes cfg {:pool-size (long (env/opt opts "pool" 20))})
        _ (env/create-partitions! admin (long (env/opt opts "partitions" 0)))
        ld (load-state)
        stop-sampler (backlog-sampler ld admin)
        sealer (env/start-sealer (:cfg e) 5000)
        groups (start-load! ld nodes (get defs "work")
                            {:rate rate :starters (long (env/opt opts "starters" 6))
                             :workers (long (env/opt opts "workers" 6)) :cap (long (env/opt opts "cap" 300))})]
    (try
      (env/sleep (* 1000 warmup))
      (env/q admin "SELECT pg_stat_statements_reset()")
      (let [t0 (Instant/now)
            c0 [(.get ^AtomicLong (:started ld)) (.get ^AtomicLong (:completed ld))]
            ev0 (env/event-count admin)
            cpu0 [(env/jvm-cpu-s) (env/pg-cpu-s admin)]
            ts (System/nanoTime)]
        (.clear ^java.util.Collection (:start-rec ld))
        (.clear ^java.util.Collection (:complete-rec ld))
        (let [samples (atom [])
              [waits stop-waits] (env/wait-sampler admin)
              ;; the sampler takes every lock manager partition: only with locks=1, and expect lower throughput
              [locks stop-locks] (if (pos? (env/opt opts "locks" 0))
                                   (env/lock-sampler admin)
                                   [(atom {:n 0 :sum 0 :max 0}) (fn [])])
              stop (env/every 5000 #(swap! samples conj {:heap (env/heap-mb) :queue (env/queue-depth admin)
                                                         :pools (mapv (comp env/pool-stats :ds) nodes)}))]
          (env/sleep (* 1000 secs))
          (stop)
          (stop-waits)
          (stop-locks)
          (println "backend states (samples)" (take 10 (sort-by (comp - val) @waits)))
          (println (format "relation locks per busy backend: mean %.1f max %d (%d samples)"
                           (double (/ (:sum @locks) (max 1 (:n @locks)))) (:max @locks) (:n @locks)))
          (let [t1 (Instant/now)
                dt (/ (- (System/nanoTime) ts) 1e9)
                started (- (.get ^AtomicLong (:started ld)) (first c0))
                completed (- (.get ^AtomicLong (:completed ld)) (second c0))
                steps (env/step-completions admin t0 t1)
                events (- (env/event-count admin) ev0)]
            (println (format "window %.1f s, %d runs started (%.1f/s), %d external completions (%.1f/s)"
                             dt started (/ started dt) completed (/ completed dt)))
            (println (format "STEP COMPLETIONS %d = %.1f/s; events %.1f/s; errors %d %s"
                             steps (/ steps dt) (/ events dt) (.get ^AtomicLong (:errors ld)) @(:first-error ld)))
            (let [jvm (- (env/jvm-cpu-s) (first cpu0))
                  pg (some-> (env/pg-cpu-s admin) (- (second cpu0)))]
              (println (format "CPU: service JVM %.2f cores (%.2f ms/step); PostgreSQL %s"
                               (/ jvm dt) (/ (* 1000 jvm) steps)
                               (if pg (format "%.2f cores (%.2f ms/step)" (/ pg dt) (/ (* 1000 pg) steps)) "n/a"))))
            (println "start run command:" (env/fmt (env/summary (:start-rec ld))))
            (println "external complete:" (env/fmt (env/summary (:complete-rec ld))))
            (println "backlog max" (apply max (map #(+ (-> % :queue :async) (-> % :queue :external)) @samples))
                     "heap MB" (mapv :heap @samples) "pools" (last (map :pools @samples)))
            (doseq [s (top-statements admin 12)] (println (pr-str s))))))
      (finally
        (stop-starts! ld)
        (println "drained" (drain! admin 180))
        (stop-load! ld groups)
        (stop-sampler)
        (env/sleep 6000)
        (println "integrity" (integrity admin (:ring sealer) (.get ^AtomicLong (:started ld))))
        (env/stop-sealer sealer)
        (close-env! e)))))

(defn wake
  "fetchAndLock wake-up: a run is started on node A while pollers on node B wait for its task.
   Measured from the return of the start command, and from its start (which includes the command)."
  [cfg opts]
  (let [n (long (env/opt opts "count" 300))
        rate (env/opt opts "rate" 0)
        {:keys [nodes defs admin] :as e} (two-nodes cfg {:pool-size 20})
        [a b] nodes
        ld (load-state)
        stop-sampler (backlog-sampler ld admin)
        groups (when (pos? rate)
                 (start-load! ld nodes (get defs "work")
                              {:rate rate :starters 6 :workers 6 :cap 300}))
        g (group)
        arrived (ConcurrentHashMap.)
        _pollers (doall (for [i (range 4)]
                          (thread! g (str "poller-" i)
                                   (fn []
                                     (while (not (stopped? ld g))
                                       (try
                                         (doseq [t (external/fetch-and-lock
                                                    (:external b)
                                                    {:worker-id (str "p" i) :max-tasks 1 :wait-ms 30000
                                                     :topics [{:topic "wake" :lock-ms 60000}]}
                                                    {:client-gone? #(stopped? ld g)})]
                                           (.putIfAbsent arrived (:run-id t) (System/nanoTime))
                                           (external/complete! (:external b) (:job-id t) {:worker-id (str "p" i)} {}))
                                         (catch Throwable t (failed! ld "poll" t))))))))
        after-start (env/recorder)
        from-start (env/recorder)]
    (try
      (env/sleep 2000)
      (when groups (env/sleep 15000))
      (dotimes [_ n]
        (let [t0 (System/nanoTime)
              r (start-run! a (get defs "wake") 0)
              t1 (System/nanoTime)]
          (loop [k 0]
            (let [t (.get arrived r)]
              (cond t (do (env/record! after-start (max 0 (- t t1)))
                          (env/record! from-start (- t t0)))
                    (< k 400) (do (env/sleep 5) (recur (inc k)))
                    :else (println "no wake-up in 2 s for" r))))
          (env/sleep (+ 20 (rand-int 150)))))
      (println (str "wake-up " (if groups (str "under load, " rate " runs/s") "idle") ", " n " runs"))
      (println "  after the start command returned:" (env/fmt (env/summary after-start)))
      (println "  from the start of the command:   " (env/fmt (env/summary from-start)))
      (println "  errors" (.get ^AtomicLong (:errors ld)) @(:first-error ld))
      (finally
        (reset! (:stop ld) true)
        (doseq [^Thread t @(:threads g)] (.join t 35000))
        (when groups (stop-load! ld groups))
        (stop-sampler)
        (close-env! e)))))

(defn recovery
  "Kills node A mid-run, with locks held by its executor and workers, and times the others."
  [cfg opts]
  (let [lock-ms (long (env/opt opts "lock-ms" 10000))
        {:keys [nodes defs admin] :as e} (two-nodes cfg {:pool-size 20 :lock-ms lock-ms :poll-ms 2000 :slow-ms 300})
        [a _] nodes
        ld (load-state)
        stop-sampler (backlog-sampler ld admin)
        sealer (env/start-sealer (:cfg e) 5000)
        groups (start-load! ld nodes (get defs "slow")
                            {:rate 30 :starters 3 :workers 12 :cap 200 :work-ms 200 :max-tasks 2
                             :lock-ms lock-ms})]
    (try
      (env/sleep 20000)
      (let [owner (:owner (:executor a))]
        (env/kill-node! a)
        (reset! (:stop (get groups "nodeA")) true)
        (let [t-kill (System/nanoTime)
              stranded (env/q admin "SELECT job_id, kind, extract(epoch FROM lock_until - now()) AS left_s
                                     FROM wf.jobs WHERE lock_until > now() AND (lock_owner = ? OR lock_owner LIKE 'nodeA-w%')"
                              owner)
              ids (str/join "," (map #(str "'" (:job_id %) "'") stranded))
              by-kind (frequencies (map :kind stranded))]
          (println (format "killed node A: %d jobs held (%s), longest lock left %.1f s of %.1f"
                           (count stranded) by-kind (reduce max 0 (map :left_s stranded)) (/ lock-ms 1000.0)))
          (loop []
            (let [left (if (seq stranded)
                         (:n (env/q1 admin (str "SELECT count(*) AS n FROM wf.jobs WHERE job_id IN (" ids ")")))
                         0)]
              (when (and (pos? left) (< (env/since-ms t-kill) (* 5 lock-ms)))
                (env/sleep 100)
                (recur))))
          (let [t (env/since-ms t-kill)
                longest (reduce max 0 (map :left_s stranded))]
            (println (format "RECOVERY: all jobs held by node A finished %.1f s after the kill, %.1f s after the last lock ran out (lock duration %.1f s)"
                             (/ t 1000) (- (/ t 1000) longest) (/ lock-ms 1000.0))))))
      (env/sleep 10000)
      (finally
        (stop-starts! ld)
        (println "drained" (drain! admin 180))
        (stop-load! ld groups)
        (stop-sampler)
        (env/sleep 6000)
        (println "integrity" (integrity admin (:ring sealer) (.get ^AtomicLong (:started ld))))
        (println "errors" (.get ^AtomicLong (:errors ld)) @(:first-error ld))
        (env/stop-sealer sealer)
        (close-env! e)))))

(defn -main
  [scenario & args]
  (let [opts (env/opts-of args)]
    (try
      (env/with-pg opts
        (fn [cfg]
          (case scenario
            "throughput" (throughput cfg opts)
            "wake" (wake cfg opts)
            "recovery" (recovery cfg opts))))
      (finally (shutdown-agents)))))
