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
