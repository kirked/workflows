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
