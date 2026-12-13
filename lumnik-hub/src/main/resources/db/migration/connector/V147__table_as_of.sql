-- V147 — the data's date of a table, as SQL the hub and the views read alike (#2455).
--
-- connector.table_streams is the rule's core: the streams that write the tables, each with what its runs attest.
--   * covered_at: the newest coverage its Completed runs attest (#2248). This is what an over_time series is cut at.
--   * attested_at: the instant that dates it for « data as of » (#2343, #2351).
-- MetricCoverage and Lux read it, under the caller's own rights: it is neither SECURITY DEFINER nor STRICT, has no
-- SET clause, and is one SELECT, so the planner inlines it into the query that calls it. Each probe then stays
-- at the head of its own index, as before (DataAsOfPlanIT). A stream is read once, whatever the number of its tables.
-- The tenant is bound in every join and checked on each run found: a run of another tenant attests nothing.
--
-- connector.table_as_of is its public face, for an Entity view that bounds a span's latest reading (#2455).
--   * It answers one instant and nothing else: the oldest stream's, null while a stream attests nothing or no
--     live connector writes the table.
--   * Its tenant is the connection's (app.current_tenant), never an argument. None, or the cross-tenant
--     sentinel 0, is refused.
--   * It answers only a caller who may read the table: no oracle on a table, or on its streams, for whoever
--     cannot read it.
--   * Its argument is a relation's identity (regclass), named from the catalog: nothing is concatenated into a
--     statement.
-- It is SECURITY DEFINER because the readers' roles cannot read the runs; its search_path is fixed, and every
-- relation it names is schema-qualified.

CREATE OR REPLACE FUNCTION connector.table_streams(tables text[], of_tenant bigint)
RETURNS TABLE (t text, tenant bigint, writer uuid, endpoint uuid, writer_name text, writer_tags text[],
               endpoint_name text, covered_at timestamptz, attested_at timestamptz)
LANGUAGE sql STABLE PARALLEL SAFE AS $$
  WITH streams AS (
    SELECT DISTINCT q.t, c.tenant_id AS tenant, c.id AS writer, e.id AS endpoint, c.name::text AS writer_name,
           c.tags AS writer_tags, e.name AS endpoint_name
    FROM (SELECT DISTINCT u.t FROM unnest($1) u(t)) q
    JOIN connector.dynamic_table dt ON dt.tenant_id = $2 AND dt.table_schema = split_part(q.t, '.', 1)
     AND dt.table_name = split_part(q.t, '.', 2)
    JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = $2 AND c.deleted_at IS NULL
    -- each endpoint that wrote the table (#2350), disabled or not; one from before V138 for every table of its
    -- writer while enabled; the writer itself when no endpoint counts, its runs then carrying none
    LEFT JOIN connector.connector_endpoint e ON e.connector_id = c.id AND e.tenant_id = $2
     AND e.deleted_at IS NULL AND EXISTS (SELECT 1 FROM connector.endpoint_table w WHERE w.endpoint_id = e.id
       AND w.tenant_id = e.tenant_id AND (w.table_name IS NULL AND e.enabled
         OR w.table_schema = dt.table_schema AND w.table_name = dt.table_name))),
  -- each probe newest first and stopped at the first, from an index whose predicate is its status and coverage
  -- (V120, V136, V137): by endpoint, or by connector over the runs that carry none; the tenant checked outside it
  dated AS (
    SELECT s.writer, s.endpoint,
      CASE WHEN s.endpoint IS NULL
        THEN (SELECT n.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
              WHERE r.status = 'Completed' AND r.source_coverage_at IS NOT NULL AND r.connector_id = s.writer
                AND r.endpoint_id IS NULL ORDER BY r.source_coverage_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant)
        ELSE (SELECT n.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
              WHERE r.status = 'Completed' AND r.source_coverage_at IS NOT NULL AND r.endpoint_id = s.endpoint
              ORDER BY r.source_coverage_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant) END AS covered_at,
      -- a Completed run's coverage, a Partial run's when it read its source to the end (#2351), the start of one
      -- that attests nothing
      greatest(
        CASE WHEN s.endpoint IS NULL
          THEN (SELECT n.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
                WHERE r.status = 'Completed' AND r.source_coverage_at IS NOT NULL AND r.connector_id = s.writer
                  AND r.endpoint_id IS NULL ORDER BY r.source_coverage_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant)
          ELSE (SELECT n.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
                WHERE r.status = 'Completed' AND r.source_coverage_at IS NOT NULL AND r.endpoint_id = s.endpoint
                ORDER BY r.source_coverage_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant) END,
        CASE WHEN s.endpoint IS NULL
          THEN (SELECT n.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
                WHERE r.status = 'Partial' AND r.source_coverage_at IS NOT NULL AND r.connector_id = s.writer
                  AND r.endpoint_id IS NULL ORDER BY r.source_coverage_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant)
          ELSE (SELECT n.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
                WHERE r.status = 'Partial' AND r.source_coverage_at IS NOT NULL AND r.endpoint_id = s.endpoint
                ORDER BY r.source_coverage_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant) END,
        CASE WHEN s.endpoint IS NULL
          THEN (SELECT n.at FROM (SELECT r.started_at AS at, r.tenant_id FROM connector.connector_run r
                WHERE r.status = 'Partial' AND r.source_coverage_at IS NULL AND r.connector_id = s.writer
                  AND r.endpoint_id IS NULL ORDER BY r.started_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant)
          ELSE (SELECT n.at FROM (SELECT r.started_at AS at, r.tenant_id FROM connector.connector_run r
                WHERE r.status = 'Partial' AND r.source_coverage_at IS NULL AND r.endpoint_id = s.endpoint
                ORDER BY r.started_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant) END) AS attested_at
    FROM (SELECT DISTINCT tenant, writer, endpoint FROM streams) s)
  SELECT s.t, s.tenant, s.writer, s.endpoint, s.writer_name, s.writer_tags, s.endpoint_name, d.covered_at,
         d.attested_at
  FROM streams s JOIN dated d ON d.writer = s.writer AND d.endpoint IS NOT DISTINCT FROM s.endpoint
$$;

CREATE OR REPLACE FUNCTION connector.table_as_of(relation regclass)
RETURNS timestamptz
LANGUAGE plpgsql STABLE STRICT SECURITY DEFINER
SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  caller_tenant bigint := nullif(pg_catalog.current_setting('app.current_tenant', true), '')::bigint;
  qualified text;
  dated timestamptz;
BEGIN
  IF caller_tenant IS NULL OR caller_tenant <= 0 THEN
    RAISE EXCEPTION 'table_as_of reads one tenant''s data: the connection names none'
      USING ERRCODE = 'insufficient_privilege';
  END IF;
  -- the role the connection logged in as: inside this function current_user is its owner
  -- IS NOT TRUE: a relation that does not exist answers null, refused too
  IF pg_catalog.has_table_privilege(session_user, relation, 'SELECT') IS NOT TRUE THEN
    RAISE EXCEPTION 'permission denied for table %', relation USING ERRCODE = 'insufficient_privilege';
  END IF;
  SELECT n.nspname || '.' || c.relname INTO qualified
  FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
  WHERE c.oid = relation AND pg_catalog.strpos(n.nspname, '.') = 0 AND pg_catalog.strpos(c.relname, '.') = 0;
  -- a name holding a dot would split as another table's (table_streams reads schema.name): it dates nothing
  IF qualified IS NULL THEN
    RETURN NULL;
  END IF;
  SELECT CASE WHEN pg_catalog.bool_and(s.attested_at IS NOT NULL) THEN pg_catalog.min(s.attested_at) END
    INTO dated
  FROM connector.table_streams(ARRAY[qualified], caller_tenant) s;
  RETURN dated;
END $$;

REVOKE ALL ON FUNCTION connector.table_streams(text[], bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION connector.table_streams(text[], bigint) TO lumnik_app;
REVOKE ALL ON FUNCTION connector.table_as_of(regclass) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION connector.table_as_of(regclass) TO lumnik_app;

-- The read-only role is provisioned outside Flyway; guarded like V91 where it is absent. It gets the public face
-- only: the core names the streams.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    GRANT EXECUTE ON FUNCTION connector.table_as_of(regclass) TO lumnik_readonly;
  ELSE
    RAISE NOTICE 'lumnik_readonly role absent — skipping the table_as_of grant.';
  END IF;
END $$;
