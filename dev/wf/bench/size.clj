;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.size
  "Effect of history size on commands and history queries (IMPL section 6). Not part of any test
   run. Needs Docker, or `url=` of a running PostgreSQL 16.

     clojure -M:dev:local:test -m wf.bench.size [scales=100000,1000000] [months=60] [reuse=1] [secs=45] [rounds=100] [url=...]

   Starts from an empty database with `months` monthly partitions. For each scale (cumulative number
   of closed runs) it loads synthetic history with SQL, spread evenly over the months, then measures
   the engine at full speed with two nodes (steps per second, start and complete latency) and the
   history queries without a month (p50, p95). A run of the load is 5 steps, 22 events, 2 variables
   and half a task, so a scale of N runs is about 30 N closed rows. The first measurement is before
   any history. The synthetic events carry no valid hash chain; the database is for timing only."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [wf.audit.seal :as seal]
            [wf.bench.env :as env]
            [wf.bench.load :as load]
            [wf.query :as q])
  (:import (java.time Instant LocalDate)
           (java.util.concurrent.atomic AtomicLong)))

(defn- exec!
  [db sql]
  (jdbc/execute! db [sql]))

(defn- months-back
  "First of the month for each of the last n months, oldest first."
  [n]
  (let [now (.withDayOfMonth (LocalDate/now) 1)]
    (for [i (range (dec n) -1 -1)] (.minusMonths now i))))

(defn- load-month!
  "Closed runs [from, to) of one month, with their steps, variables, tasks and events."
  [db def-id month from to]
  (let [per (fn [sql] (exec! db sql))
        base (str "SELECT i, md5('r' || i)::uuid AS run_id, date '" month "' AS period, "
                  "(date '" month "')::timestamptz + (i % 2400000) * interval '1 second' AS t "
                  "FROM generate_series(" from ", " (dec to) ") i")]
    (per (str "INSERT INTO wf.runs (run_id, open, period, root_id, definition_id, business_key, status, held,
                                   started_at, ended_at, seq)
               SELECT run_id, false, period, run_id, '" def-id "', 'bk' || i, 'completed', false, t, t + interval '1 minute', 22
               FROM (" base ") b"))
    (per (str "INSERT INTO wf.steps (step_id, open, period, run_id, root_id, definition_id, process_step_id, step_type,
                                    status, completes_scope, started_at, ended_at, seq)
               SELECT md5('s' || i || k)::uuid, false, period, run_id, run_id, '" def-id "', 'p' || k, 'task', 'completed',
                      false, t, t + interval '1 second', k
               FROM (" base ") b, generate_series(1, 5) k"))
    (per (str "INSERT INTO wf.variables (variable_id, open, period, run_id, root_id, scope_id, name, type, num_value,
                                        status, hidden, created_at)
               SELECT md5('v' || i || k)::uuid, false, period, run_id, run_id, run_id, 'v' || k, 'long', i,
                      'set', false, t
               FROM (" base ") b, generate_series(1, 2) k"))
    (per (str "INSERT INTO wf.tasks (task_id, open, period, run_id, root_id, definition_id, process_step_id, name,
                                    assignee, priority, status, created_at, ended_at)
               SELECT md5('t' || i)::uuid, false, period, run_id, run_id, '" def-id "', 'u', 'Task ' || (i % 10),
                      'u' || (i % 5000), 50, 'completed', t, t + interval '30 seconds'
               FROM (" base ") b WHERE i % 2 = 0"))
    (per (str "INSERT INTO wf.events (period, event_id, stream_kind, stream_id, seq, root_id, subject_id, type,
                                     version, at, recorded_at, op_id, data_hash, hash)
               SELECT period, nextval('wf.event_ids'), 'run', run_id, k, run_id, md5('s' || i || (k % 5))::uuid,
                      CASE WHEN k % 4 = 0 THEN 'step/completed' WHEN k % 4 = 1 THEN 'step/started' ELSE 'variable/set' END,
                      1, t, t, md5('o' || i || (k / 3))::uuid, sha256(convert_to(i::text || k, 'UTF8')),
                      sha256(convert_to(k::text || i, 'UTF8'))
               FROM (" base ") b, generate_series(1, 22) k"))))

(defn- history-rows
  [db]
  (:n (env/q1 db "SELECT (SELECT count(*) FROM wf.runs WHERE NOT open) + (SELECT count(*) FROM wf.steps WHERE NOT open)
                         + (SELECT count(*) FROM wf.variables WHERE NOT open) + (SELECT count(*) FROM wf.tasks WHERE NOT open)
                         + (SELECT count(*) FROM wf.events) AS n")))

(defn- load-history!
  "Brings the closed runs to `target`. Returns the seconds taken."
  [db def-id months have target]
  (let [t0 (System/nanoTime)
        per (quot (- target have) (count months))]
    (doseq [[k m] (map-indexed vector months)]
      (load-month! db def-id m (+ have 1 (* k per)) (+ have 1 (* (inc k) per))))
    (exec! db "VACUUM ANALYZE")
    (/ (env/since-ms t0) 1000.0)))

(defn- baseline-seal!
  "Makes the sealer start after the synthetic events."
  [db]
  (exec! db "DELETE FROM wf.seals")
  (exec! db "INSERT INTO wf.seals (seal_id, last_event_id, heads, root, prev_hash, hash, key_id, signature, created_at)
             SELECT 1, coalesce(max(event_id), 0), '\\x'::bytea, sha256('x'::bytea), NULL, sha256('y'::bytea), 'baseline',
                    '\\x'::bytea, now() FROM wf.events"))

(defn- engine-load
  "Two nodes at full speed for `secs` after a warmup; returns the figures."
  [e secs]
  (let [{:keys [nodes defs admin]} e
        ld (load/load-state)
        stop-sampler (load/backlog-sampler ld admin)
        groups (load/start-load! ld nodes (get defs "work")
                                 {:rate 0 :starters 6 :workers 6 :cap 300})]
    (try
      (env/sleep 15000)
      (.clear ^java.util.Collection (:start-rec ld))
      (.clear ^java.util.Collection (:complete-rec ld))
      (let [t0 (Instant/now) ts (System/nanoTime)]
        (env/sleep (* 1000 secs))
        (let [t1 (Instant/now)
              dt (/ (- (System/nanoTime) ts) 1e9)
              steps (env/step-completions admin t0 t1)]
          {:steps-per-s (/ steps dt)
           :start (env/summary (:start-rec ld))
           :complete (env/summary (:complete-rec ld))
           :errors (.get ^AtomicLong (:errors ld))}))
      (finally
        (load/stop-starts! ld)
        (load/drain! admin 120)
        (load/stop-load! ld groups)
        (stop-sampler)))))

(defn- cases
  "[label spec-fn kind]: `kind` :count or :fetch; :sql for a raw statement."
  [scale months]
  (let [bk #(str "bk" (inc (rand-int scale)))
        page {:first-result 0 :max-results 50 :open :any}
        newest [{:by "startTime" :order "desc"}]
        month-start (fn [] (let [m (nth months (rand-int (count months)))]
                             [(str m "T00:00:00.000+0000") (str (.plusMonths ^LocalDate m 1) "T00:00:00.000+0000")]))]
    [["process instances, newest 50" #(merge page {:entity :history-process-instance :filter {} :sort newest}) :fetch]
     ["finished instances of one definition" #(merge page {:entity :history-process-instance
                                                           :filter {"processDefinitionKey" "work" "finished" true} :sort newest}) :fetch]
     ["instance by business key" #(merge page {:entity :history-process-instance
                                               :filter {"processInstanceBusinessKey" (bk)}}) :fetch]
     ["instances started in one month" #(let [[a b] (month-start)]
                                          (merge page {:entity :history-process-instance
                                                       :filter {"startedAfter" a "startedBefore" b} :sort newest})) :fetch]
     ["tasks of one assignee, newest 50" #(merge page {:entity :history-task
                                                       :filter {"taskAssignee" (str "u" (rand-int 5000)) "finished" true}
                                                       :sort [{:by "endTime" :order "desc"}]}) :fetch]
     ["count: instances of one definition" #(merge page {:entity :history-process-instance
                                                         :filter {"processDefinitionKey" "work"}}) :count]
     ["one run's events, no period" [:sql "SELECT event_id, type, at FROM wf.events WHERE stream_id = md5(?)::uuid ORDER BY seq"
                                     #(str "r" (inc (rand-int scale)))] :sql]
     ["events of one subject" [:sql "SELECT event_id, type FROM wf.events WHERE subject_id = md5(?)::uuid LIMIT 50"
                               #(str "s" (inc (rand-int scale)) (inc (rand-int 5)))] :sql]]))

(defn- measure-queries
  [db scale months rounds]
  (let [engine (q/engine :postgres)]
    (doall
     (for [[label spec kind] (cases scale months)
           :let [rec (env/recorder)
                 run! (fn []
                        (let [t0 (System/nanoTime)]
                          (case kind
                            :fetch (q/fetch! db engine (spec))
                            :count (q/count! db engine (spec))
                            :sql (let [[_ sql f] spec] (jdbc/execute! db [sql (f)])))
                          (- (System/nanoTime) t0)))]]
       (do (dotimes [_ 5] (run!))
           (let [start (System/nanoTime)]
             (loop [n 0]
               (when (and (< n rounds) (or (< n 20) (< (- (System/nanoTime) start) 20e9)))
                 (env/record! rec (run!))
                 (recur (inc n)))))
           (assoc (env/summary rec) :label label))))))

(defn- print-queries
  [rows]
  (println "| Query | p50 ms | p95 ms | max ms |\n| --- | --- | --- | --- |")
  (doseq [{:keys [label p50 p95 max]} rows]
    (println (format "| %s | %.1f | %.1f | %.1f |" label (double p50) (double p95) (double max)))))

(defn- db-size
  [db]
  (:s (env/q1 db "SELECT pg_size_pretty(pg_database_size(current_database())) AS s")))

(defn size
  [cfg opts]
  (let [scales (map parse-long (str/split (get opts "scales" "100000,1000000") #","))
        n-months (parse-long (get opts "months" "60"))
        secs (long (env/opt opts "secs" 45))
        rounds (long (env/opt opts "rounds" 100))
        months (vec (months-back n-months))
        e (load/two-nodes cfg {:pool-size 20 :existing? (some? (get opts "reuse"))})
        {:keys [admin defs]} e]
    (try
      (doseq [m months] (exec! admin (str "SELECT wf.create_partition(date '" m "')")))
      (doseq [phase (if (get opts "reuse") scales (cons 0 scales))]
        (when (pos? phase)
          (let [have (:n (env/q1 admin "SELECT count(*) AS n FROM wf.runs WHERE NOT open AND business_key LIKE 'bk%'"))
                s (load-history! admin (get defs "work") months have phase)]
            (baseline-seal! admin)
            (println (format "\nloaded %d closed runs in %.0f s" phase s))))
        (println (format "\n== %d closed runs (%d history rows), database %s, %d months"
                         phase (history-rows admin) (db-size admin) n-months))
        (print-queries (measure-queries admin (max phase 1) months rounds))
        (let [t0 (System/nanoTime)
              st (seal/status {:ds admin :kind :postgres})]
          (println (format "seal status: %.0f ms, %s unsealed events" (env/since-ms t0) (:unsealed-events st))))
        (let [r (engine-load e secs)]
          (println (format "engine, two nodes at full speed: %.1f step completions/s, errors %d" (:steps-per-s r) (:errors r)))
          (println "  start run:" (env/fmt (:start r)))
          (println "  external complete:" (env/fmt (:complete r)))))
      (finally (load/close-env! e)))))

(defn -main
  [& args]
  (let [opts (env/opts-of args)]
    (try
      (env/with-pg opts #(size % opts))
      (finally (shutdown-agents)))))
