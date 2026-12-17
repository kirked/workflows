CREATE TABLE wf.jobs (
  job_id uuid NOT NULL,
  kind varchar NOT NULL,
  definition_id uuid,
  run_id uuid,
  root_id uuid,
  step_id uuid,
  process_step_id varchar,
  failed_process_step_id varchar,
  batch_id uuid,
  topic varchar,
  priority bigint DEFAULT 0 NOT NULL,
  retries integer,
  due_at timestamp with time zone,
  exclusive boolean DEFAULT false NOT NULL,
  suspended boolean DEFAULT false NOT NULL,
  held boolean DEFAULT false NOT NULL,
  lock_owner varchar,
  lock_until timestamp with time zone,
  error_message varchar,
  created_at timestamp with time zone NOT NULL,
  payload varchar,
  PRIMARY KEY (job_id)
);
--;;
CREATE INDEX wf.jobs_kind_due_at_priority_idx ON wf.jobs (kind, due_at, priority DESC);
--;;
CREATE INDEX wf.jobs_topic_priority_created_at_idx ON wf.jobs (topic, priority DESC, created_at);
--;;
CREATE INDEX wf.jobs_root_id_idx ON wf.jobs (root_id);
--;;
CREATE INDEX wf.jobs_batch_id_idx ON wf.jobs (batch_id);
--;;
CREATE INDEX wf.jobs_run_id_idx ON wf.jobs (run_id);
--;;
CREATE INDEX wf.jobs_definition_id_process_step_id_idx ON wf.jobs (definition_id, process_step_id);
--;;
CREATE TABLE wf.subscriptions (
  subscription_id uuid NOT NULL,
  kind varchar NOT NULL,
  name varchar,
  definition_id uuid NOT NULL,
  run_id uuid,
  root_id uuid,
  step_id uuid,
  process_step_id varchar NOT NULL,
  created_at timestamp with time zone NOT NULL,
  PRIMARY KEY (subscription_id)
);
--;;
CREATE INDEX wf.subscriptions_kind_name_idx ON wf.subscriptions (kind, name);
--;;
CREATE INDEX wf.subscriptions_run_id_idx ON wf.subscriptions (run_id);
--;;
CREATE INDEX wf.subscriptions_definition_id_idx ON wf.subscriptions (definition_id);
