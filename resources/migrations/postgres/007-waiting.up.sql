CREATE TABLE wf.jobs (
  job_id uuid NOT NULL,
  kind text NOT NULL,
  definition_id uuid,
  run_id uuid,
  root_id uuid,
  step_id uuid,
  process_step_id text,
  failed_process_step_id text,
  batch_id uuid,
  topic text,
  priority bigint DEFAULT 0 NOT NULL,
  retries integer,
  due_at timestamptz,
  exclusive boolean DEFAULT false NOT NULL,
  suspended boolean DEFAULT false NOT NULL,
  held boolean DEFAULT false NOT NULL,
  lock_owner text,
  lock_until timestamptz,
  error_message text,
  created_at timestamptz NOT NULL,
  payload jsonb,
  PRIMARY KEY (job_id)
);
--;;
CREATE INDEX jobs_kind_due_at_priority_idx ON wf.jobs (kind, due_at, priority DESC)
  WHERE NOT suspended AND NOT held AND retries > 0;
--;;
CREATE INDEX jobs_topic_priority_created_at_idx ON wf.jobs (topic, priority DESC, created_at)
  WHERE kind = 'external' AND NOT suspended AND NOT held AND (retries IS NULL OR retries > 0);
--;;
CREATE INDEX jobs_root_id_idx ON wf.jobs (root_id)
  WHERE lock_owner IS NOT NULL;
--;;
CREATE INDEX jobs_batch_id_idx ON wf.jobs (batch_id);
--;;
CREATE INDEX jobs_run_id_idx ON wf.jobs (run_id);
--;;
CREATE INDEX jobs_definition_id_process_step_id_idx ON wf.jobs (definition_id, process_step_id);
--;;
CREATE TABLE wf.subscriptions (
  subscription_id uuid NOT NULL,
  kind text NOT NULL,
  name text,
  definition_id uuid NOT NULL,
  run_id uuid,
  root_id uuid,
  step_id uuid,
  process_step_id text NOT NULL,
  created_at timestamptz NOT NULL,
  PRIMARY KEY (subscription_id)
);
--;;
CREATE INDEX subscriptions_kind_name_idx ON wf.subscriptions (kind, name);
--;;
CREATE INDEX subscriptions_run_id_idx ON wf.subscriptions (run_id);
--;;
CREATE INDEX subscriptions_definition_id_idx ON wf.subscriptions (definition_id);
