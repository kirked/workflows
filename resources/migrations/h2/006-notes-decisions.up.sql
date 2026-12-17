CREATE TABLE wf.notes (
  period date NOT NULL,
  note_id uuid NOT NULL,
  kind varchar NOT NULL,
  run_id uuid,
  root_id uuid,
  task_id uuid,
  author varchar,
  name varchar,
  type varchar,
  text varchar,
  url varchar,
  file_id uuid,
  created_at timestamp with time zone NOT NULL,
  PRIMARY KEY (period, note_id)
);
--;;
CREATE INDEX wf.notes_run_id_idx ON wf.notes (run_id);
--;;
CREATE INDEX wf.notes_task_id_idx ON wf.notes (task_id);
--;;
CREATE TABLE wf.decisions (
  period date NOT NULL,
  decision_id uuid NOT NULL,
  parent_id uuid,
  run_id uuid,
  root_id uuid,
  definition_id uuid NOT NULL,
  step_id uuid,
  process_step_id varchar,
  stream_id uuid NOT NULL,
  seq integer NOT NULL,
  user_id varchar,
  evaluated_at timestamp with time zone NOT NULL,
  removal_at timestamp with time zone,
  PRIMARY KEY (period, decision_id)
);
--;;
CREATE INDEX wf.decisions_run_id_idx ON wf.decisions (run_id);
--;;
CREATE INDEX wf.decisions_definition_id_evaluated_at_idx ON wf.decisions (definition_id, evaluated_at);
