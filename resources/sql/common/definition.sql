-- Process definition service statements (wf.service.definition), shared by both dialects.

-- :name get-definition :? :1
SELECT d.definition_id, d.model_key, d.version, d.suspended, d.hidden, d.deployment_id, d.file_id,
       f.name AS resource
FROM wf.definitions d JOIN wf.files f ON f.file_id = d.file_id AND f.period = :period
WHERE d.definition_id = :definition-id AND d.kind = 'process' AND NOT d.hidden

-- :name definitions-by-key :? :*
SELECT d.definition_id, d.model_key, d.version, d.suspended, d.hidden, d.deployment_id, d.file_id,
       f.name AS resource
FROM wf.definitions d JOIN wf.files f ON f.file_id = d.file_id AND f.period = :period
WHERE d.model_key = :key AND d.kind = 'process' AND d.tenant_id IS NULL AND NOT d.hidden
ORDER BY d.version DESC

-- :name get-definition-file :? :1
SELECT file_id, name, media_type, content
FROM wf.files WHERE file_id = :file-id AND period = :period

-- :name deployment-file-names :? :*
SELECT file_id, name, media_type
FROM wf.files WHERE owner_id = :deployment-id AND period = :period

-- :name definition-runs :? :*
SELECT run_id, root_id, open, period
FROM wf.runs WHERE definition_id = :definition-id
ORDER BY started_at, run_id

-- :name open-runs-of-definition :? :*
SELECT run_id FROM wf.runs WHERE definition_id = :definition-id AND open
ORDER BY started_at, run_id

-- :name activity-statistics :? :*
SELECT s.process_step_id, COUNT(*) AS instances
FROM wf.steps s WHERE s.open AND s.definition_id IN (:v*:definition-ids)
GROUP BY s.process_step_id
ORDER BY s.process_step_id

-- :name step-incident-counts :? :*
SELECT process_step_id, COUNT(*) AS n FROM wf.incidents
WHERE open AND definition_id IN (:v*:definition-ids)
GROUP BY process_step_id

-- :name instance-counts :? :*
SELECT definition_id, COUNT(*) AS n FROM wf.runs
WHERE open AND definition_id IN (:v*:definition-ids) GROUP BY definition_id

-- :name suspended-counts :? :*
SELECT definition_id, COUNT(*) AS n FROM wf.runs
WHERE open AND status = 'suspended' AND definition_id IN (:v*:definition-ids) GROUP BY definition_id

-- :name failed-job-counts :? :*
SELECT definition_id, COUNT(*) AS n FROM wf.jobs
WHERE retries = 0 AND kind <> 'external-task' AND definition_id IN (:v*:definition-ids)
GROUP BY definition_id

-- :name incident-counts :? :*
SELECT definition_id, type, COUNT(*) AS n FROM wf.incidents
WHERE open AND definition_id IN (:v*:definition-ids)
GROUP BY definition_id, type ORDER BY type

-- :name root-incident-counts :? :*
SELECT definition_id, type, COUNT(*) AS n FROM wf.incidents
WHERE open AND (cause_id IS NULL OR cause_id = incident_id) AND definition_id IN (:v*:definition-ids)
GROUP BY definition_id, type ORDER BY type

-- :name job-definitions-differing :? :1
SELECT job_definition_id FROM wf.job_definitions
WHERE definition_id = :definition-id AND suspended <> :suspended
LIMIT 1

-- Decision and decision requirements definitions; :kind is decision or requirements.

-- :name get-definition-of-kind :? :1
SELECT d.definition_id, d.model_key, d.version, d.deployment_id, d.file_id, f.name AS resource
FROM wf.definitions d JOIN wf.files f ON f.file_id = d.file_id AND f.period = :period
WHERE d.definition_id = :definition-id AND d.kind = :kind AND NOT d.hidden

-- :name definitions-of-kind-by-key :? :*
SELECT d.definition_id, d.model_key, d.version, d.deployment_id, d.file_id, f.name AS resource
FROM wf.definitions d JOIN wf.files f ON f.file_id = d.file_id AND f.period = :period
WHERE d.model_key = :key AND d.kind = :kind AND d.tenant_id IS NULL AND NOT d.hidden
ORDER BY d.version DESC
