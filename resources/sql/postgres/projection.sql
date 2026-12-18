-- :name set-run-state :! :n
UPDATE wf.runs SET state = CAST(:state AS jsonb) WHERE run_id = :run-id

-- :name set-job-payload :! :n
UPDATE wf.jobs SET payload = CAST(:payload AS jsonb) WHERE job_id = :job-id

-- :name set-variable-meta :! :n
UPDATE wf.variables SET meta = CAST(:meta AS jsonb)
WHERE scope_id = :scope-id AND name = :name AND open

-- :name update-filter :! :n
UPDATE wf.filters SET resource_type = :resource-type, name = :name, owner = :owner,
  query = CAST(:query AS jsonb), properties = CAST(:properties AS jsonb)
WHERE filter_id = :filter-id

-- :name insert-filter :! :n
INSERT INTO wf.filters (filter_id, resource_type, name, owner, query, properties)
VALUES (:filter-id, :resource-type, :name, :owner, CAST(:query AS jsonb), CAST(:properties AS jsonb))
