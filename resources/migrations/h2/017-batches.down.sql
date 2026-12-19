DROP INDEX IF EXISTS wf.job_definitions_batch_id_idx;
--;;
DELETE FROM wf.job_definitions WHERE batch_id IS NOT NULL;
--;;
ALTER TABLE wf.job_definitions DROP COLUMN batch_id;
--;;
ALTER TABLE wf.job_definitions ALTER COLUMN process_step_id SET NOT NULL;
--;;
ALTER TABLE wf.job_definitions ALTER COLUMN definition_id SET NOT NULL;
