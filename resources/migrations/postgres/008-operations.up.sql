CREATE TABLE wf.batches (
  batch_id uuid NOT NULL,
  period date NOT NULL,
  type text NOT NULL,
  suspended boolean DEFAULT false NOT NULL,
  total_jobs integer NOT NULL,
  created_jobs integer NOT NULL,
  jobs_per_seed integer NOT NULL,
  items_per_job integer NOT NULL,
  config jsonb NOT NULL,
  started_by text,
  started_at timestamptz NOT NULL,
  execution_started_at timestamptz,
  ended_at timestamptz,
  removal_at timestamptz,
  PRIMARY KEY (batch_id)
);
--;;
CREATE TABLE wf.filters (
  filter_id uuid NOT NULL,
  resource_type text NOT NULL,
  name text NOT NULL,
  owner text,
  query jsonb NOT NULL,
  properties jsonb,
  PRIMARY KEY (filter_id)
);
