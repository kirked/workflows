-- History deletion and time to live (wf.service.history, wf.history.cleanup).

-- :name definition-ttl :? :1
SELECT time_to_live FROM wf.definitions WHERE definition_id = :definition-id

-- :name due-roots :? :*
-- Ended trees past their removal time, oldest first; :after-at and :after-id page through them.
SELECT r.run_id, r.root_id, r.period, r.definition_id, r.removal_at, d.model_key
FROM wf.runs r JOIN wf.definitions d ON d.definition_id = r.definition_id
WHERE NOT r.open AND r.run_id = r.root_id AND r.removal_at <= :now
  AND (r.removal_at > :after-at OR (r.removal_at = :after-at AND r.run_id > :after-id))
  AND NOT EXISTS (SELECT 1 FROM wf.runs c WHERE c.root_id = r.run_id AND c.open)
ORDER BY r.removal_at, r.run_id
LIMIT :limit

-- :name tree-runs :? :*
SELECT run_id, root_id, period, open FROM wf.runs WHERE root_id = :root-id

-- :name due-decisions :? :*
-- Standalone evaluations past their removal time.
SELECT d.decision_id, d.stream_id, d.seq, d.period, d.definition_id, f.model_key
FROM wf.decisions d JOIN wf.definitions f ON f.definition_id = d.definition_id
WHERE d.run_id IS NULL AND d.removal_at <= :now
  AND (d.removal_at > :after-at OR (d.removal_at = :after-at AND d.decision_id > :after-id))
ORDER BY d.removal_at, d.decision_id
LIMIT :limit

-- :name get-run :? :1
SELECT r.run_id, r.root_id, r.period, r.open, r.definition_id, r.ended_at, d.model_key, d.time_to_live
FROM wf.runs r JOIN wf.definitions d ON d.definition_id = r.definition_id
WHERE r.run_id = :run-id

-- :name operation-runs :? :*
-- Run streams that hold events of the user operation `op-id`.
SELECT DISTINCT stream_id, period, root_id FROM wf.events
WHERE op_id = :op-id AND stream_kind = 'run'

-- :name get-variable :? :1
SELECT v.variable_id, v.run_id, v.root_id, v.scope_id, v.task_id, v.name, v.open, v.hidden, v.period,
       r.definition_id, d.model_key
FROM wf.variables v
LEFT JOIN wf.runs r ON r.run_id = v.run_id
LEFT JOIN wf.definitions d ON d.definition_id = r.definition_id
WHERE v.variable_id = :variable-id AND NOT v.hidden

-- :name run-variables :? :*
SELECT variable_id, scope_id, name FROM wf.variables WHERE run_id = :run-id AND NOT hidden

-- :name get-decision :? :1
SELECT c.decision_id, c.stream_id, c.seq, c.period, c.run_id, c.root_id, c.definition_id, c.evaluated_at,
       d.model_key, d.time_to_live
FROM wf.decisions c JOIN wf.definitions d ON d.definition_id = c.definition_id
WHERE c.decision_id = :decision-id

-- :name get-batch :? :1
SELECT batch_id, period, ended_at FROM wf.batches WHERE batch_id = :batch-id

-- :name process-report :? :*
-- One row per process definition; finished runs, and those past their removal time.
SELECT d.definition_id, d.model_key, d.name, d.version, d.time_to_live,
       (SELECT COUNT(*) FROM wf.runs r WHERE r.definition_id = d.definition_id AND NOT r.open) AS finished,
       (SELECT COUNT(*) FROM wf.runs r
        WHERE r.definition_id = d.definition_id AND NOT r.open AND r.removal_at <= :now) AS cleanable
FROM wf.definitions d
WHERE d.kind = 'process' AND NOT d.hidden
ORDER BY d.model_key, d.version

-- :name batch-report :? :*
SELECT b.type, COUNT(*) AS finished,
       SUM(CASE WHEN b.removal_at <= :now THEN 1 ELSE 0 END) AS cleanable
FROM wf.batches b
WHERE b.ended_at IS NOT NULL
GROUP BY b.type
ORDER BY b.type

-- :name decision-report :? :*
SELECT d.definition_id, d.model_key, d.name, d.version, d.time_to_live,
       (SELECT COUNT(*) FROM wf.decisions c WHERE c.definition_id = d.definition_id) AS finished,
       (SELECT COUNT(*) FROM wf.decisions c
        LEFT JOIN wf.runs r ON r.run_id = c.run_id AND NOT r.open
        WHERE c.definition_id = d.definition_id AND COALESCE(r.removal_at, c.removal_at) <= :now) AS cleanable
FROM wf.definitions d
WHERE d.kind = 'decision' AND NOT d.hidden
ORDER BY d.model_key, d.version

-- :name history-stream :? :1
-- The imported history of a run (DESIGN 11.5), if it has one.
SELECT stream_id FROM wf.events WHERE period = :period AND stream_id = :stream-id AND seq = 1
