-- Aggregate reports of the native API (wf.service.report), PostgreSQL.

-- :name trend-completed-runs :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT date_trunc(:unit, r.ended_at, 'UTC') AS bucket
      FROM wf.runs r
      WHERE NOT r.open AND r.status = 'completed' AND r.ended_at >= :from AND r.ended_at < :to
        AND :snip:authz) b
GROUP BY b.bucket

-- :name trend-new-incidents :? :*
SELECT b.bucket, COUNT(*) AS total
FROM (SELECT date_trunc(:unit, i.created_at, 'UTC') AS bucket
      FROM wf.incidents i
      WHERE i.created_at >= :from AND i.created_at < :to AND :snip:authz) b
GROUP BY b.bucket
