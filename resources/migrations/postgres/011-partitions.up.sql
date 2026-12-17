-- No default partition: DETACH PARTITION CONCURRENTLY refuses one (DESIGN 6.2).
-- Inserts into a month without a partition fail, which is the alert to act on.
-- Parts are built detached and attached, so the parent is not held ACCESS EXCLUSIVE.
CREATE FUNCTION wf.create_partition(month date) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  m      date := date_trunc('month', month)::date;
  suffix text := to_char(m, 'YYYY_MM');
  t      text;
  parent text;
  child  text;
  made   integer := 0;
BEGIN
  PERFORM pg_advisory_xact_lock(7740290114);
  FOREACH t IN ARRAY ARRAY['runs', 'steps', 'variables', 'tasks', 'participants', 'incidents',
                           'events', 'files', 'notes', 'decisions']
  LOOP
    IF t IN ('events', 'files', 'notes', 'decisions') THEN
      parent := format('wf.%I', t);
    ELSE
      parent := format('wf_part.%I', t || '_closed');
    END IF;
    child := format('wf_part.%I', t || '_' || suffix);
    IF to_regclass(child) IS NULL THEN
      EXECUTE format('CREATE TABLE %s (LIKE %s INCLUDING DEFAULTS INCLUDING CONSTRAINTS)', child, parent);
      EXECUTE format('ALTER TABLE %s ATTACH PARTITION %s FOR VALUES FROM (%L) TO (%L)',
                     parent, child, m, (m + interval '1 month')::date);
      made := made + 1;
    END IF;
  END LOOP;
  RETURN made;
END
$$;
--;;
-- The current month and the next months_ahead, and the base period (1970-01-01).
-- Returns the number of partitions created; calling again creates none.
CREATE FUNCTION wf.create_partitions(months_ahead integer DEFAULT 3, from_month date DEFAULT current_date)
RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  made integer := wf.create_partition(date '1970-01-01');
BEGIN
  FOR i IN 0..months_ahead LOOP
    made := made + wf.create_partition((from_month + make_interval(months => i))::date);
  END LOOP;
  RETURN made;
END
$$;
--;;
-- Tables are owned by wf_owner so that the definer can attach partitions.
DO $$
DECLARE r record;
BEGIN
  FOR r IN SELECT n.nspname, c.relname, c.relkind
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           WHERE n.nspname IN ('wf', 'wf_part') AND c.relkind IN ('r', 'p', 'S')
             AND pg_get_userbyid(c.relowner) <> 'wf_owner'
  LOOP
    EXECUTE format('ALTER %s %I.%I OWNER TO wf_owner',
                   CASE r.relkind WHEN 'S' THEN 'SEQUENCE' ELSE 'TABLE' END, r.nspname, r.relname);
  END LOOP;
END
$$;
--;;
ALTER FUNCTION wf.create_partition(date) OWNER TO wf_owner;
--;;
ALTER FUNCTION wf.create_partitions(integer, date) OWNER TO wf_owner;
--;;
REVOKE ALL ON FUNCTION wf.create_partition(date) FROM PUBLIC;
--;;
REVOKE ALL ON FUNCTION wf.create_partitions(integer, date) FROM PUBLIC;
--;;
GRANT EXECUTE ON FUNCTION wf.create_partition(date), wf.create_partitions(integer, date)
  TO wf_service, wf_maintenance;
--;;
SELECT wf.create_partitions();
