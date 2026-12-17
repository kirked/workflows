-- :name set-run-state :! :n
UPDATE wf.runs SET state = CAST(:state AS jsonb) WHERE run_id = :run-id

-- :name set-job-payload :! :n
UPDATE wf.jobs SET payload = CAST(:payload AS jsonb) WHERE job_id = :job-id

-- :name set-variable-meta :! :n
UPDATE wf.variables SET meta = CAST(:meta AS jsonb)
WHERE scope_id = :scope-id AND name = :name AND open
