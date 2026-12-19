-- :name import-item-put :! :n
INSERT INTO wf.import_items (kind, source_id, status, fingerprint, reason, data, updated_at)
VALUES (:kind, :source-id, :status, :fingerprint, :reason, CAST(:data AS jsonb), :updated-at)
ON CONFLICT (kind, source_id) DO UPDATE
SET status = EXCLUDED.status, fingerprint = EXCLUDED.fingerprint, reason = EXCLUDED.reason,
    data = EXCLUDED.data, updated_at = EXCLUDED.updated_at

-- :name ensure-partition :? :1
SELECT wf.create_partition(CAST(:period AS date)) AS n
