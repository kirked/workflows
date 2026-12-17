-- :name set-run-state :! :n
UPDATE wf.runs SET state = :state WHERE run_id = :run-id

-- :name set-job-payload :! :n
UPDATE wf.jobs SET payload = :payload WHERE job_id = :job-id

-- :name set-variable-meta :! :n
UPDATE wf.variables SET meta = :meta WHERE scope_id = :scope-id AND name = :name AND open
