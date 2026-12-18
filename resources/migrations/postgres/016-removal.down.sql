DROP FUNCTION IF EXISTS wf.drop_partitions(date);
--;;
REVOKE USAGE, SELECT ON SEQUENCE wf.event_ids FROM wf_maintenance;
--;;
REVOKE INSERT ON wf.events FROM wf_maintenance;
