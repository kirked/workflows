CREATE TABLE wf.deployments (
  deployment_id uuid NOT NULL,
  tenant_id text,
  name text,
  source text,
  created_at timestamptz NOT NULL,
  PRIMARY KEY (deployment_id)
);
--;;
CREATE TABLE wf.definitions (
  definition_id uuid NOT NULL,
  kind text NOT NULL,
  tenant_id text,
  model_key text NOT NULL,
  version integer NOT NULL,
  version_tag text,
  name text,
  category text,
  deployment_id uuid NOT NULL,
  file_id uuid NOT NULL,
  diagram_id uuid,
  parent_id uuid,
  suspended boolean DEFAULT false NOT NULL,
  startable boolean DEFAULT true NOT NULL,
  hidden boolean DEFAULT false NOT NULL,
  time_to_live text,
  jobs jsonb,
  PRIMARY KEY (definition_id),
  UNIQUE NULLS NOT DISTINCT (kind, tenant_id, model_key, version)
);
