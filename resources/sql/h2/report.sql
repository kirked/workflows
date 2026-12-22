-- Aggregate reports of the native API (wf.service.report), H2.
-- H2 takes the date_trunc field only as a keyword, hence the raw unit (HOUR or DAY).

-- :name trend-completed-runs :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT DATE_TRUNC(:sql:unit, r.ended_at AT TIME ZONE 'UTC') AS bucket
      FROM wf.runs r
      WHERE NOT r.open AND r.status = 'completed' AND r.ended_at >= :from AND r.ended_at < :to
        AND :snip:authz) b
GROUP BY b.bucket

-- :name trend-new-incidents :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT DATE_TRUNC(:sql:unit, i.created_at AT TIME ZONE 'UTC') AS bucket
      FROM wf.incidents i
      WHERE i.created_at >= :from AND i.created_at < :to AND :snip:authz) b
GROUP BY b.bucket
