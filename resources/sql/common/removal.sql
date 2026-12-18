-- Removal jobs, erasing and purging (wf.store.removal, wf.service.removal).

-- :name insert-removal-job :! :n
-- The payload is set with set-job-payload (dialect file).
INSERT INTO wf.jobs (job_id, kind, priority, retries, created_at)
VALUES (:job-id, 'removal', 0, 3, :created-at)

-- :name removal-jobs :? :*
SELECT job_id, CAST(payload AS VARCHAR) AS payload
FROM wf.jobs
WHERE kind = 'removal' AND (lock_until IS NULL OR lock_until < :now)
ORDER BY created_at, job_id
LIMIT :limit

-- :name lock-removal-job :! :n
UPDATE wf.jobs SET lock_owner = :owner, lock_until = :until
WHERE job_id = :job-id AND kind = 'removal' AND (lock_until IS NULL OR lock_until < :now)

-- :name release-removal-job :! :n
UPDATE wf.jobs SET lock_owner = NULL, lock_until = :until, error_message = :error
WHERE job_id = :job-id AND kind = 'removal'

-- :name delete-removal-job :! :n
DELETE FROM wf.jobs WHERE job_id = :job-id AND kind = 'removal'

-- :name removal-count :? :1
SELECT COUNT(*) AS n FROM wf.jobs WHERE kind = 'removal'

-- :name open-run-count :? :1
SELECT COUNT(*) AS n FROM wf.runs WHERE run_id = :run-id AND open

-- :name event-id-of :? :1
SELECT event_id FROM wf.events WHERE period = :period AND stream_id = :stream-id AND seq = :seq

-- :name get-event :? :1
SELECT stream_kind, seq, type, version, at, actor, op_id, CAST(data AS VARCHAR) AS data
FROM wf.events
WHERE period = :period AND stream_id = :stream-id AND seq = :seq

-- :name stream-last :? :1
SELECT seq, hash, stream_kind FROM wf.events
WHERE period = :period AND stream_id = :stream-id
ORDER BY seq DESC
LIMIT 1

-- :name stream-head :? :1
-- First event of a stream, whatever its period.
SELECT stream_kind, period, root_id FROM wf.events WHERE stream_id = :stream-id AND seq = 1

-- :name seq-data :? :*
SELECT CAST(data AS VARCHAR) AS data FROM wf.events
WHERE period = :period AND stream_id = :stream-id AND seq IN (:v*:seqs) AND data IS NOT NULL

-- :name erase-stream-events :! :n
-- Deletion records stay; they say what was erased.
UPDATE wf.events SET data = NULL, data_salt = NULL
WHERE period = :period AND stream_id = :stream-id AND data IS NOT NULL
  AND type NOT IN ('history/deleted', 'stream/purged')

-- :name erase-seq-events :! :n
UPDATE wf.events SET data = NULL, data_salt = NULL
WHERE period = :period AND stream_id = :stream-id AND seq IN (:v*:seqs) AND data IS NOT NULL
  AND type NOT IN ('history/deleted', 'stream/purged')

-- :name delete-stream-files :! :n
DELETE FROM wf.files WHERE period = :period AND owner_id = :stream-id

-- :name delete-owned-files :! :n
DELETE FROM wf.files WHERE period = :period AND owner_id = :stream-id AND file_id IN (:v*:file-ids)

-- :name delete-stream-events :! :n
DELETE FROM wf.events WHERE period = :period AND stream_id = :stream-id

-- :name period-streams :? :*
SELECT DISTINCT stream_id FROM wf.events WHERE period = :period

-- :name get-tombstone :? :1
SELECT CAST(data AS VARCHAR) AS data FROM wf.events WHERE stream_id = :stream-id AND seq = 1

-- :name get-run-any :? :1
SELECT r.run_id, r.root_id, r.period, r.open FROM wf.runs r WHERE r.run_id = :run-id

-- :name get-variable-any :? :1
SELECT v.variable_id, v.run_id, v.root_id, v.scope_id, v.task_id, v.name, v.period
FROM wf.variables v WHERE v.variable_id = :variable-id
