-- Aggregate reports of the native API (wf.service.report), PostgreSQL.

-- :name trend-completed-runs :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT date_trunc(:unit, r.ended_at, 'UTC') AS bucket
      FROM wf.runs r
      WHERE NOT r.open AND r.status = 'completed' AND r.ended_at >= :from AND r.ended_at < :to
        AND :snip:authz) b
GROUP BY b.bucket

-- :name trend-new-incidents :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT date_trunc(:unit, i.created_at, 'UTC') AS bucket
      FROM wf.incidents i
      WHERE i.created_at >= :from AND i.created_at < :to AND :snip:authz) b
GROUP BY b.bucket

-- :name run-percentiles :? :*
-- Durations in microseconds.
SELECT g.definition_id, g.total, g.p50, g.p90, g.p95, d.model_key, d.version, d.name
FROM (SELECT b.definition_id, COUNT(*) AS total,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY b.us) AS p50,
       percentile_cont(0.9) WITHIN GROUP (ORDER BY b.us) AS p90,
       percentile_cont(0.95) WITHIN GROUP (ORDER BY b.us) AS p95
      FROM (SELECT r.definition_id, EXTRACT(EPOCH FROM (r.ended_at - r.started_at)) * 1000000 AS us
            FROM wf.runs r
            WHERE NOT r.open AND r.status = 'completed' AND r.ended_at >= :from AND r.ended_at < :to
              AND :snip:definition AND :snip:authz) b
      GROUP BY b.definition_id) g
LEFT JOIN wf.definitions d ON d.definition_id = g.definition_id

-- :name run-percentile-trend :? :*
SELECT b.bucket, COUNT(*) AS total,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY b.us) AS p50,
       percentile_cont(0.9) WITHIN GROUP (ORDER BY b.us) AS p90,
       percentile_cont(0.95) WITHIN GROUP (ORDER BY b.us) AS p95
FROM (SELECT date_trunc('day', r.ended_at, 'UTC') AS bucket, EXTRACT(EPOCH FROM (r.ended_at - r.started_at)) * 1000000 AS us
      FROM wf.runs r
      WHERE NOT r.open AND r.status = 'completed' AND r.ended_at >= :from AND r.ended_at < :to
        AND :snip:definition AND :snip:authz) b
GROUP BY b.bucket

-- :name step-percentiles :? :*
SELECT b.process_step_id, MAX(b.step_name) AS step_name, MAX(b.step_type) AS step_type,
       COUNT(*) AS total,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY b.us) AS p50,
       percentile_cont(0.9) WITHIN GROUP (ORDER BY b.us) AS p90,
       percentile_cont(0.95) WITHIN GROUP (ORDER BY b.us) AS p95
FROM (SELECT s.process_step_id, s.step_name, s.step_type, EXTRACT(EPOCH FROM (s.ended_at - s.started_at)) * 1000000 AS us
      FROM wf.steps s
      WHERE NOT s.open AND s.status = 'completed' AND s.ended_at >= :from AND s.ended_at < :to
        AND s.definition_id = :definition-id AND :snip:authz) b
GROUP BY b.process_step_id

-- :name closed-step-heat :? :*
-- A closed step that started in the window also ended after its start, so one index serves both.
SELECT b.process_step_id,
       COUNT(*) FILTER (WHERE b.started_at >= :from) AS visits,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY b.us)
         FILTER (WHERE b.status = 'completed') AS p50
FROM (SELECT s.process_step_id, s.status, s.started_at, EXTRACT(EPOCH FROM (s.ended_at - s.started_at)) * 1000000 AS us
      FROM wf.steps s
      WHERE NOT s.open AND s.ended_at >= :from AND s.definition_id = :definition-id AND :snip:authz) b
GROUP BY b.process_step_id

-- :name decision-days :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT date_trunc('day', dc.evaluated_at, 'UTC') AS bucket
      FROM wf.decisions dc
      WHERE dc.definition_id = :definition-id AND dc.evaluated_at >= :from AND dc.evaluated_at < :to
        AND :snip:authz) b
GROUP BY b.bucket

-- :name job-statistics :? :*
-- Read from the log, which keeps the jobs of hidden runs. An event names no definition: it is the
-- definition stream itself (start timers) or the one the run's first event names. :snip:join is
-- false when neither filter needs it. Latency is from due (else creation) to completion.
SELECT b.bucket,
       COUNT(*) FILTER (WHERE b.type = 'job/completed') AS completed,
       COUNT(*) FILTER (WHERE b.type = 'job/failed') AS failed,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY b.us) AS p50,
       percentile_cont(0.95) WITHIN GROUP (ORDER BY b.us) AS p95
FROM (SELECT date_trunc(:unit, r.at, 'UTC') AS bucket, r.type,
             CASE WHEN c.at IS NOT NULL THEN
               GREATEST(EXTRACT(EPOCH FROM (r.at - COALESCE(CAST(c.data->>'due' AS timestamptz), c.at))) * 1000000, 0)
             END AS us
      FROM (SELECT e.type, e.at, e.period, e.stream_id, e.subject_id,
                   CASE WHEN e.stream_kind = 'definition' THEN e.stream_id
                        ELSE CAST(s.data->>'definition-id' AS uuid) END AS definition_id
            FROM wf.events e
            LEFT JOIN wf.events s ON :snip:join AND s.period = e.period AND s.stream_id = e.stream_id
              AND s.seq = 1
            WHERE e.type IN ('job/completed', 'job/failed') AND e.at >= :from AND e.at < :to
              AND e.stream_kind <> 'batch'
              AND (e.type = 'job/failed' OR COALESCE(e.data->>'deleted', '') <> 'true')) r
      LEFT JOIN wf.events c ON r.type = 'job/completed' AND c.subject_id = r.subject_id
        AND c.type = 'job/created' AND c.period = r.period AND c.stream_id = r.stream_id
      WHERE :snip:definition AND :snip:authz) b
GROUP BY b.bucket
