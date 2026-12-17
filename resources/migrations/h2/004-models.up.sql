CREATE TABLE wf.deployments (
  deployment_id uuid NOT NULL,
  tenant_id varchar,
  name varchar,
  source varchar,
  created_at timestamp with time zone NOT NULL,
  PRIMARY KEY (deployment_id)
);
--;;
CREATE TABLE wf.definitions (
  definition_id uuid NOT NULL,
  kind varchar NOT NULL,
  tenant_id varchar,
  model_key varchar NOT NULL,
  version integer NOT NULL,
  version_tag varchar,
  name varchar,
  category varchar,
  deployment_id uuid NOT NULL,
  file_id uuid NOT NULL,
  diagram_id uuid,
  parent_id uuid,
  suspended boolean DEFAULT false NOT NULL,
  startable boolean DEFAULT true NOT NULL,
  hidden boolean DEFAULT false NOT NULL,
  time_to_live varchar,
  jobs varchar,
  PRIMARY KEY (definition_id),
  UNIQUE NULLS NOT DISTINCT (kind, tenant_id, model_key, version)
);
