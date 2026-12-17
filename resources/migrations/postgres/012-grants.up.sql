-- Service: insert-only on the log, full row access elsewhere, nothing in wf_part.
GRANT SELECT, INSERT ON wf.events, wf.files, wf.seals TO wf_service;
--;;
GRANT SELECT, INSERT, UPDATE, DELETE ON
  wf.deployments, wf.definitions, wf.runs, wf.steps, wf.variables, wf.tasks, wf.participants,
  wf.incidents, wf.notes, wf.decisions, wf.jobs, wf.subscriptions, wf.batches, wf.filters,
  wf.identities, wf.memberships, wf.access_rules, wf.import_items
  TO wf_service, wf_maintenance;
--;;
GRANT SELECT, UPDATE, DELETE ON wf.events, wf.files TO wf_maintenance;
--;;
GRANT SELECT ON wf.seals TO wf_maintenance;
--;;
GRANT USAGE, SELECT ON SEQUENCE wf.event_ids TO wf_service;
--;;
GRANT ALL ON ALL TABLES IN SCHEMA wf_part TO wf_maintenance;
--;;
ALTER DEFAULT PRIVILEGES FOR ROLE wf_owner IN SCHEMA wf_part GRANT ALL ON TABLES TO wf_maintenance;
