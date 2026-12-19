-- Binding of call activities (wf.service.command) and business rule tasks (wf.service.decision).

-- :name calling-definition :? :1
SELECT model_key, version, deployment_id FROM wf.definitions WHERE definition_id = :definition-id

-- :name called-latest :? :*
SELECT definition_id FROM wf.definitions
WHERE kind = :kind AND model_key = :model-key AND tenant_id IS NULL AND NOT hidden
ORDER BY version DESC
LIMIT 1

-- :name called-version :? :*
SELECT definition_id FROM wf.definitions
WHERE kind = :kind AND model_key = :model-key AND tenant_id IS NULL AND NOT hidden
  AND version = :version

-- :name called-version-tag :? :*
SELECT definition_id FROM wf.definitions
WHERE kind = :kind AND model_key = :model-key AND tenant_id IS NULL AND NOT hidden
  AND version_tag = :version-tag

-- :name called-deployment :? :*
SELECT definition_id FROM wf.definitions
WHERE kind = :kind AND model_key = :model-key AND tenant_id IS NULL AND NOT hidden
  AND deployment_id = :deployment-id

-- :name sibling-decisions :? :*
SELECT s.model_key, s.definition_id
FROM wf.definitions d
JOIN wf.definitions s ON s.file_id = d.file_id AND s.deployment_id = d.deployment_id
WHERE d.definition_id = :definition-id AND s.kind = 'decision'

-- :name signal-runs :? :*
SELECT DISTINCT run_id FROM wf.subscriptions
WHERE run_id IS NOT NULL AND kind = 'signal' AND name = :name
  AND NOT EXISTS (SELECT 1 FROM wf.runs hr WHERE hr.run_id = wf.subscriptions.run_id AND hr.held)
ORDER BY run_id

-- :name signal-starts :? :*
SELECT s.definition_id, s.process_step_id
FROM wf.subscriptions s JOIN wf.definitions d ON d.definition_id = s.definition_id
WHERE s.run_id IS NULL AND s.kind = 'signal' AND s.name = :name
  AND NOT d.suspended AND NOT d.hidden
ORDER BY d.model_key, s.process_step_id
