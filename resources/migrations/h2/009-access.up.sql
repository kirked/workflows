CREATE TABLE wf.identities (
  kind varchar NOT NULL,
  identity_id varchar NOT NULL,
  stream_id uuid NOT NULL,
  name varchar,
  type varchar,
  first_name varchar,
  last_name varchar,
  email varchar,
  password_hash varchar,
  failed_logins integer DEFAULT 0 NOT NULL,
  locked_until timestamp with time zone,
  revision integer DEFAULT 0 NOT NULL,
  PRIMARY KEY (kind, identity_id)
);
--;;
CREATE TABLE wf.memberships (
  user_id varchar NOT NULL,
  group_id varchar NOT NULL,
  PRIMARY KEY (user_id, group_id)
);
--;;
CREATE INDEX wf.memberships_group_id_idx ON wf.memberships (group_id);
--;;
CREATE TABLE wf.access_rules (
  access_rule_id uuid NOT NULL,
  effect varchar NOT NULL,
  user_id varchar,
  group_id varchar,
  resource_type varchar NOT NULL,
  resource_id varchar NOT NULL,
  resource_uuid uuid,
  permissions varchar array NOT NULL,
  PRIMARY KEY (access_rule_id)
);
--;;
CREATE INDEX wf.access_rules_resource_type_resource_id_idx ON wf.access_rules (resource_type, resource_id);
--;;
CREATE INDEX wf.access_rules_resource_uuid_idx ON wf.access_rules (resource_uuid);
