-- :name telemetry-partitions :? :1
-- Monthly event partitions from the current month on.
SELECT COUNT(*) AS n
FROM pg_class c
JOIN pg_inherits i ON i.inhrelid = c.oid
JOIN pg_class p ON p.oid = i.inhparent
JOIN pg_namespace pn ON pn.oid = p.relnamespace
WHERE pn.nspname = 'wf' AND p.relname = 'events' AND c.relname ~ '^events_[0-9]{4}_[0-9]{2}$'
  AND to_date(substr(c.relname, 8), 'YYYY_MM') >= date_trunc('month', current_date)
