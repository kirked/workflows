CREATE TABLE wf.import_items (
  kind text NOT NULL,
  source_id text NOT NULL,
  status text NOT NULL,
  fingerprint bytea,
  reason text,
  data jsonb,
  updated_at timestamptz NOT NULL,
  PRIMARY KEY (kind, source_id)
);
