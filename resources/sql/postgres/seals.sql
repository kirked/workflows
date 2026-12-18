-- :name try-seal-lock :? :1
-- One sealer at a time across nodes; released at the end of the transaction.
SELECT pg_try_advisory_xact_lock(:key) AS locked

-- :name seq-bound :? :1
-- Highest event id drawn so far (rolled back draws leave gaps).
SELECT CASE WHEN is_called THEN last_value ELSE 0 END AS bound
FROM wf.event_ids

-- :name older-open :? :1
-- Other transactions older than this one that are still running (call txid first). The snapshot
-- lists running ids only below its xmax; every id from xmax up to ours is running too.
WITH snap AS (SELECT txid_current_snapshot() AS s)
SELECT (SELECT COUNT(*) FROM txid_snapshot_xip((SELECT s FROM snap)) AS x WHERE x < txid_current())
     + GREATEST(0, txid_current() - txid_snapshot_xmax((SELECT s FROM snap))) AS n
