CREATE TABLE wf.runs (
  run_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  root_id uuid NOT NULL,
  parent_id uuid,
  tenant_id varchar,
  definition_id uuid NOT NULL,
  business_key varchar,
  status varchar NOT NULL,
  held boolean DEFAULT false NOT NULL,
  started_at timestamp with time zone NOT NULL,
  ended_at timestamp with time zone,
  started_by varchar,
  start_process_step_id varchar,
  end_reason varchar,
  restarted_from uuid,
  removal_at timestamp with time zone,
  seq integer NOT NULL,
  state varchar,
  PRIMARY KEY (run_id, open, period),
  FOREIGN KEY (definition_id) REFERENCES wf.definitions (definition_id)
);
--;;
CREATE INDEX wf.runs_root_id_idx ON wf.runs (root_id);
--;;
CREATE INDEX wf.runs_definition_id_started_at_idx ON wf.runs (definition_id, started_at);
--;;
CREATE INDEX wf.runs_business_key_idx ON wf.runs (business_key);
--;;
CREATE INDEX wf.runs_removal_at_idx ON wf.runs (removal_at);
--;;
CREATE TABLE wf.steps (
  step_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  run_id uuid NOT NULL,
  root_id uuid NOT NULL,
  definition_id uuid NOT NULL,
  parent_id uuid,
  process_step_id varchar NOT NULL,
  step_name varchar,
  step_type varchar NOT NULL,
  task_id uuid,
  called_run_id uuid,
  status varchar NOT NULL,
  completes_scope boolean DEFAULT false NOT NULL,
  started_at timestamp with time zone NOT NULL,
  ended_at timestamp with time zone,
  seq integer NOT NULL,
  PRIMARY KEY (step_id, open, period)
);
--;;
CREATE INDEX wf.steps_run_id_idx ON wf.steps (run_id);
--;;
CREATE INDEX wf.steps_definition_id_process_step_id_idx ON wf.steps (definition_id, process_step_id);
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
  name varchar NOT NULL,
  type varchar NOT NULL,
  text_value varchar,
  num_value numeric,
  file_id uuid,
  meta varchar,
  status varchar NOT NULL,
  hidden boolean DEFAULT false NOT NULL,
  created_at timestamp with time zone NOT NULL,
  PRIMARY KEY (variable_id, open, period)
);
--;;
CREATE INDEX wf.variables_run_id_idx ON wf.variables (run_id);
--;;
CREATE INDEX wf.variables_task_id_idx ON wf.variables (task_id);
--;;
CREATE INDEX wf.variables_name_idx ON wf.variables (name, text_value);
--;;
CREATE INDEX wf.variables_name_num_value_idx ON wf.variables (name, num_value);
--;;
CREATE TABLE wf.tasks (
  task_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  client_id varchar,
  run_id uuid,
  root_id uuid,
  definition_id uuid,
  step_id uuid,
  parent_id uuid,
  process_step_id varchar,
  name varchar,
  description varchar,
  assignee varchar,
  owner varchar,
  delegation varchar,
  priority integer DEFAULT 50 NOT NULL,
  due_at timestamp with time zone,
  follow_up_at timestamp with time zone,
  form_key varchar,
  status varchar NOT NULL,
  created_at timestamp with time zone NOT NULL,
  updated_at timestamp with time zone,
  ended_at timestamp with time zone,
  end_reason varchar,
  PRIMARY KEY (task_id, open, period)
);
--;;
CREATE INDEX wf.tasks_run_id_idx ON wf.tasks (run_id);
--;;
CREATE INDEX wf.tasks_assignee_idx ON wf.tasks (assignee);
--;;
CREATE INDEX wf.tasks_definition_id_process_step_id_idx ON wf.tasks (definition_id, process_step_id);
--;;
CREATE INDEX wf.tasks_created_at_idx ON wf.tasks (created_at);
--;;
CREATE TABLE wf.participants (
  participant_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  task_id uuid,
  definition_id uuid,
  role varchar NOT NULL,
  user_id varchar,
  group_id varchar,
  added_at timestamp with time zone NOT NULL,
  added_by varchar,
  removed_at timestamp with time zone,
  removed_by varchar,
  PRIMARY KEY (participant_id, open, period)
);
--;;
CREATE INDEX wf.participants_task_id_idx ON wf.participants (task_id);
--;;
CREATE INDEX wf.participants_user_id_idx ON wf.participants (user_id);
--;;
CREATE INDEX wf.participants_group_id_idx ON wf.participants (group_id);
--;;
CREATE TABLE wf.incidents (
  incident_id uuid NOT NULL,
  open boolean NOT NULL,
  period date NOT NULL,
  run_id uuid,
  root_id uuid,
  definition_id uuid,
  step_id uuid,
  process_step_id varchar,
  failed_process_step_id varchar,
  job_id uuid,
  type varchar NOT NULL,
  configuration varchar,
  message varchar,
  annotation varchar,
  cause_id uuid,
  root_cause_id uuid,
  status varchar NOT NULL,
  created_at timestamp with time zone NOT NULL,
  ended_at timestamp with time zone,
  PRIMARY KEY (incident_id, open, period)
);
--;;
CREATE INDEX wf.incidents_run_id_idx ON wf.incidents (run_id);
--;;
CREATE INDEX wf.incidents_definition_id_idx ON wf.incidents (definition_id);
