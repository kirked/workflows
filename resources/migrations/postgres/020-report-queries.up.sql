-- step reports read a time window of one definition
CREATE INDEX steps_definition_ended_idx ON wf.steps (definition_id, ended_at) WHERE NOT open;
