-- :name set-run-state :! :n
UPDATE wf.runs SET state = CAST(:state AS jsonb) WHERE run_id = :run-id

-- :name set-variable-meta :! :n
UPDATE wf.variables SET meta = CAST(:meta AS jsonb)
WHERE scope_id = :scope-id AND name = :name AND open
