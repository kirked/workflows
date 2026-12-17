ALTER TABLE wf.definitions ADD COLUMN jobs varchar;
--;;
ALTER TABLE wf.jobs DROP COLUMN job_definition_id;
--;;
DROP TABLE IF EXISTS wf.job_definitions;
