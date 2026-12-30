-- V162 — an older export put back dates its table by itself (#2840).
--
-- A source of one file rewrites its table with each version of the file: an older export put back gives the older rows.
-- Their date was the newest coverage any run had attested (V147), so yesterday's rows were shown as today's. For such a
-- source the date and the coverage are now those of the last export accepted: the newest run by its start, not by what
-- it covers. A source that adds rows keeps V147's rule.
--
-- connector.whole_file_source is CsvFullRefresh.isFullRefresh, as SQL reads a stored config: one local file, or one
-- sftp file declared refresh.snapshot. WholeFileSourceIT holds the two together.
--
-- connector.table_streams gains two columns, so it is dropped and made again; connector.table_as_of reads it by name.
--   * whole_file: the stream is such a source.
--   * stepped_back_from: the newest coverage it had attested, when the last export accepted is older; null otherwise.

CREATE FUNCTION connector.whole_file_source(type_id text, config jsonb)
RETURNS boolean
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT coalesce($1 = 'csv-file' AND s.path ~ '\S' AND s.path !~ '[*?]'
    AND (s.kind = 'local' OR s.kind = 'sftp' AND $2 #> '{refresh,snapshot}' = 'true'::jsonb), false)
  FROM (SELECT CASE WHEN jsonb_typeof($2 -> 'transport') = 'object' THEN
                 CASE WHEN $2 -> 'transport' ? 'kind' THEN $2 #>> '{transport,kind}' ELSE 'local' END
               ELSE 'local' END AS kind,
               CASE WHEN jsonb_typeof($2 -> 'transport') = 'object' THEN
                 CASE WHEN jsonb_typeof($2 #> '{transport,path}') = 'string' THEN $2 #>> '{transport,path}' END
               ELSE $2 ->> 'path' END AS path) s
$$;

-- A whole file's newest run that says something of it, by start: a file polled every minute and unchanged leaves runs
-- that say nothing, and reading past them all is what this index avoids.
CREATE INDEX IF NOT EXISTS idx_run_endpoint_said
    ON connector.connector_run (endpoint_id, started_at DESC)
    WHERE status = 'Partial' OR source_coverage_at IS NOT NULL;

DROP FUNCTION connector.table_streams(text[], bigint);

CREATE FUNCTION connector.table_streams(tables text[], of_tenant bigint)
RETURNS TABLE (t text, tenant bigint, writer uuid, endpoint uuid, writer_name text, writer_tags text[],
               endpoint_name text, covered_at timestamptz, attested_at timestamptz,
               whole_file boolean, stepped_back_from timestamptz)
LANGUAGE sql STABLE PARALLEL SAFE AS $$
  WITH streams AS (
    SELECT DISTINCT q.t, c.tenant_id AS tenant, c.id AS writer, e.id AS endpoint, c.name::text AS writer_name,
           c.tags AS writer_tags, e.name AS endpoint_name,
           e.id IS NOT NULL AND connector.whole_file_source(c.type_id, c.config) AS whole_file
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
  newest AS (
    SELECT s.writer, s.endpoint, s.whole_file, s.tenant,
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
    FROM (SELECT DISTINCT tenant, writer, endpoint, whole_file FROM streams) s),
  -- a whole file (#2840): the table is the last one accepted, so its runs are read by their start, never by what they
  -- cover. Its coverage is the last Completed run's, held back by a Partial one that read an older file to its end after
  -- it: those rows are the table's. A Partial run never takes it further, since it left rows out, and one with no
  -- coverage says nothing of it.
  dated AS (
    SELECT n.writer, n.endpoint, n.whole_file,
      CASE WHEN n.whole_file
        -- the older of the last Completed run and the last run of either kind, each from the head of the index by start
        THEN least(
          (SELECT l.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
              WHERE r.endpoint_id = n.endpoint AND r.status = 'Completed' AND r.source_coverage_at IS NOT NULL
              ORDER BY r.started_at DESC LIMIT 1) l WHERE l.tenant_id = n.tenant),
          CASE WHEN n.covered_at IS NOT NULL THEN
            (SELECT l.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id FROM connector.connector_run r
              WHERE r.endpoint_id = n.endpoint AND r.status IN ('Completed', 'Partial') AND r.source_coverage_at IS NOT NULL
              ORDER BY r.started_at DESC LIMIT 1) l WHERE l.tenant_id = n.tenant) END)
        ELSE n.covered_at END AS covered_at,
      CASE WHEN n.whole_file
        THEN (SELECT l.at FROM (SELECT coalesce(r.source_coverage_at, r.started_at) AS at, r.tenant_id
              FROM connector.connector_run r WHERE r.endpoint_id = n.endpoint
                AND (r.status = 'Partial' OR r.status = 'Completed' AND r.source_coverage_at IS NOT NULL)
              ORDER BY r.started_at DESC LIMIT 1) l WHERE l.tenant_id = n.tenant)
        ELSE n.attested_at END AS attested_at,
      -- the newest it ever covered, by a run that ended Partial too (a file read under a guessed encoding always does)
      CASE WHEN n.whole_file
        THEN greatest(n.covered_at, (SELECT l.at FROM (SELECT r.source_coverage_at AS at, r.tenant_id
              FROM connector.connector_run r WHERE r.endpoint_id = n.endpoint AND r.status = 'Partial'
                AND r.source_coverage_at IS NOT NULL ORDER BY r.source_coverage_at DESC LIMIT 1) l
              WHERE l.tenant_id = n.tenant)) END AS newest_at
    FROM newest n)
  SELECT s.t, s.tenant, s.writer, s.endpoint, s.writer_name, s.writer_tags, s.endpoint_name, d.covered_at,
         d.attested_at, d.whole_file,
         CASE WHEN d.newest_at > d.attested_at THEN d.newest_at END
  FROM streams s JOIN dated d ON d.writer = s.writer AND d.endpoint IS NOT DISTINCT FROM s.endpoint
$$;

REVOKE ALL ON FUNCTION connector.table_streams(text[], bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION connector.table_streams(text[], bigint) TO lumnik_app;
REVOKE ALL ON FUNCTION connector.whole_file_source(text, jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION connector.whole_file_source(text, jsonb) TO lumnik_app;
