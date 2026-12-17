CREATE TABLE wf.identities (
  kind text NOT NULL,
  identity_id text NOT NULL,
  stream_id uuid NOT NULL,
  name text,
  type text,
  first_name text,
  last_name text,
  email text,
  password_hash text,
  failed_logins integer DEFAULT 0 NOT NULL,
  locked_until timestamptz,
  revision integer DEFAULT 0 NOT NULL,
  PRIMARY KEY (kind, identity_id)
);
--;;
CREATE TABLE wf.memberships (
  user_id text NOT NULL,
  group_id text NOT NULL,
  PRIMARY KEY (user_id, group_id)
);
--;;
CREATE INDEX memberships_group_id_idx ON wf.memberships (group_id);
--;;
CREATE TABLE wf.access_rules (
  access_rule_id uuid NOT NULL,
  effect text NOT NULL,
  user_id text,
  group_id text,
  resource_type text NOT NULL,
  resource_id text NOT NULL,
  resource_uuid uuid,
  permissions text[] NOT NULL,
  PRIMARY KEY (access_rule_id)
);
--;;
CREATE INDEX access_rules_resource_type_resource_id_idx ON wf.access_rules (resource_type, resource_id);
--;;
CREATE INDEX access_rules_resource_uuid_idx ON wf.access_rules (resource_uuid);
