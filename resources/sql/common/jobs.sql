-- :name job-candidates :? :*
-- Due, unlocked engine jobs, best first. Rows another node is claiming or running are skipped.
SELECT j.job_id, j.run_id, j.root_id, j.exclusive, j.kind, j.due_at, j.created_at
FROM wf.jobs j
WHERE j.kind IN ('async', 'timer', 'batch') AND NOT j.suspended AND NOT j.held AND j.retries > 0
  AND (j.due_at IS NULL OR j.due_at <= :now)
  AND (j.lock_until IS NULL OR j.lock_until <= :now)
  AND NOT EXISTS (SELECT 1 FROM wf.runs r
                  WHERE r.run_id = j.run_id AND r.open AND r.status = 'suspended')
  AND (j.run_id IS NOT NULL
       OR NOT EXISTS (SELECT 1 FROM wf.definitions d
                      WHERE d.definition_id = j.definition_id AND d.suspended))
  AND (NOT j.exclusive OR j.root_id IS NULL
       OR NOT EXISTS (SELECT 1 FROM wf.jobs x
                      WHERE x.root_id = j.root_id AND x.exclusive AND x.lock_until > :now))
ORDER BY j.priority DESC, j.due_at NULLS FIRST, j.created_at
LIMIT :limit
FOR UPDATE SKIP LOCKED

-- :name job-claim-root :? :1
SELECT run_id FROM wf.runs WHERE run_id = :root-id AND open FOR UPDATE SKIP LOCKED

-- :name job-exclusive-busy :? :1
-- Asked again once the root is locked: another node may have claimed since the candidate query.
SELECT job_id FROM wf.jobs WHERE root_id = :root-id AND exclusive AND lock_until > :now LIMIT 1

-- :name job-lock :! :n
UPDATE wf.jobs SET lock_owner = :owner, lock_until = :until WHERE job_id = :job-id

-- :name job-unlock :! :n
UPDATE wf.jobs SET lock_owner = NULL, lock_until = NULL
WHERE job_id = :job-id AND lock_owner = :owner

-- :name job-release :! :n
UPDATE wf.jobs SET lock_owner = NULL, lock_until = NULL
WHERE job_id IN (SELECT job_id FROM wf.jobs WHERE lock_owner = :owner FOR UPDATE SKIP LOCKED)

-- :name job-by-id :? :1
SELECT job_id, kind, definition_id, run_id, root_id, step_id, process_step_id, topic, priority,
       retries, due_at, exclusive, suspended, lock_owner, lock_until, error_message, created_at,
       batch_id, CAST(payload AS varchar) AS payload
FROM wf.jobs WHERE job_id = :job-id

-- :name job-for-update :? :1
SELECT job_id, kind, definition_id, run_id, root_id, step_id, process_step_id, topic, priority,
       retries, due_at, exclusive, suspended, lock_owner, lock_until, error_message, created_at,
       batch_id, CAST(payload AS varchar) AS payload
FROM wf.jobs WHERE job_id = :job-id FOR UPDATE

-- :name job-definition :? :1
SELECT model_key, suspended FROM wf.definitions WHERE definition_id = :definition-id

-- :name job-incidents :? :*
SELECT incident_id FROM wf.incidents WHERE job_id = :job-id AND open

-- :name job-last-failure :? :1
SELECT version, CAST(data AS text) AS data FROM wf.events
WHERE subject_id = :job-id AND type = 'job/failed'
ORDER BY event_id DESC
LIMIT 1

-- :name external-candidates :? :*
-- Fetchable external tasks of the topics. Not locked here: external-claim asks again per row.
SELECT j.job_id, j.run_id, j.definition_id, j.step_id, j.process_step_id, j.topic, j.priority,
       j.retries, j.error_message, j.failed_process_step_id, j.created_at, r.business_key, d.model_key,
       d.version, d.version_tag
FROM wf.jobs j
JOIN wf.runs r ON r.run_id = j.run_id AND r.open
JOIN wf.definitions d ON d.definition_id = j.definition_id
WHERE j.kind = 'external' AND j.topic IN (:v*:topics) AND NOT j.suspended AND NOT j.held
  AND (j.retries IS NULL OR j.retries > 0)
  AND (j.lock_until IS NULL OR j.lock_until <= :now)
  AND r.status <> 'suspended'
ORDER BY CASE WHEN CAST(:use-priority AS integer) = 1 THEN j.priority ELSE 0 END DESC,
         CASE WHEN CAST(:newest AS integer) = 1 THEN j.created_at END DESC,
         j.created_at, j.job_id
LIMIT :limit OFFSET :offset

-- :name external-claim :? :1
SELECT job_id FROM wf.jobs
WHERE job_id = :job-id AND (retries IS NULL OR retries > 0) AND NOT suspended
  AND (lock_until IS NULL OR lock_until <= :now)
FOR UPDATE SKIP LOCKED

-- :name external-next-unlock :? :1
SELECT MIN(lock_until) AS lock_until FROM wf.jobs
WHERE kind = 'external' AND topic IN (:v*:topics) AND lock_until > :now

-- :name external-set-lock :! :n
UPDATE wf.jobs SET lock_owner = :owner, lock_until = :until WHERE job_id = :job-id

-- :name external-failed :! :n
UPDATE wf.jobs SET lock_until = :until WHERE job_id = :job-id

-- :name external-variables :? :*
SELECT scope_id, name, type, text_value, num_value, file_id, CAST(meta AS varchar) AS meta
FROM wf.variables
WHERE run_id = :run-id AND open AND status = 'created' AND NOT hidden

-- :name external-state :? :1
SELECT status, CAST(state AS varchar) AS state FROM wf.runs WHERE run_id = :run-id AND open

-- :name external-failures :? :*
SELECT version, CAST(data AS text) AS data FROM wf.events
WHERE subject_id = :job-id AND type = 'job/failed'
ORDER BY event_id DESC

-- :name job-definition-by-id :? :1
SELECT jd.job_definition_id, jd.definition_id, jd.process_step_id, d.model_key
FROM wf.job_definitions jd
JOIN wf.definitions d ON d.definition_id = jd.definition_id AND NOT d.hidden
WHERE jd.job_definition_id = :job-definition-id

-- :name job-definitions-of-definition :? :*
SELECT job_definition_id FROM wf.job_definitions WHERE definition_id = :definition-id
ORDER BY process_step_id, job_definition_id

-- :name run-jobs-of-job-definition :? :*
SELECT job_id FROM wf.jobs
WHERE job_definition_id = :job-definition-id AND run_id IS NOT NULL
ORDER BY job_id

-- :name failed-jobs-of-job-definition :? :*
SELECT job_id FROM wf.jobs
WHERE job_definition_id = :job-definition-id AND retries = 0
ORDER BY job_id

-- :name jobs-of-run :? :*
SELECT job_id FROM wf.jobs WHERE run_id = :run-id AND kind <> 'external' ORDER BY job_id

-- :name jobs-of-definition :? :*
SELECT job_id FROM wf.jobs
WHERE definition_id = :definition-id AND kind <> 'external'
ORDER BY job_id

-- :name open-incident-by-id :? :1
SELECT i.incident_id, i.run_id, i.definition_id, i.job_id, i.type, d.model_key
FROM wf.incidents i
JOIN wf.definitions d ON d.definition_id = i.definition_id
WHERE i.incident_id = :incident-id AND i.open

-- :name start-jobs-of-job-definition :? :*
SELECT job_id FROM wf.jobs WHERE job_definition_id = :job-definition-id AND run_id IS NULL
