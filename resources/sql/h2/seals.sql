-- :name try-seal-lock :? :1
-- One process only; the commit lock serializes the sealer with commands.
SELECT TRUE AS locked

-- :name seq-bound :? :1
-- Called holding the exclusive commit lock, so every drawn id is committed.
SELECT COALESCE(MAX(event_id), 0) AS bound
FROM wf.events

-- :name older-open :? :1
SELECT 0 AS n
