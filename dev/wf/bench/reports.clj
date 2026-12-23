;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.reports
  "Latency of the report queries (UI-IMPL Phases 9 and 10, target p95 1.5 s): the data of
   wf.bench.ui plus steps, open tasks and jobs, job events, decision evaluations of the last
   30 days and batches, requested through the Ring handler. Not part of any test run.

     clojure -M:dev:local:test -m wf.bench.reports [runs=100000] [closed=200000] [decisions=100000] [rounds=50]
       [history=0]                      older months of closed steps, copies of the last 30 days
     [url=<jdbc url> user= password=]   use a running PostgreSQL (a new database each time)"
  (:require [next.jdbc :as jdbc]
            [wf.bench.env :as env]
            [wf.bench.ui :as ui]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource])
  (:import (java.time Instant)))

;;; Data

(def ^:private step-rows
  "(VALUES (1, 's', 'startEvent'), (2, 'check', 'serviceTask'), (3, 'work', 'userTask'),
           (4, 'notify', 'serviceTask'), (5, 'e', 'endEvent')) AS p(n, step, type)")

(defn- event-insert
  "An insert of one event per row of `from`; the other arguments are SQL expressions."
  [{:keys [period kind stream seq subject type at data from]}]
  (str "INSERT INTO wf.events (period, event_id, stream_kind, stream_id, seq, root_id, subject_id, type,
          version, at, recorded_at, op_id, data, data_hash, hash)
        SELECT " period ", nextval('wf.event_ids'), '" kind "', " stream ", " seq ", " stream ", " subject
       ", '" type "', 1, " at ", " at ", gen_random_uuid(), " data ", '\\x00', '\\x00' FROM " from))

(defn- job-events
  "job/created and job/completed of job n of every completed run, `after` its start."
  [n seq after]
  (let [job (str "md5(r.run_id::text || 'job" n "')::uuid")
        from "wf.runs r WHERE NOT r.open"
        ev (fn [type seq at data]
             (event-insert {:period "r.period" :kind "run" :stream "r.run_id" :seq seq :subject job
                            :type type :at at :data data :from from}))
        data (str "json_build_object('job-id', " job)]
    [(ev "job/created" seq after (str data ", 'kind', 'async', 'process-step', 'check')"))
     (ev "job/completed" (inc seq) (str after " + random() * interval '20 seconds'") (str data ")"))]))

(defn load-report-data!
  [admin n-decisions]
  (let [exec! (fn [& sqls] (doseq [s sqls] (jdbc/execute! admin [s])))
        now (str "timestamptz '" (Instant/now) "'")
        closed "NOT r.open AND r.status = 'completed'"]
    (exec!
     "SELECT setseed(0.5)"
     ;; wf.bench.ui ends every run after a minute
     (str "UPDATE wf.runs SET ended_at = least(started_at + (60 + power(random(), 3) * 14400) * interval '1 second', "
          now ") WHERE NOT open")
     (str "INSERT INTO wf.steps (step_id, open, period, run_id, root_id, definition_id, process_step_id,
             step_name, step_type, status, started_at, ended_at, seq)
           SELECT md5(r.run_id::text || p.step)::uuid, false, r.period, r.run_id, r.run_id, r.definition_id,
                  p.step, initcap(p.step), p.type, 'completed', s.at,
                  s.at + random() * (r.ended_at - r.started_at) / 5, p.n
           FROM wf.runs r CROSS JOIN " step-rows "
           CROSS JOIN LATERAL (SELECT r.started_at + (p.n - 1) * (r.ended_at - r.started_at) / 5 AS at) s
           WHERE " closed)
     (str "INSERT INTO wf.steps (step_id, open, period, run_id, root_id, definition_id, process_step_id,
             step_name, step_type, status, started_at, ended_at, seq)
           SELECT md5(r.run_id::text || p.step)::uuid, p.step = 'work', date_trunc('month', r.started_at)::date,
                  r.run_id, r.run_id, r.definition_id, p.step, initcap(p.step), p.type,
                  CASE WHEN p.step = 'work' THEN 'active' ELSE 'completed' END, r.started_at,
                  CASE WHEN p.step = 'work' THEN NULL ELSE r.started_at + random() * interval '10 seconds' END, p.n
           FROM wf.runs r CROSS JOIN " step-rows "
           WHERE r.open AND r.business_key LIKE 'order-%' AND p.n <= 3")
     "INSERT INTO wf.tasks (task_id, open, period, run_id, root_id, definition_id, step_id,
        process_step_id, name, status, created_at)
      SELECT md5(r.run_id::text || 'task')::uuid, true, date_trunc('month', r.started_at)::date,
             r.run_id, r.run_id, r.definition_id, md5(r.run_id::text || 'work')::uuid, 'work', 'Work',
             'active', r.started_at
      FROM wf.runs r WHERE r.open AND r.business_key LIKE 'order-%'"
     "INSERT INTO wf.jobs (job_id, kind, definition_id, run_id, root_id, process_step_id, topic,
        retries, due_at, created_at)
      SELECT md5(r.run_id::text || 'open-job')::uuid, k.kind, r.definition_id, r.run_id, r.run_id,
             'check', CASE WHEN k.kind = 'external' THEN 'check' END, 3, r.started_at, r.started_at
      FROM wf.runs r
      JOIN (VALUES (0, 'async'), (1, 'external')) AS k(n, kind)
        ON k.n = substr(r.business_key, 7)::int % 10
      WHERE r.open AND r.business_key LIKE 'order-%'"
     (event-insert {:period "r.period" :kind "run" :stream "r.run_id" :seq 1 :subject "r.run_id"
                    :type "run/started" :at "r.started_at"
                    :data "json_build_object('definition-id', r.definition_id)"
                    :from "wf.runs r WHERE NOT r.open"}))
    (apply exec! (job-events 1 2 "r.started_at"))
    (apply exec! (job-events 2 4 "r.started_at + (r.ended_at - r.started_at) / 2"))
    (exec!
     (event-insert {:period "r.period" :kind "run" :stream "r.run_id" :seq 6
                    :subject "md5(r.run_id::text || 'job2')::uuid" :type "job/failed"
                    :at "r.started_at + (r.ended_at - r.started_at) / 2"
                    :data "json_build_object('job-id', md5(r.run_id::text || 'job2')::uuid, 'retries', 2, 'message', 'boom')"
                    :from "wf.runs r WHERE NOT r.open AND substr(r.business_key, 6)::int % 10 = 0"})
     "INSERT INTO wf.definitions (definition_id, kind, model_key, version, name, deployment_id, file_id)
      VALUES (md5('score')::uuid, 'decision', 'score', 1, 'Score', gen_random_uuid(), gen_random_uuid())"
     (str "INSERT INTO wf.decisions (period, decision_id, definition_id, stream_id, seq, evaluated_at)
           SELECT date_trunc('month', at)::date, md5('decision' || i)::uuid, md5('score')::uuid,
                  md5('stream' || i)::uuid, 1, at
           FROM (SELECT i, " now " - (" n-decisions " - i) * (interval '30 days' / " n-decisions ") AS at
                 FROM generate_series(1, " n-decisions ") i) g")
     (event-insert
      {:period "d.period" :kind "decision" :stream "d.stream_id" :seq 1 :subject "d.decision_id"
       :type "decision/evaluated" :at "d.evaluated_at"
       :data "json_build_object('decision-key', 'score', 'definition-id', d.definition_id, 'hit-policy', 'COLLECT',
                'inputs', json_build_array(
                  json_build_object('id', 'i1', 'label', 'amount', 'value', json_build_object('type', 'long', 'value', (random() * 10000)::int)),
                  json_build_object('id', 'i2', 'label', 'region', 'value', json_build_object('type', 'string', 'value', 'north')),
                  json_build_object('id', 'i3', 'label', 'priority', 'value', json_build_object('type', 'boolean', 'value', true))),
                'outputs', (SELECT json_agg(json_build_object('id', 'o' || n, 'name', 'band' || n, 'label', 'Band',
                              'rule-id', 'rule-' || (1 + abs(hashtext(d.decision_id::text || n)) % 10), 'rule-order', n,
                              'value', json_build_object('type', 'string', 'value', (ARRAY['gold', 'silver', 'bronze'])[n])))
                            FROM generate_series(1, 3) n))"
       :from "wf.decisions d"})
     "VACUUM FULL wf.runs"
     "VACUUM ANALYZE")))

(defn load-batches!
  "200 ended batches and `running` ones, each with `jobs` open execution jobs."
  [admin running jobs]
  (doseq [sql [(str "INSERT INTO wf.batches (batch_id, period, type, total_jobs, created_jobs, jobs_per_seed,
                      items_per_job, config, started_at, ended_at)
                    SELECT md5('batch' || i)::uuid, date_trunc('month', now())::date, 'instance-deletion',
                           " (* 2 jobs) ", " (* 2 jobs) ", 100, 1, '{}', now() - i * interval '1 minute',
                           CASE WHEN i > " running " THEN now() END
                    FROM generate_series(1, " (+ 200 running) ") i")
               (str "INSERT INTO wf.job_definitions (job_definition_id, type, batch_id)
                    SELECT md5('batch-definition' || i)::uuid, 'instance-deletion', md5('batch' || i)::uuid
                    FROM generate_series(1, " running ") i")
               (str "INSERT INTO wf.jobs (job_id, kind, batch_id, job_definition_id, retries, created_at)
                    SELECT md5('batch-job' || i || '-' || n)::uuid, 'batch', md5('batch' || i)::uuid,
                           md5('batch-definition' || i)::uuid, CASE WHEN n % 100 = 0 THEN 0 ELSE 3 END, now()
                    FROM generate_series(1, " running ") i CROSS JOIN generate_series(1, " jobs ") n")
               "VACUUM ANALYZE"]]
    (jdbc/execute! admin [sql])))

(defn- load-history!
  "Closed steps of `months` earlier 30 day periods, which no report range reaches."
  [admin months]
  (jdbc/execute! admin ["SELECT wf.create_partition((now() - g * interval '30 days')::date)
                         FROM generate_series(1, ?) g" (inc months)])
  (jdbc/execute! admin ["INSERT INTO wf.steps (step_id, open, period, run_id, root_id, definition_id,
                           process_step_id, step_name, step_type, status, started_at, ended_at, seq)
                         SELECT gen_random_uuid(), false, date_trunc('month', s.started_at - d.back)::date,
                                s.run_id, s.root_id, s.definition_id, s.process_step_id, s.step_name,
                                s.step_type, s.status, s.started_at - d.back, s.ended_at - d.back, s.seq
                         FROM wf.steps s
                         CROSS JOIN (SELECT g * interval '30 days' AS back FROM generate_series(1, ?) g) d
                         WHERE NOT s.open" months])
  (jdbc/execute! admin ["VACUUM ANALYZE wf.steps"]))

;;; Measurement

(defn- row
  [label user {:keys [items p50 p95 max]}]
  (println (format "| %s | %s | %s | %.0f | %.0f | %.0f |"
                   label user (or items "-") (double p50) (double p95) (double max)))
  (flush))

(defn- cases
  [definition decision]
  (concat
   (for [range ["24h" "7d" "30d"]
         [label path params] [["run percentiles" "/reports/run-percentiles" {}]
                              ["run percentiles, one definition" "/reports/run-percentiles" {"definition-key" "p3"}]
                              ["step percentiles" "/reports/step-percentiles" {"definition-id" definition}]
                              ["step heat" "/reports/step-heat" {"definition-id" definition}]
                              ["backlog" "/reports/backlog" nil]
                              ["decision outcomes" "/reports/decision-outcomes" {"definition-id" decision}]
                              ["job throughput by hour" "/reports/job-throughput" {"unit" "hour"}]
                              ["job throughput by day" "/reports/job-throughput" {"unit" "day"}]
                              ["job throughput, one definition" "/reports/job-throughput" {"definition-key" "p3"}]]
         ;; the backlog has no range
         :when (or params (= "7d" range))]
     [(str label (when params (str ", " range))) path (if params (assoc params "range" range) {})])
   [["batch progress" "/batches" {}]]))

(defn- bench
  [cfg {:strs [rounds] :as opts}]
  (let [n (long (env/opt opts "runs" 100000.0))
        n-closed (long (env/opt opts "closed" 200000.0))
        n-decisions (long (env/opt opts "decisions" 100000.0))
        history (long (env/opt opts "history" 0.0))
        rounds (parse-long (or rounds "50"))
        cfg (env/fresh-db cfg)]
    (with-open [admin (env/admin cfg)
                ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
      (env/create-partitions! admin 2)
      (let [kind :postgres
            command (cmd/service {:ds ds :kind kind :project! proj/project!
                                  :load-model (deploy/model-loader kind)})
            idn (identity/service {:ds ds :kind kind})
            deps {:compat? false :deploy (deploy/service {:ds ds :kind kind :command command})
                  :identity idn}
            _ (identity/seed! idn)
            plain (routes/handler deps)
            secured (ui/secured-handler deps idn)
            keys (mapv #(str "p" %) (range ui/definitions))
            _ (run! #(ui/deploy! plain %) keys)
            templates (mapv #(ui/template! plain %) keys)
            t (System/nanoTime)]
        (ui/grant! idn)
        (ui/load-data! admin templates n 5000 n-closed)
        (load-report-data! admin n-decisions)
        (load-batches! admin 20 1000)
        (identity/create-rule! idn {:type :grant :user-id "lim" :resource-id "score"
                                    :resource-type (identity/resource-types :decision-definition)
                                    :permissions #{:read :read-history}})
        (when (pos? history)
          (load-history! admin history))
        (println (format "%s: %d open runs, %d closed runs, %d decisions; loaded in %.0f s; %d rounds"
                         (:db/url cfg) n n-closed n-decisions (/ (env/since-ms t) 1000.0) rounds))
        (println "| request | user | items | p50 ms | p95 ms | max ms |")
        (println "| --- | --- | --- | --- | --- | --- |")
        (let [id (fn [k]
                   (str (:definition_id (env/q1 admin (str "SELECT definition_id FROM wf.definitions"
                                                           " WHERE model_key = '" k "'")))))]
          (doseq [c (cases (id "p3") (id "score"))
                  [label handler user] [["all" plain nil] ["restricted" secured "lim"]]]
            (row (first c) label (ui/measure handler user c rounds))))))))

(defn -main
  [& args]
  (let [opts (env/opts-of args)]
    (env/with-pg opts #(bench % opts)))
  (shutdown-agents))
