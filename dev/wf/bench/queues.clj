;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.queues
  "Cost of claiming work from a large backlog: the job executor's candidate query and the
   external task fetch (IMPL section 6). Not part of any test run. Needs Docker, or `url=`.

     clojure -M:dev:local:test -m wf.bench.queues [sizes=1000,10000,100000,300000] [explain] [rounds=60]

   For each size loads that many due background jobs and as many external tasks (20 topics, each
   with its run) by SQL, then times the queries as the executor and a fetchAndLock issue them
   (JDBC, warm cache) and, with `explain`, prints their plans."
  (:require [clojure.string :as str]
            [hugsql.core :as hugsql]
            [next.jdbc :as jdbc]
            [wf.bench.env :as env])
  (:import (java.time OffsetDateTime)))

(def ^:private ^:dynamic *topics* 20)

(defn- load!
  "Adds n due background jobs and n external tasks, each job with an open run of the definition."
  [db def-id n from]
  (doseq [kind ["async" "external"]]
    (jdbc/execute!
     db
     [(str "INSERT INTO wf.runs (run_id, open, period, root_id, definition_id, status, started_at, seq)
            SELECT md5('" kind "r' || i)::uuid, true, date_trunc('month', now())::date, md5('" kind "r' || i)::uuid,
                   '" def-id "'::uuid, 'active', now() - interval '1 hour', 1
            FROM generate_series(" (inc from) ", " (+ from n) ") i")])
    (jdbc/execute!
     db
     [(str "INSERT INTO wf.jobs (job_id, kind, definition_id, run_id, root_id, process_step_id, topic, priority,
                                retries, due_at, exclusive, created_at)
            SELECT md5('" kind "j' || i)::uuid, '" kind "', '" def-id "'::uuid, md5('" kind "r' || i)::uuid,
                   md5('" kind "r' || i)::uuid, 'a', "
           (if (= kind "external") (str "'w' || (i % " *topics* ")") "NULL")
           ", (i % 3), " (if (= kind "external") "NULL" "3")
           ", " (if (= kind "external") "NULL" "now() - (i % 3600) * interval '1 second'")
           ", false, now() - (" (+ from n) " - i) * interval '1 millisecond'
            FROM generate_series(" (inc from) ", " (+ from n) ") i")]))
  (jdbc/execute! db ["VACUUM ANALYZE wf.jobs"])
  (jdbc/execute! db ["VACUUM ANALYZE wf.runs"]))

(defn- sqlvec
  [stmts name params]
  ((get-in stmts [(keyword (str (clojure.core/name name) "-sqlvec")) :fn]) params))

(defn- time-ms
  [f]
  (let [t (System/nanoTime)] (f) (/ (- (System/nanoTime) t) 1e6)))

(defn- measure
  [db sv rounds]
  (dotimes [_ 5] (jdbc/execute! db sv))
  (let [ts (vec (sort (repeatedly rounds #(time-ms (fn [] (jdbc/execute! db sv))))))]
    [(env/pct ts 0.5) (env/pct ts 0.95) (peek ts)]))

(defn- cases
  [stmts]
  (let [now (OffsetDateTime/now)
        fetch (fn [priority] (sqlvec stmts :external-candidates
                                     {:topics ["w3"] :now now :limit 100 :offset 0
                                      :use-priority priority :newest 0}))]
    [["executor claim (limit 72)" (sqlvec stmts :job-candidates {:now now :limit 72})]
     ["external fetch, one topic" (fetch 0)]
     ["external fetch, priority" (fetch 1)]
     ["jobs of a closed step" ["SELECT job_id FROM wf.jobs WHERE step_id = ?" (java.util.UUID/randomUUID)]]]))

(defn -main
  [& args]
  (let [opts (env/opts-of args)
        sizes (map parse-long (str/split (get opts "sizes" "1000,10000,100000,300000") #","))
        rounds (parse-long (get opts "rounds" "60"))
        stmts (reduce (fn [m f] (into m (hugsql/map-of-sqlvec-fns f)))
                      {} ["sql/common/jobs.sql"])]
    (try
      (env/with-pg
        opts
        (fn [cfg]
          (let [cfg (env/fresh-db cfg)
                node (env/node cfg {:name "node" :pool-size 4 :jobs? false})
                def-id (get (env/deploy-models! node) "work")
                admin (env/admin cfg)]
            (try
              (loop [[n & more] sizes from 0 loaded 0]
                (when n
                  (load! admin def-id (- n loaded) from)
                  (println (str "\n" n " due background jobs and " n " external tasks"))
                  (doseq [[label sv] (cases stmts)]
                    (let [[p50 p95 mx] (measure admin sv rounds)]
                      (println (format "  %-28s p50 %8.2f ms  p95 %8.2f ms  max %8.2f ms" label p50 p95 mx))
                      (when (get opts "explain")
                        (doseq [r (jdbc/execute! admin (into [(str "EXPLAIN (ANALYZE, BUFFERS) " (first sv))] (rest sv)))]
                          (println "    " (val (first r)))))))
                  (recur more (+ from (- n loaded)) n)))
              (finally (env/stop-node! node) (.close ^java.io.Closeable admin))))))
      (finally (shutdown-agents)))))
