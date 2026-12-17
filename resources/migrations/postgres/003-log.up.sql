-- PostgreSQL. H2 differences: see STORAGE.md section 7 (no partitions, varchar for text/json, varbinary, full indexes).
CREATE TABLE wf.events (
  period date NOT NULL,
  event_id bigint NOT NULL,
  stream_kind text NOT NULL,
  stream_id uuid NOT NULL,
  seq integer NOT NULL,
  root_id uuid,
  subject_id uuid,
  tenant_id text,
  type text NOT NULL,
  version smallint NOT NULL,
  at timestamptz NOT NULL,
  recorded_at timestamptz NOT NULL,
  actor text,
  op_id uuid NOT NULL,
  data json,
  data_salt bytea,
  data_hash bytea NOT NULL,
  prev_hash bytea,
  hash bytea NOT NULL,
  PRIMARY KEY (period, stream_id, seq)
) PARTITION BY RANGE (period);
--;;
CREATE INDEX events_type_at_idx ON wf.events (type, at);
--;;
CREATE INDEX events_subject_id_idx ON wf.events (subject_id);
--;;
CREATE INDEX events_actor_at_idx ON wf.events (actor, at)
  WHERE actor IS NOT NULL;
--;;
CREATE INDEX events_op_id_idx ON wf.events (op_id)
  WHERE actor IS NOT NULL;
--;;
CREATE INDEX events_event_id_idx ON wf.events USING brin (event_id);
--;;
CREATE TABLE wf.files (
  period date NOT NULL,
  file_id uuid NOT NULL,
  owner_id uuid NOT NULL,
  name text,
  media_type text,
  size bigint NOT NULL,
  sha256 bytea NOT NULL,
  content bytea NOT NULL,
  created_at timestamptz NOT NULL,
  PRIMARY KEY (period, file_id)
) PARTITION BY RANGE (period);
--;;
CREATE INDEX files_owner_id_idx ON wf.files (owner_id);
--;;
CREATE TABLE wf.seals (
  seal_id bigint NOT NULL,
  last_event_id bigint NOT NULL,
  heads bytea NOT NULL,
  root bytea NOT NULL,
  prev_hash bytea,
  hash bytea NOT NULL,
  key_id text NOT NULL,
  signature bytea NOT NULL,
  created_at timestamptz NOT NULL,
  PRIMARY KEY (seal_id)
);
--;;
CREATE SEQUENCE wf.event_ids AS bigint;
