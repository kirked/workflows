-- Gauge samples (wf.telemetry.sampler).

-- :name telemetry-job-depth :? :*
-- Due, unlocked engine jobs by kind and when the oldest became due.
SELECT kind, COUNT(*) AS n, MIN(COALESCE(due_at, created_at)) AS oldest
FROM wf.jobs
WHERE kind IN ('async', 'timer', 'batch') AND NOT suspended AND NOT held AND retries > 0
  AND (due_at IS NULL OR due_at <= :now)
  AND (lock_until IS NULL OR lock_until <= :now)
GROUP BY kind

-- :name telemetry-task-depth :? :*
-- Fetchable external tasks per topic (suspended runs are not excluded).
SELECT topic, COUNT(*) AS n
FROM wf.jobs
WHERE kind = 'external' AND NOT suspended AND NOT held AND (retries IS NULL OR retries > 0)
  AND (lock_until IS NULL OR lock_until <= :now)
GROUP BY topic
ORDER BY n DESC
LIMIT 100

-- :name telemetry-incidents-open :? :1
SELECT COUNT(*) AS n FROM wf.incidents WHERE open

-- :name telemetry-history-due :? :1
-- Ended root runs past their removal time.
SELECT COUNT(*) AS n FROM wf.runs WHERE NOT open AND run_id = root_id AND removal_at <= :now
