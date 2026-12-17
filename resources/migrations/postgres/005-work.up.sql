CREATE TABLE wf.runs (
  run_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  root_id uuid NOT NULL,
  parent_id uuid,
  tenant_id text,
  definition_id uuid NOT NULL,
  business_key text,
  status text NOT NULL,
  held boolean DEFAULT false NOT NULL,
  started_at timestamptz NOT NULL,
  ended_at timestamptz,
  started_by text,
  start_process_step_id text,
  end_reason text,
  restarted_from uuid,
  removal_at timestamptz,
  seq integer NOT NULL,
  state jsonb,
  PRIMARY KEY (run_id, open, period),
  FOREIGN KEY (definition_id) REFERENCES wf.definitions (definition_id)
) PARTITION BY LIST (open);
--;;
CREATE TABLE wf_part.runs_open PARTITION OF wf.runs FOR VALUES IN (true);
--;;
CREATE TABLE wf_part.runs_closed PARTITION OF wf.runs FOR VALUES IN (false)
  PARTITION BY RANGE (period);
--;;
CREATE INDEX runs_root_id_idx ON wf.runs (root_id);
--;;
CREATE INDEX runs_definition_id_started_at_idx ON wf.runs (definition_id, started_at);
--;;
CREATE INDEX runs_business_key_idx ON wf.runs (business_key);
--;;
CREATE INDEX runs_removal_at_idx ON wf.runs (removal_at);
--;;
CREATE TABLE wf.steps (
  step_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  run_id uuid NOT NULL,
  root_id uuid NOT NULL,
  definition_id uuid NOT NULL,
  parent_id uuid,
  process_step_id text NOT NULL,
  step_name text,
  step_type text NOT NULL,
  task_id uuid,
  called_run_id uuid,
  status text NOT NULL,
  completes_scope boolean DEFAULT false NOT NULL,
  started_at timestamptz NOT NULL,
  ended_at timestamptz,
  seq integer NOT NULL,
  PRIMARY KEY (step_id, open, period)
) PARTITION BY LIST (open);
--;;
CREATE TABLE wf_part.steps_open PARTITION OF wf.steps FOR VALUES IN (true);
--;;
CREATE TABLE wf_part.steps_closed PARTITION OF wf.steps FOR VALUES IN (false)
  PARTITION BY RANGE (period);
--;;
CREATE INDEX steps_run_id_idx ON wf.steps (run_id);
--;;
CREATE INDEX steps_definition_id_process_step_id_idx ON wf.steps (definition_id, process_step_id);
--;;
CREATE TABLE wf.variables (
  variable_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  run_id uuid,
  root_id uuid,
  scope_id uuid NOT NULL,
  step_id uuid,
  task_id uuid,
  name text NOT NULL,
  type text NOT NULL,
  text_value text,
  num_value numeric,
  file_id uuid,
  meta jsonb,
  status text NOT NULL,
  hidden boolean DEFAULT false NOT NULL,
  created_at timestamptz NOT NULL,
  PRIMARY KEY (variable_id, open, period)
) PARTITION BY LIST (open);
--;;
CREATE TABLE wf_part.variables_open PARTITION OF wf.variables FOR VALUES IN (true);
--;;
CREATE TABLE wf_part.variables_closed PARTITION OF wf.variables FOR VALUES IN (false)
  PARTITION BY RANGE (period);
--;;
CREATE INDEX variables_run_id_idx ON wf.variables (run_id);
--;;
CREATE INDEX variables_task_id_idx ON wf.variables (task_id);
--;;
CREATE INDEX variables_name_idx ON wf.variables (name, left(text_value, 100));
--;;
CREATE INDEX variables_name_num_value_idx ON wf.variables (name, num_value);
--;;
CREATE UNIQUE INDEX variables_open_scope_name ON wf_part.variables_open (scope_id, name);
--;;
CREATE TABLE wf.tasks (
  task_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  client_id text,
  run_id uuid,
  root_id uuid,
  definition_id uuid,
  step_id uuid,
  parent_id uuid,
  process_step_id text,
  name text,
  description text,
  assignee text,
  owner text,
  delegation text,
  priority integer DEFAULT 50 NOT NULL,
  due_at timestamptz,
  follow_up_at timestamptz,
  form_key text,
  status text NOT NULL,
  created_at timestamptz NOT NULL,
  updated_at timestamptz,
  ended_at timestamptz,
  end_reason text,
  PRIMARY KEY (task_id, open, period)
) PARTITION BY LIST (open);
--;;
CREATE TABLE wf_part.tasks_open PARTITION OF wf.tasks FOR VALUES IN (true);
--;;
CREATE TABLE wf_part.tasks_closed PARTITION OF wf.tasks FOR VALUES IN (false)
  PARTITION BY RANGE (period);
--;;
CREATE INDEX tasks_run_id_idx ON wf.tasks (run_id);
--;;
CREATE INDEX tasks_assignee_idx ON wf.tasks (assignee);
--;;
CREATE INDEX tasks_definition_id_process_step_id_idx ON wf.tasks (definition_id, process_step_id);
--;;
CREATE INDEX tasks_created_at_idx ON wf.tasks (created_at);
--;;
CREATE TABLE wf.participants (
  participant_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  task_id uuid,
  definition_id uuid,
  role text NOT NULL,
  user_id text,
  group_id text,
  added_at timestamptz NOT NULL,
  added_by text,
  removed_at timestamptz,
  removed_by text,
  PRIMARY KEY (participant_id, open, period)
) PARTITION BY LIST (open);
--;;
CREATE TABLE wf_part.participants_open PARTITION OF wf.participants FOR VALUES IN (true);
--;;
CREATE TABLE wf_part.participants_closed PARTITION OF wf.participants FOR VALUES IN (false)
  PARTITION BY RANGE (period);
--;;
CREATE INDEX participants_task_id_idx ON wf.participants (task_id);
--;;
CREATE INDEX participants_user_id_idx ON wf.participants (user_id);
--;;
CREATE INDEX participants_group_id_idx ON wf.participants (group_id);
--;;
CREATE TABLE wf.incidents (
  incident_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  run_id uuid,
  root_id uuid,
  definition_id uuid,
  step_id uuid,
  process_step_id text,
  failed_process_step_id text,
  job_id uuid,
  type text NOT NULL,
  configuration text,
  message text,
  annotation text,
  cause_id uuid,
  root_cause_id uuid,
  status text NOT NULL,
  created_at timestamptz NOT NULL,
  ended_at timestamptz,
  PRIMARY KEY (incident_id, open, period)
) PARTITION BY LIST (open);
--;;
CREATE TABLE wf_part.incidents_open PARTITION OF wf.incidents FOR VALUES IN (true);
--;;
CREATE TABLE wf_part.incidents_closed PARTITION OF wf.incidents FOR VALUES IN (false)
  PARTITION BY RANGE (period);
--;;
CREATE INDEX incidents_run_id_idx ON wf.incidents (run_id);
--;;
CREATE INDEX incidents_definition_id_idx ON wf.incidents (definition_id);
