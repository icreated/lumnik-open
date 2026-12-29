-- V159 — A row of a shared hybrid table belongs to who last changed it (#2812).
--
-- The writer moved a row's content and the run that changed it (_changed_run_id, #2164), and left the connector and the
-- endpoint of whoever created it. A connector delete and an endpoint purge pick rows by those two: they took a version
-- another connector had written since, and left behind the ones the deleted connector had written. The three now move
-- together. This brings the rows already there to the same rule: the run a row names says whose version it holds.
--
-- A row whose run is not known keeps its owner: no run (written before the column), a one-shot load's, or one no longer
-- in the history. Only a table one tenant may share is read, so that a large one with a single writer is not scanned.
-- Shared, for one tenant, is either of:
--   * two connectors in the registry, which keeps a writer until its connector is deleted. A one-shot load writes
--     without a run, so once its endpoint names another table the registry alone still says it wrote this one;
--   * two endpoints: those that declare the table, those that wrote it (V138), and those whose tables V138 did not know,
--     which count for every table of their connector.
-- Idempotent.
DO $$
DECLARE
  shared record;
BEGIN
  FOR shared IN
    SELECT h.table_schema, h.table_name
      FROM connector.hybrid_table h
     WHERE EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a
                    WHERE a.attrelid = to_regclass(format('%I.%I', h.table_schema, h.table_name))
                      AND a.attname = '_changed_run_id' AND NOT a.attisdropped)
       -- The name casts keep what PostgreSQL keeps of a table's name.
       AND (EXISTS (SELECT 1 FROM connector.dynamic_table d
                     WHERE d.table_schema = h.table_schema AND d.table_name::name = h.table_name::name
                     GROUP BY d.tenant_id HAVING count(DISTINCT d.connector_id) > 1)
         OR EXISTS (SELECT 1 FROM (
             SELECT e.tenant_id, e.id FROM connector.connector_endpoint e
              WHERE split_part(e.config -> 'target' ->> 'table', '.', 1) = h.table_schema
                AND split_part(e.config -> 'target' ->> 'table', '.', 2)::name = h.table_name::name
             UNION
             SELECT w.tenant_id, w.endpoint_id FROM connector.endpoint_table w
              WHERE w.table_schema = h.table_schema AND w.table_name::name = h.table_name::name
             UNION
             SELECT w.tenant_id, w.endpoint_id FROM connector.endpoint_table w
               JOIN connector.connector_endpoint e ON e.id = w.endpoint_id
               JOIN connector.dynamic_table d ON d.connector_id = e.connector_id AND d.tenant_id = w.tenant_id
              WHERE w.table_name IS NULL
                AND d.table_schema = h.table_schema AND d.table_name::name = h.table_name::name) writer
             GROUP BY writer.tenant_id HAVING count(*) > 1))
  LOOP
    EXECUTE format(
      'UPDATE %I.%I t SET connector_id = r.connector_id, endpoint_id = r.endpoint_id FROM connector.connector_run r '
        || 'WHERE r.id = t._changed_run_id AND r.tenant_id = t.tenant_id AND r.endpoint_id IS NOT NULL '
        || 'AND (t.connector_id, t.endpoint_id) IS DISTINCT FROM (r.connector_id, r.endpoint_id)',
      shared.table_schema, shared.table_name);
  END LOOP;
END $$;
