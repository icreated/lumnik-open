-- V138 — Which tables an endpoint writes (#2350). « data as of » and the coverage of an over_time series count, for a
-- table, each stream that writes it: a writer and each of its endpoints. connector.dynamic_table names a table's
-- writer, never its endpoint, so every endpoint of a writer counted for every table it registered: one stuck endpoint
-- held them all, and an endpoint just added left them all without a date.
--
-- A run's write records its endpoint and the table here, in the write's own transaction, whatever it changed: an
-- endpoint that attests a table without changing a row still dates it. The row dies with its endpoint, never with a
-- run: deleting old runs loses nothing. What a run wrote, not the target an endpoint declares: EntryWriters reads that
-- one (#2292), where an endpoint counts before its first run; a date counts the rows a table holds, and only those.
--
-- A row with no table stands for an endpoint whose tables are not known: it counts for every table of its writer while
-- enabled, the reading from before, until its first write records a table and removes it. Each live endpoint from
-- before this migration gets one, unless the run-table ledger (V106) already says which tables its runs changed. Both
-- lean on an endpoint writing one table, its target: what one run wrote is all it writes. An endpoint created after
-- this migration gets none: it holds no table until it writes one, and its first rows commit with its row here.
--
-- Written by lumnik_admin. lumnik_app reads its tenant's rows and writes none, as V106.

CREATE TABLE connector.endpoint_table (
    tenant_id    BIGINT NOT NULL,
    endpoint_id  UUID   NOT NULL REFERENCES connector.connector_endpoint (id) ON DELETE CASCADE,
    table_schema TEXT,
    table_name   TEXT,
    CHECK ((table_schema IS NULL) = (table_name IS NULL)),
    UNIQUE NULLS NOT DISTINCT (endpoint_id, table_schema, table_name)
);

INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name)
SELECT DISTINCT r.tenant_id, r.endpoint_id, m.table_schema, m.table_name
FROM connector.run_table_mutation m
JOIN connector.connector_run r ON r.id = m.run_id AND r.tenant_id = m.tenant_id
WHERE r.endpoint_id IS NOT NULL;

INSERT INTO connector.endpoint_table (tenant_id, endpoint_id)
SELECT e.tenant_id, e.id FROM connector.connector_endpoint e
WHERE e.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM connector.endpoint_table k WHERE k.endpoint_id = e.id);

ALTER TABLE connector.endpoint_table ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON connector.endpoint_table
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT ON connector.endpoint_table TO lumnik_app;
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON connector.endpoint_table FROM lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    REVOKE ALL ON connector.endpoint_table FROM lumnik_readonly;
  END IF;
END $$;
