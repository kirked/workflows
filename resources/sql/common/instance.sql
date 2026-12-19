-- Process instance service statements (wf.service.instance), shared by both dialects.

-- :name get-run :? :1
SELECT run_id, root_id, definition_id, status, open FROM wf.runs
WHERE run_id = :run-id AND open

-- :name get-step :? :1
SELECT step_id, run_id, process_step_id, parent_id FROM wf.steps
WHERE step_id = :step-id AND open

-- :name candidate-group-counts :? :*
-- Candidate links of unassigned tasks per group (a task without a group link counts under null).
SELECT p.group_id, COUNT(*) AS n
FROM wf.tasks t
LEFT JOIN wf.participants p ON p.task_id = t.task_id AND p.open AND p.role = 'candidate'
WHERE t.open AND t.assignee IS NULL AND t.task_id IN (:v*:task-ids)
GROUP BY p.group_id ORDER BY p.group_id

-- :name run-state :? :1
SELECT CAST(state AS VARCHAR) AS state FROM wf.runs WHERE run_id = :run-id AND open

-- :name run-steps :? :*
SELECT step_id, process_step_id, parent_id, step_type, called_run_id, started_at
FROM wf.steps WHERE run_id = :run-id AND open
ORDER BY started_at, step_id

-- :name run-incidents :? :*
SELECT incident_id, step_id, process_step_id
FROM wf.incidents WHERE run_id = :run-id AND open
ORDER BY created_at, incident_id

-- :name step-process-steps :? :*
SELECT step_id, process_step_id FROM wf.steps WHERE step_id IN (:v*:step-ids)

-- :name definition-keys :? :*
SELECT definition_id, model_key, version FROM wf.definitions WHERE definition_id IN (:v*:definition-ids)

-- :name get-variable :? :1
SELECT v.variable_id, v.name, v.type, v.text_value, v.num_value, v.file_id,
       CAST(v.meta AS VARCHAR) AS meta, v.run_id, v.scope_id, v.step_id, v.task_id, r.definition_id
FROM wf.variables v LEFT JOIN wf.runs r ON r.run_id = v.run_id AND r.open = v.open
WHERE v.variable_id = :variable-id AND v.open AND v.status = 'created'

-- :name get-stored-file :? :1
SELECT file_id, name, media_type, content FROM wf.files WHERE file_id = :file-id

-- :name get-any-run :? :1
-- The run's row, open or finished (the open one first).
SELECT run_id, root_id, definition_id, business_key, open FROM wf.runs
WHERE run_id = :run-id
ORDER BY open DESC
LIMIT 1
