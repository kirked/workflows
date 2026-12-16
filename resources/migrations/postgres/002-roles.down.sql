-- Roles are cluster-wide and may be shared, so they are kept.
REVOKE ALL ON SCHEMA wf FROM wf_service, wf_maintenance;
--;;
REVOKE ALL ON SCHEMA wf_part FROM wf_maintenance;
