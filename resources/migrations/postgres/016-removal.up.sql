-- What `clean` needs beyond erasing and deleting: it writes tombstones, and drops whole months.
GRANT INSERT ON wf.events TO wf_maintenance;
--;;
GRANT USAGE, SELECT ON SEQUENCE wf.event_ids TO wf_maintenance;
--;;
-- Detaches and drops the partitions of a past month once every derived table is empty of it;
-- events and files go with it. Refuses the current and later months and the base period.
CREATE FUNCTION wf.drop_partitions(month date) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
  m       date := date_trunc('month', month)::date;
  suffix  text := to_char(m, 'YYYY_MM');
  t       text;
  parent  text;
  child   text;
  n       bigint;
  dropped integer := 0;
BEGIN
  IF m >= date_trunc('month', current_date)::date OR m <= date '1970-01-01' THEN
    RAISE EXCEPTION 'only past months can be dropped: %', m;
  END IF;
  PERFORM pg_advisory_xact_lock(7740290114);
  EXECUTE 'SET LOCAL lock_timeout = ''10s''';
  FOREACH t IN ARRAY ARRAY['runs', 'steps', 'variables', 'tasks', 'participants', 'incidents',
                           'notes', 'decisions']
  LOOP
    child := format('wf_part.%I', t || '_' || suffix);
    IF to_regclass(child) IS NOT NULL THEN
      EXECUTE format('SELECT count(*) FROM %s', child) INTO n;
      IF n > 0 THEN
        RAISE EXCEPTION '% still holds % rows', child, n;
      END IF;
    END IF;
  END LOOP;
  FOREACH t IN ARRAY ARRAY['runs', 'steps', 'variables', 'tasks', 'participants', 'incidents',
                           'events', 'files', 'notes', 'decisions']
  LOOP
    IF t IN ('events', 'files', 'notes', 'decisions') THEN
      parent := format('wf.%I', t);
    ELSE
      parent := format('wf_part.%I', t || '_closed');
    END IF;
    child := format('wf_part.%I', t || '_' || suffix);
    IF to_regclass(child) IS NOT NULL THEN
      EXECUTE format('ALTER TABLE %s DETACH PARTITION %s', parent, child);
      EXECUTE format('DROP TABLE %s', child);
      dropped := dropped + 1;
    END IF;
  END LOOP;
  RETURN dropped;
END
$$;
--;;
ALTER FUNCTION wf.drop_partitions(date) OWNER TO wf_owner;
--;;
REVOKE ALL ON FUNCTION wf.drop_partitions(date) FROM PUBLIC;
--;;
GRANT EXECUTE ON FUNCTION wf.drop_partitions(date) TO wf_maintenance;
