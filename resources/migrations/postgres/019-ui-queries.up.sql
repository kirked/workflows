-- trend reports: runs and incidents of a time window
CREATE INDEX runs_ended_at_idx ON wf.runs (ended_at) WHERE NOT open;
--;;
CREATE INDEX incidents_created_at_idx ON wf.incidents (created_at);
--;;
-- LIKE 'prefix%' cannot use runs_business_key_idx unless the collation is C
CREATE INDEX runs_business_key_pattern_idx ON wf.runs (business_key text_pattern_ops);
