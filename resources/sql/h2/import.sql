-- :name import-item-put :! :n
MERGE INTO wf.import_items (kind, source_id, status, fingerprint, reason, data, updated_at)
KEY (kind, source_id)
VALUES (:kind, :source-id, :status, :fingerprint, :reason, :data, :updated-at)

-- :name ensure-partition :? :1
SELECT 1 AS n
