-- :name txid :? :1
-- H2 has no usable transaction id; commands share an in-process lock instead (wf.store.events).
SELECT CAST(NULL AS bigint) AS txid

-- :name insert-event :? :1
SELECT event_id FROM FINAL TABLE (
INSERT INTO wf.events (period, event_id, stream_kind, stream_id, seq, root_id, subject_id, tenant_id,
  type, version, at, recorded_at, actor, op_id, data, data_salt, data_hash, prev_hash, hash)
VALUES (:period, NEXT VALUE FOR wf.event_ids, :stream-kind, :stream-id, :seq, :root-id, :subject-id,
  :tenant-id, :type, :version, :at, :recorded-at, :actor, :op-id, :data, :data-salt,
  :data-hash, :prev-hash, :hash))

-- :name stream-events :? :*
SELECT period, event_id, stream_kind, stream_id, seq, root_id, subject_id, tenant_id, type, version,
  at, recorded_at, actor, op_id, data, data_salt, data_hash, prev_hash, hash
FROM wf.events
WHERE period = :period AND stream_id = :stream-id
ORDER BY seq
