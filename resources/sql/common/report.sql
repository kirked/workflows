-- Aggregate reports of the native API (wf.service.report), shared by both dialects.

-- :name incident-groups :? :*
SELECT g.definition_id, g.process_step_id, g.type, g.message, g.total, g.first_seen, g.last_seen,
       d.model_key, d.version, d.name
FROM (SELECT i.definition_id, i.process_step_id, i.type, i.message, COUNT(*) AS total,
             MIN(i.created_at) AS first_seen, MAX(i.created_at) AS last_seen
      FROM wf.incidents i
      WHERE i.open AND :snip:authz
      GROUP BY i.definition_id, i.process_step_id, i.type, i.message
      ORDER BY total DESC, last_seen DESC, i.type, i.definition_id, i.process_step_id, i.message
      LIMIT :limit OFFSET :offset) g
LEFT JOIN wf.definitions d ON d.definition_id = g.definition_id
ORDER BY g.total DESC, g.last_seen DESC, g.type, g.definition_id, g.process_step_id, g.message

-- :name open-steps :? :*
SELECT s.process_step_id, COUNT(*) AS open_now,
       COUNT(*) FILTER (WHERE s.started_at >= :from) AS visits
FROM wf.steps s
WHERE s.open AND s.definition_id = :definition-id AND :snip:authz
GROUP BY s.process_step_id

-- :name step-incidents :? :*
SELECT i.process_step_id, COUNT(*) AS total
FROM wf.incidents i
WHERE i.definition_id = :definition-id AND i.created_at >= :from AND i.created_at < :to
  AND :snip:authz
GROUP BY i.process_step_id

-- :name backlog-runs :? :*
SELECT g.definition_id, g.under_1h, g.under_24h, g.under_7d, g.total, d.model_key, d.version, d.name
FROM (SELECT r.definition_id,
             COUNT(*) FILTER (WHERE r.started_at >= :hour) AS under_1h,
             COUNT(*) FILTER (WHERE r.started_at < :hour AND r.started_at >= :day) AS under_24h,
             COUNT(*) FILTER (WHERE r.started_at < :day AND r.started_at >= :week) AS under_7d,
             COUNT(*) AS total
      FROM wf.runs r
      WHERE r.open AND :snip:definition AND :snip:authz
      GROUP BY r.definition_id) g
LEFT JOIN wf.definitions d ON d.definition_id = g.definition_id

-- :name backlog-tasks :? :*
SELECT g.definition_id, g.process_step_id, g.under_1h, g.under_24h, g.under_7d, g.total,
       d.model_key, d.version, d.name
FROM (SELECT t.definition_id, t.process_step_id,
             COUNT(*) FILTER (WHERE t.created_at >= :hour) AS under_1h,
             COUNT(*) FILTER (WHERE t.created_at < :hour AND t.created_at >= :day) AS under_24h,
             COUNT(*) FILTER (WHERE t.created_at < :day AND t.created_at >= :week) AS under_7d,
             COUNT(*) AS total
      FROM wf.tasks t
      WHERE t.open AND :snip:definition AND :snip:authz
      GROUP BY t.definition_id, t.process_step_id) g
LEFT JOIN wf.definitions d ON d.definition_id = g.definition_id

-- :name backlog-jobs :? :*
-- Engine jobs by kind; :snip:kinds picks them or the external tasks.
SELECT g.kind, g.definition_id, g.process_step_id, g.under_1h, g.under_24h, g.under_7d, g.total,
       d.model_key, d.version, d.name
FROM (SELECT j.kind, j.definition_id, j.process_step_id,
             COUNT(*) FILTER (WHERE j.created_at >= :hour) AS under_1h,
             COUNT(*) FILTER (WHERE j.created_at < :hour AND j.created_at >= :day) AS under_24h,
             COUNT(*) FILTER (WHERE j.created_at < :day AND j.created_at >= :week) AS under_7d,
             COUNT(*) AS total
      FROM wf.jobs j
      WHERE :snip:kinds AND :snip:definition AND :snip:authz
      GROUP BY j.kind, j.definition_id, j.process_step_id) g
LEFT JOIN wf.definitions d ON d.definition_id = g.definition_id

-- :name decision-evaluations :? :*
-- The newest :limit evaluations of one decision, with what their events hold.
SELECT CAST(e.data AS VARCHAR) AS data
FROM (SELECT dc.period, dc.stream_id, dc.seq, dc.evaluated_at
      FROM wf.decisions dc
      WHERE dc.definition_id = :definition-id AND dc.evaluated_at >= :from AND dc.evaluated_at < :to
        AND :snip:authz
      ORDER BY dc.evaluated_at DESC
      LIMIT :limit) g
JOIN wf.events e ON e.period = g.period AND e.stream_id = g.stream_id AND e.seq = g.seq
