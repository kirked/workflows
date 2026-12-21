-- :name find-open-run :? :1
-- The open row only, so that closed months are neither locked nor planned.
SELECT run_id, open, period, root_id
FROM wf.runs
WHERE run_id = :run-id AND open

-- :name find-run :? :1
-- Any row of the run; the open one first.
SELECT run_id, open, period, root_id
FROM wf.runs
WHERE run_id = :run-id
ORDER BY open DESC
LIMIT 1

-- :name lock-run :? :1
-- The root lock (DESIGN 5.3): the open row of the root run. Nil when none is open.
SELECT run_id, period
FROM wf.runs
WHERE run_id = :run-id AND open
FOR UPDATE

-- :name batch-streams :? :*
-- Id and period of every batch stream, by creation.
SELECT stream_id, period FROM wf.events WHERE stream_kind = 'batch' AND seq = 1 ORDER BY at, stream_id
