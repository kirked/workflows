-- Aggregate reports of the native API (wf.service.report), H2.
-- H2 takes the date_trunc field only as a keyword, hence the raw unit (HOUR or DAY).

-- :name trend-completed-runs :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT DATE_TRUNC(:sql:unit, r.ended_at AT TIME ZONE 'UTC') AS bucket
      FROM wf.runs r
      WHERE NOT r.open AND r.status = 'completed' AND r.ended_at >= :from AND r.ended_at < :to
        AND :snip:authz) b
GROUP BY b.bucket

-- :name trend-new-incidents :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT DATE_TRUNC(:sql:unit, i.created_at AT TIME ZONE 'UTC') AS bucket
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
      FROM (SELECT r.definition_id, DATEDIFF(MICROSECOND, r.started_at, r.ended_at) AS us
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
FROM (SELECT DATE_TRUNC(DAY, r.ended_at AT TIME ZONE 'UTC') AS bucket, DATEDIFF(MICROSECOND, r.started_at, r.ended_at) AS us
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
FROM (SELECT s.process_step_id, s.step_name, s.step_type, DATEDIFF(MICROSECOND, s.started_at, s.ended_at) AS us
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
FROM (SELECT s.process_step_id, s.status, s.started_at, DATEDIFF(MICROSECOND, s.started_at, s.ended_at) AS us
      FROM wf.steps s
      WHERE NOT s.open AND s.ended_at >= :from AND s.definition_id = :definition-id AND :snip:authz) b
GROUP BY b.process_step_id

-- :name decision-days :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT DATE_TRUNC(DAY, dc.evaluated_at AT TIME ZONE 'UTC') AS bucket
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
FROM (SELECT DATE_TRUNC(:sql:unit, r.at AT TIME ZONE 'UTC') AS bucket, r.type,
             CASE WHEN c.at IS NOT NULL THEN
               GREATEST(DATEDIFF(MICROSECOND,
                   COALESCE(CAST(REGEXP_SUBSTR(c.data, '"due":"([^"]+)"', 1, 1, NULL, 1)
                                 AS TIMESTAMP WITH TIME ZONE), c.at), r.at), 0)
             END AS us
      FROM (SELECT e.type, e.at, e.period, e.stream_id, e.subject_id,
                   CASE WHEN e.stream_kind = 'definition' THEN e.stream_id
                        ELSE CAST(REGEXP_SUBSTR(s.data, '"definition-id":"([^"]+)"', 1, 1, NULL, 1) AS UUID)
                   END AS definition_id
            FROM wf.events e
            LEFT JOIN wf.events s ON :snip:join AND s.period = e.period AND s.stream_id = e.stream_id
              AND s.seq = 1
            WHERE e.type IN ('job/completed', 'job/failed') AND e.at >= :from AND e.at < :to
              AND e.stream_kind <> 'batch'
              AND (e.type = 'job/failed' OR COALESCE(e.data, '') NOT LIKE '%"deleted":true%')) r
      LEFT JOIN wf.events c ON r.type = 'job/completed' AND c.subject_id = r.subject_id
        AND c.type = 'job/created' AND c.period = r.period AND c.stream_id = r.stream_id
      WHERE :snip:definition AND :snip:authz) b
GROUP BY b.bucket
