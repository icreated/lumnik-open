-- V106 — What a run changed, per table (#2168). A materialised metric rebuilds only when a run changed a row it reads;
-- this ledger is how a run says so: one row per run and table, the rows the write inserted or updated and those a
-- purge removed. The writers add to it on their own connection, in the write's own transaction, only for a count above
-- zero; a write with no run records nothing. The row dies with its run.
-- Written by lumnik_admin. lumnik_app reads its tenant's rows and writes none: the default privileges of schema
-- connector give it DML on a new table, revoked below, as V98 does. lumnik_readonly is not granted it either (V93
-- removed the default SELECT), so ReadonlyGrantsInventoryRlsIT stays as it is.

CREATE TABLE connector.run_table_mutation (
    tenant_id    BIGINT NOT NULL,
    run_id       UUID   NOT NULL REFERENCES connector.connector_run (id) ON DELETE CASCADE,
    table_schema TEXT   NOT NULL,
    table_name   TEXT   NOT NULL,
    rows_written BIGINT NOT NULL DEFAULT 0,
    rows_removed BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (run_id, table_schema, table_name)
);

-- The question the metric asks: which runs touched this table.
CREATE INDEX run_table_mutation_table_idx ON connector.run_table_mutation (tenant_id, table_schema, table_name);

ALTER TABLE connector.run_table_mutation ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON connector.run_table_mutation
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT ON connector.run_table_mutation TO lumnik_app;
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON connector.run_table_mutation FROM lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    REVOKE ALL ON connector.run_table_mutation FROM lumnik_readonly;
  END IF;
END $$;
