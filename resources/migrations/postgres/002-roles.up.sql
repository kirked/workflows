-- Roles are cluster-wide and NOLOGIN; operators grant login and passwords.
-- Needs CREATEROLE (or superuser). Per-table grants come with the tables.
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'wf_owner') THEN
    CREATE ROLE wf_owner NOLOGIN;
  END IF;
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'wf_service') THEN
    CREATE ROLE wf_service NOLOGIN;
  END IF;
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'wf_maintenance') THEN
    CREATE ROLE wf_maintenance NOLOGIN;
  END IF;
END
$$;
--;;
ALTER SCHEMA wf OWNER TO wf_owner;
--;;
ALTER SCHEMA wf_part OWNER TO wf_owner;
--;;
REVOKE ALL ON SCHEMA wf FROM PUBLIC;
--;;
REVOKE ALL ON SCHEMA wf_part FROM PUBLIC;
--;;
GRANT USAGE ON SCHEMA wf TO wf_service, wf_maintenance;
--;;
GRANT USAGE, CREATE ON SCHEMA wf_part TO wf_maintenance;
