CREATE TABLE wf.notes (
  period date NOT NULL,
  note_id uuid NOT NULL,
  kind text NOT NULL,
  run_id uuid,
  root_id uuid,
  task_id uuid,
  author text,
  name text,
  type text,
  text text,
  url text,
  file_id uuid,
  created_at timestamptz NOT NULL,
  PRIMARY KEY (period, note_id)
) PARTITION BY RANGE (period);
--;;
CREATE INDEX notes_run_id_idx ON wf.notes (run_id);
--;;
CREATE INDEX notes_task_id_idx ON wf.notes (task_id);
--;;
CREATE TABLE wf.decisions (
  period date NOT NULL,
  decision_id uuid NOT NULL,
  parent_id uuid,
  run_id uuid,
  root_id uuid,
  definition_id uuid NOT NULL,
  step_id uuid,
  process_step_id text,
  stream_id uuid NOT NULL,
  seq integer NOT NULL,
  user_id text,
  evaluated_at timestamptz NOT NULL,
  removal_at timestamptz,
  PRIMARY KEY (period, decision_id)
) PARTITION BY RANGE (period);
--;;
CREATE INDEX decisions_run_id_idx ON wf.decisions (run_id);
--;;
CREATE INDEX decisions_definition_id_evaluated_at_idx ON wf.decisions (definition_id, evaluated_at);
