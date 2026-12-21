;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.tasks
  "Task list latency at scale (IMPL section 6: p95 200 ms at 1 million open tasks).
   Not part of any test run. Needs Docker; starts its own PostgreSQL 16.

     clojure -M:dev:test -m wf.bench.tasks [tasks=1000000] [shared-buffers=1GB] [compare] [explain=<label text>] [rounds=200]
     [url=<jdbc url> user= password=]   use a running PostgreSQL, loading only when it is short of tasks

   Loads the data set with SQL, runs each query with random parameters and prints a table
   of p50, p95 and max milliseconds. With `compare` the table is printed twice: without
   and with the indexes of migration 015. `explain` prints the plans of the cases whose label contains the text."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [wf.query :as q]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate])
  (:import (org.testcontainers.postgresql PostgreSQLContainer)))

(def ^:private users 5000)
(def ^:private groups 200)
(def ^:private definitions 100)

(defn- exec!
  [ds & sqls]
  (doseq [s sqls] (jdbc/execute! ds [s])))

(defn- load-data!
  "n open tasks: 60% assigned (2% of them to u0), 40% unassigned with a candidate group (a
   quarter with two) or user; 90% belong to a process instance; every fifth has a variable."
  [ds n]
  (exec! ds
         "INSERT INTO wf.deployments (deployment_id, name, created_at)
         VALUES ('00000000-0000-8000-0000-000000000001', 'bench', now())"
         (str "INSERT INTO wf.definitions (definition_id, kind, model_key, version, deployment_id, file_id)
         SELECT ('00000000-0000-8000-0001-' || lpad(g::text, 12, '0'))::uuid, 'process', 'p' || g, 1,
                '00000000-0000-8000-0000-000000000001', '00000000-0000-8000-0000-000000000002'
         FROM generate_series(1, " definitions ") g")
         (str "INSERT INTO wf.memberships (user_id, group_id)
         SELECT DISTINCT 'u' || k, 'g' || ((k * m) % " groups ")
         FROM generate_series(0, " (dec users) ") k, unnest(ARRAY[1, 7, 13]) m")
         (str "INSERT INTO wf.runs (run_id, open, period, root_id, definition_id, status, started_at, seq)
         SELECT md5('r' || i)::uuid, true, date_trunc('month', now())::date, md5('r' || i)::uuid,
                ('00000000-0000-8000-0001-' || lpad((1 + i % " definitions ")::text, 12, '0'))::uuid,
                'active', now() - (" n " - i) * interval '1 second', 0
         FROM generate_series(1, " n ") i WHERE i % 10 <> 0")
         (str "INSERT INTO wf.tasks (task_id, open, period, run_id, root_id, definition_id, process_step_id,
                name, assignee, priority, due_at, status, created_at)
         SELECT md5('t' || i)::uuid, true, date_trunc('month', now())::date,
                CASE WHEN i % 10 <> 0 THEN md5('r' || i)::uuid END,
                CASE WHEN i % 10 <> 0 THEN md5('r' || i)::uuid END,
                CASE WHEN i % 10 <> 0 THEN ('00000000-0000-8000-0001-' || lpad((1 + i % " definitions ")::text, 12, '0'))::uuid END,
                CASE WHEN i % 10 <> 0 THEN 'review' || (i % 7) END,
                'Task ' || (i % 1000),
                CASE WHEN i % 5 < 3 THEN (CASE WHEN i % 50 = 0 THEN 'u0' ELSE 'u' || (i % " users ") END) END,
                (i * 37) % 101,
                CASE WHEN i % 10 < 7 THEN now() + (i % 30) * interval '1 day' END,
                'active', now() - (" n " - i) * interval '1 second'
         FROM generate_series(1, " n ") i")
         (str "INSERT INTO wf.participants (participant_id, open, period, task_id, role, group_id, added_at)
         SELECT md5('g' || i || '-' || k)::uuid, true, date_trunc('month', now())::date, md5('t' || i)::uuid,
                'candidate', 'g' || ((i / 5 + k * 31) % " groups "), now()
         FROM generate_series(1, " n ") i, generate_series(0, 1) k
         WHERE i % 5 >= 3 AND (k = 0 OR i % 4 = 0)")
         (str "INSERT INTO wf.participants (participant_id, open, period, task_id, role, user_id, added_at)
         SELECT md5('u' || i)::uuid, true, date_trunc('month', now())::date, md5('t' || i)::uuid,
                'candidate', 'u' || (i % " users "), now()
         FROM generate_series(1, " n ") i WHERE i % 5 >= 3 AND i % 10 = 3")
         (str "INSERT INTO wf.variables (variable_id, open, period, run_id, scope_id, task_id, name, type,
                text_value, num_value, status, created_at)
         SELECT md5('v' || i)::uuid, true, date_trunc('month', now())::date, NULL, md5('t' || i)::uuid,
                md5('t' || i)::uuid, 'tag', 'String', 'v' || (i % 100), NULL, 'created', now()
         FROM generate_series(1, " n ") i WHERE i % 5 = 0")))

(defn- statements
  [resource]
  (->> (str/split (slurp (io/resource resource)) #"--;;")
       (map str/trim)
       (remove str/blank?)))

(defn- percentile
  [sorted p]
  (nth sorted (min (dec (count sorted)) (long (Math/ceil (* p (count sorted)))))))

(defn- time-ms
  [f]
  (let [t (System/nanoTime)]
    (f)
    (/ (- (System/nanoTime) t) 1e6)))

(defn- rules
  [user keys]
  (for [k keys] {:type :grant :user-id user :resource-type 6 :resource-id k
                 :permissions #{:read-task}}))

(defn- principal
  []
  {:user-id (str "u" (rand-int users)) :groups [(str "g" (rand-int groups))]})

(defn- scoped
  [spec]
  (let [p (principal)]
    (assoc spec :authz {:principal p
                        :rules (rules (:user-id p) (map #(str "p" %) (range 1 21)))})))

(defn- cases
  []
  (let [u #(str "u" (rand-int users)) g #(str "g" (rand-int groups))
        newest [{:by "created" :order "desc"}]
        page {:first-result 0 :max-results 50}
        list (fn [filter & [sort]] (merge page {:entity :task :filter filter :sort (or sort newest)}))]
    [["my tasks, newest 50" #(list {"assignee" (u)})]
     ["my tasks, the busiest user" #(list {"assignee" "u0"})]
     ["my tasks by due date" #(list {"assignee" (u)} [{:by "dueDate" :order "asc"}])]
     ["candidate group, unassigned, newest 50" #(list {"candidateGroup" (g)})]
     ["candidate groups (3), newest 50" #(list {"candidateGroups" [(g) (g) (g)]})]
     ["candidate user, newest 50" #(list {"candidateUser" (u)})]
     ["candidate group without tasks" #(list {"candidateGroup" "gnone"})]
     ["candidate user without groups" #(list {"candidateUser" "unone"})]
     ["involved user, newest 50" #(list {"involvedUser" (u)})]
     ["name like, newest 50" #(list {"nameLike" (str "Task " (rand-int 10) "%")})]
     ["process instance" #(list {"processInstanceId" (str (java.util.UUID/nameUUIDFromBytes (.getBytes (str (rand-int 1000)))))})]
     ["definition key, priority order" #(list {"processDefinitionKey" (str "p" (inc (rand-int definitions)))}
                                              [{:by "priority" :order "desc"}])]
     ["task variable, newest 50" #(list {"taskVariables" [{:name "tag" :operator "eq" :value (str "v" (rand-int 100))}]})]
     ["page 1000 of my candidate group" #(assoc (list {"candidateGroup" (g)}) :first-result 1000)]
     ["all tasks, newest 50" #(list {})]
     ["all tasks, authorized for 20 definitions" #(scoped (list {}))]
     ["my tasks, authorized" #(scoped (list {"assignee" (u)}))]
     ["candidate group, authorized" #(scoped (list {"candidateGroup" (g)}))]
     ["count: my tasks" #(list {"assignee" (u)}) :count]
     ["count: candidate group" #(list {"candidateGroup" (g)}) :count]
     ["count: all tasks" #(list {}) :count]
     ["count: all tasks, authorized" #(scoped (list {})) :count]]))

(defn- measure
  [ds engine rounds]
  (for [[label spec-fn kind] (cases)
        :let [sample (fn []
                       (let [spec (spec-fn)
                             ms (time-ms #(if (= :count kind) (q/count! ds engine spec) (q/fetch! ds engine spec)))]
                         [ms (pr-str (:filter spec))]))
              _ (dotimes [_ 5] (sample))
              ;; slow cases stop at 15 s, with at least 20 samples
              start (System/nanoTime)
              samples (vec (sort-by first (loop [ss []]
                                            (if (or (>= (count ss) rounds)
                                                    (and (>= (count ss) 20) (> (- (System/nanoTime) start) 15e9)))
                                              ss
                                              (recur (conj ss (sample)))))))
              ts (mapv first samples)]]
    {:label label :p50 (percentile ts 0.5) :p95 (percentile ts 0.95) :max (last ts)
     :worst (second (last samples))}))

(defn- table
  [title results]
  (println (str "\n" title "\n\n| Query | p50 ms | p95 ms | max ms |\n| --- | --- | --- | --- |"))
  (doseq [{:keys [label p50 p95 max worst]} results]
    (println (format "| %s | %.1f | %.1f | %.1f |" label p50 p95 max))
    (when (> max 100) (println "   slowest:" worst)))
  (flush))

(defn- run
  [ds opts args n]
  (migrate/migrate! :postgres ds)
  (if (< (:n (jdbc/execute-one! ds ["SELECT count(*) AS n FROM wf.tasks"])) n)
    (do (println "loading" n "tasks")
        (println "load ms" (time-ms #(load-data! ds n)))
        (exec! ds "VACUUM ANALYZE"))
    (println "using the loaded tasks"))
  (let [engine (q/engine :postgres)
        compare? (some #{"compare"} args)
        up (statements "migrations/postgres/015-task-lists.up.sql")
        down (statements "migrations/postgres/015-task-lists.down.sql")
        rounds (parse-long (get opts "rounds" "200"))]
    (when compare?
      (apply exec! ds down)
      (exec! ds "VACUUM ANALYZE")
      (table "Without migration 015" (measure ds engine rounds))
      (apply exec! ds up)
      (exec! ds "VACUUM ANALYZE"))
    (when-not (get opts "explain")
      (table (str (when compare? "With migration 015") " (" n " open tasks)") (measure ds engine rounds)))
    (when-let [only (get opts "explain")]
      (doseq [[label spec-fn kind] (cases)
              :when (str/includes? label only)
              :let [spec (spec-fn)
                    [sql & ps] (if (= :count kind) (q/count-sqlvec engine spec) (q/select-sqlvec engine spec))]]
        (println "\n" label "\n" sql "\n" (pr-str ps))
        (doseq [r (jdbc/execute! ds (into [(str "EXPLAIN (ANALYZE, BUFFERS) " sql)] ps))]
          (println (val (first r))))))))

(defn -main
  [& args]
  (let [opts (into {} (map #(str/split % #"=" 2)) (remove #{"compare"} args))
        n (parse-long (get opts "tasks" "1000000"))]
    (if-let [url (get opts "url")]
      (with-open [ds (datasource/open {:db/kind :postgres :db/url url :db/user (get opts "user" "test")
                                       :db/password (get opts "password" "test") :db/pool {:max-size 4}})]
        (run ds opts args n))
      (let [c (doto (PostgreSQLContainer. "postgres:16")
                (.withCommand (into-array String ["postgres" "-c" (str "shared_buffers=" (get opts "shared-buffers" "1GB"))
                                                  "-c" "max_wal_size=4GB" "-c" "fsync=off"]))
                .start)]
        (try
          (with-open [ds (datasource/open {:db/kind :postgres :db/url (.getJdbcUrl c) :db/user (.getUsername c)
                                           :db/password (.getPassword c) :db/pool {:max-size 4}})]
            (run ds opts args n))
          (finally (.stop c)))))))
