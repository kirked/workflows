ALTER TABLE wf.incidents ADD COLUMN cause_incident_id uuid;
--;;
ALTER TABLE wf.incidents ADD COLUMN root_incident_id uuid;
--;;
UPDATE wf.incidents SET cause_incident_id = incident_id, root_incident_id = incident_id;
