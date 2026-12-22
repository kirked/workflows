-- Aggregate reports of the native API (wf.service.report), shared by both dialects.

-- :name incident-groups :? :*
SELECT g.definition_id, g.process_step_id, g.type, g.message, g.total, g.first_seen, g.last_seen,
       d.model_key, d.version, d.name
FROM (SELECT i.definition_id, i.process_step_id, i.type, i.message, COUNT(*) AS total,
             MIN(i.created_at) AS first_seen, MAX(i.created_at) AS last_seen
      FROM wf.incidents i
      WHERE i.open AND :snip:authz
      GROUP BY i.definition_id, i.process_step_id, i.type, i.message
      ORDER BY total DESC, last_seen DESC, i.type, i.definition_id, i.process_step_id, i.message
      LIMIT :limit OFFSET :offset) g
LEFT JOIN wf.definitions d ON d.definition_id = g.definition_id
ORDER BY g.total DESC, g.last_seen DESC, g.type, g.definition_id, g.process_step_id, g.message
