CREATE TABLE wf.job_definitions (
  job_definition_id uuid NOT NULL,
  definition_id uuid NOT NULL,
  process_step_id text NOT NULL,
  type text NOT NULL,
  configuration text,
  suspended boolean DEFAULT false NOT NULL,
  priority bigint,
  PRIMARY KEY (job_definition_id)
);
--;;
CREATE INDEX job_definitions_definition_id_idx ON wf.job_definitions (definition_id);
--;;
ALTER TABLE wf.jobs ADD COLUMN job_definition_id uuid;
--;;
ALTER TABLE wf.definitions DROP COLUMN jobs;
--;;
GRANT SELECT, INSERT, UPDATE, DELETE ON wf.job_definitions TO wf_service, wf_maintenance;
