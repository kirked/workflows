-- :name import-item-get :? :1
SELECT kind, source_id, status, fingerprint, reason, CAST(data AS VARCHAR) AS data, updated_at
FROM wf.import_items WHERE kind = :kind AND source_id = :source-id

-- :name import-items :? :*
SELECT kind, source_id, status, fingerprint, reason, CAST(data AS VARCHAR) AS data, updated_at
FROM wf.import_items WHERE kind = :kind ORDER BY source_id

-- :name import-item-counts :? :*
SELECT kind, status, COUNT(*) AS n FROM wf.import_items GROUP BY kind, status ORDER BY kind, status

-- :name import-item-delete :! :n
DELETE FROM wf.import_items WHERE kind = :kind AND source_id = :source-id

-- :name import-run-held :? :1
SELECT held, open FROM wf.runs WHERE run_id = :run-id

-- :name import-history-deleted :? :1
-- A run whose history was deleted or purged here is not imported again (D11.5); the deletion of a
-- withdrawn live copy (wf.import.runs/withdraw!) is not one.
SELECT 1 AS found FROM wf.events
WHERE period = :period AND stream_id IN (:run-id, :tombstone-id)
  AND type IN ('history/deleted', 'stream/purged')
  AND CAST(data AS VARCHAR(4000)) NOT LIKE '%import withdrawn%'
FETCH FIRST 1 ROWS ONLY

-- :name import-run-steps :? :*
SELECT step_id FROM wf.steps WHERE run_id = :run-id
