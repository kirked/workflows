-- Deployment service statements (wf.service.deploy), shared by both dialects.

-- :name insert-file :! :n
INSERT INTO wf.files (period, file_id, owner_id, name, media_type, size, sha256, content, created_at)
VALUES (:period, :file-id, :owner-id, :name, :media-type, :size, :sha256, :content, :created-at)

-- :name get-deployment :? :1
SELECT deployment_id, tenant_id, name, source, created_at
FROM wf.deployments WHERE deployment_id = :deployment-id

-- :name latest-deployment :? :1
SELECT deployment_id, tenant_id, name, source, created_at
FROM wf.deployments WHERE name = :name AND tenant_id IS NULL
ORDER BY created_at DESC, deployment_id DESC
LIMIT 1

-- :name deployment-files :? :*
SELECT file_id, name, media_type, size, sha256
FROM wf.files WHERE owner_id = :deployment-id AND period = :period
ORDER BY name, file_id

-- :name get-file :? :1
SELECT file_id, name, media_type, size, content
FROM wf.files WHERE file_id = :file-id AND owner_id = :deployment-id AND period = :period

-- :name max-version :? :1
SELECT MAX(version) AS version FROM wf.definitions
WHERE kind = :kind AND model_key = :model-key AND tenant_id IS NULL

-- :name deployment-definitions :? :*
SELECT d.definition_id, d.kind, d.model_key, d.version, d.version_tag, d.name, d.category,
       d.deployment_id, d.file_id, d.parent_id, d.suspended, d.startable, d.time_to_live,
       d.hidden, f.name AS resource
FROM wf.definitions d
JOIN wf.files f ON f.file_id = d.file_id AND f.period = :period
WHERE d.deployment_id = :deployment-id
ORDER BY d.kind, d.model_key, d.version

-- :name definition-source :? :1
SELECT d.definition_id, d.kind, d.model_key, f.content
FROM wf.definitions d
JOIN wf.files f ON f.file_id = d.file_id AND f.period = :period
WHERE d.definition_id = :definition-id

-- :name deployment-runs :? :*
SELECT r.run_id, r.root_id, r.open, r.period, r.definition_id
FROM wf.runs r JOIN wf.definitions d ON d.definition_id = r.definition_id
WHERE d.deployment_id = :deployment-id
ORDER BY r.started_at, r.run_id

-- :name latest-process-definition :? :1
SELECT definition_id FROM wf.definitions
WHERE kind = 'process' AND model_key = :model-key AND tenant_id IS NULL AND NOT hidden
ORDER BY version DESC
LIMIT 1

-- :name subscribed-definitions :? :*
SELECT s.definition_id
FROM wf.subscriptions s JOIN wf.definitions d ON d.definition_id = s.definition_id
WHERE s.run_id IS NULL AND d.kind = 'process' AND d.model_key = :model-key AND d.tenant_id IS NULL
UNION
SELECT j.definition_id
FROM wf.jobs j JOIN wf.definitions d ON d.definition_id = j.definition_id
WHERE j.run_id IS NULL AND j.kind = 'timer' AND d.kind = 'process' AND d.model_key = :model-key
  AND d.tenant_id IS NULL

-- :name definition-resource :? :1
SELECT f.name AS resource
FROM wf.definitions d JOIN wf.files f ON f.file_id = d.file_id AND f.period = :period
WHERE d.definition_id = :definition-id

-- :name message-start-holders :? :*
SELECT definition_id FROM wf.subscriptions
WHERE run_id IS NULL AND kind = 'message' AND name = :name
