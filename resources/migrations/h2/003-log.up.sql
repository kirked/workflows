-- H2. Differs from PostgreSQL (STORAGE.md section 7): no partitions, no BRIN/partial/prefix indexes;
-- varchar for text/json/jsonb (H2 TEXT is a CLOB and JSON rewrites whitespace), varbinary for bytea,
-- varchar array for text[]. Open-variable uniqueness is left to the root lock.
CREATE TABLE wf.events (
  period date NOT NULL,
  event_id bigint NOT NULL,
  stream_kind varchar NOT NULL,
  stream_id uuid NOT NULL,
  seq integer NOT NULL,
  root_id uuid,
  subject_id uuid,
  tenant_id varchar,
  type varchar NOT NULL,
  version smallint NOT NULL,
  at timestamp with time zone NOT NULL,
  recorded_at timestamp with time zone NOT NULL,
  actor varchar,
  op_id uuid NOT NULL,
  data varchar,
  data_salt varbinary,
  data_hash varbinary NOT NULL,
  prev_hash varbinary,
  hash varbinary NOT NULL,
  PRIMARY KEY (period, stream_id, seq)
);
--;;
CREATE INDEX wf.events_type_at_idx ON wf.events (type, at);
--;;
CREATE INDEX wf.events_subject_id_idx ON wf.events (subject_id);
--;;
CREATE INDEX wf.events_actor_at_idx ON wf.events (actor, at);
--;;
CREATE INDEX wf.events_op_id_idx ON wf.events (op_id);
--;;
CREATE INDEX wf.events_event_id_idx ON wf.events (event_id);
--;;
CREATE TABLE wf.files (
  period date NOT NULL,
  file_id uuid NOT NULL,
  owner_id uuid NOT NULL,
  name varchar,
  media_type varchar,
  size bigint NOT NULL,
  sha256 varbinary NOT NULL,
  content varbinary NOT NULL,
  created_at timestamp with time zone NOT NULL,
  PRIMARY KEY (period, file_id)
);
--;;
CREATE INDEX wf.files_owner_id_idx ON wf.files (owner_id);
--;;
CREATE TABLE wf.seals (
  seal_id bigint NOT NULL,
  last_event_id bigint NOT NULL,
  heads varbinary NOT NULL,
  root varbinary NOT NULL,
  prev_hash varbinary,
  hash varbinary NOT NULL,
  key_id varchar NOT NULL,
  signature varbinary NOT NULL,
  created_at timestamp with time zone NOT NULL,
  PRIMARY KEY (seal_id)
);
--;;
CREATE SEQUENCE wf.event_ids;
