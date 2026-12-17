-- :name txid :? :1
-- Must be the first statement of a command, before any event id is drawn (DESIGN 6.5).
SELECT txid_current() AS txid

-- :name insert-event :? :1
INSERT INTO wf.events (period, event_id, stream_kind, stream_id, seq, root_id, subject_id, tenant_id,
  type, version, at, recorded_at, actor, op_id, data, data_salt, data_hash, prev_hash, hash)
VALUES (:period, nextval('wf.event_ids'), :stream-kind, :stream-id, :seq, :root-id, :subject-id,
  :tenant-id, :type, :version, :at, :recorded-at, :actor, :op-id, CAST(:data AS json), :data-salt,
  :data-hash, :prev-hash, :hash)
RETURNING event_id

-- :name stream-events :? :*
SELECT period, event_id, stream_kind, stream_id, seq, root_id, subject_id, tenant_id, type, version,
  at, recorded_at, actor, op_id, CAST(data AS text) AS data, data_salt, data_hash, prev_hash, hash
FROM wf.events
WHERE period = :period AND stream_id = :stream-id
ORDER BY seq
