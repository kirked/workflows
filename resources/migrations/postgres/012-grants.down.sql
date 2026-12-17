ALTER DEFAULT PRIVILEGES FOR ROLE wf_owner IN SCHEMA wf_part REVOKE ALL ON TABLES FROM wf_maintenance;
--;;
REVOKE ALL ON ALL TABLES IN SCHEMA wf_part FROM wf_maintenance;
--;;
REVOKE ALL ON ALL TABLES IN SCHEMA wf, wf_part FROM wf_service, wf_maintenance;
--;;
REVOKE ALL ON SEQUENCE wf.event_ids FROM wf_service;
