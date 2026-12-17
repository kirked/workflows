-- :name set-run-state :! :n
UPDATE wf.runs SET state = :state WHERE run_id = :run-id

-- :name set-variable-meta :! :n
UPDATE wf.variables SET meta = :meta WHERE scope_id = :scope-id AND name = :name AND open
