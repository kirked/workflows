CREATE TABLE wf.batches (
  batch_id uuid NOT NULL,
  period date NOT NULL,
  type varchar NOT NULL,
  suspended boolean DEFAULT false NOT NULL,
  total_jobs integer NOT NULL,
  created_jobs integer NOT NULL,
  jobs_per_seed integer NOT NULL,
  items_per_job integer NOT NULL,
  config varchar NOT NULL,
  started_by varchar,
  started_at timestamp with time zone NOT NULL,
  execution_started_at timestamp with time zone,
  ended_at timestamp with time zone,
  removal_at timestamp with time zone,
  PRIMARY KEY (batch_id)
);
--;;
CREATE TABLE wf.filters (
  filter_id uuid NOT NULL,
  resource_type varchar NOT NULL,
  name varchar NOT NULL,
  owner varchar,
  query varchar NOT NULL,
  properties varchar,
  PRIMARY KEY (filter_id)
);
