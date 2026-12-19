ALTER TABLE wf.job_definitions ALTER COLUMN definition_id DROP NOT NULL;
--;;
ALTER TABLE wf.job_definitions ALTER COLUMN process_step_id DROP NOT NULL;
--;;
ALTER TABLE wf.job_definitions ADD COLUMN batch_id uuid;
--;;
CREATE INDEX wf.job_definitions_batch_id_idx ON wf.job_definitions (batch_id);
