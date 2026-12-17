CREATE TABLE wf.import_items (
  kind varchar NOT NULL,
  source_id varchar NOT NULL,
  status varchar NOT NULL,
  fingerprint varbinary,
  reason varchar,
  data varchar,
  updated_at timestamp with time zone NOT NULL,
  PRIMARY KEY (kind, source_id)
);
