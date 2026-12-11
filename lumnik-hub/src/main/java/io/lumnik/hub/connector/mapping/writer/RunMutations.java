package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.common.sql.Jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * The run-table mutation ledger (#2168): what a run changed in a table, so a materialised metric over it rebuilds only
 * when something it reads changed. And which tables an endpoint writes (#2350): the streams a table's « data as of »
 * and its coverage count ({@code MetricCoverage}). Both added to on the write's own connection, in the write's own
 * transaction.
 */
public final class RunMutations {

    private RunMutations() {}

    /**
     * Names the run's endpoint a writer of the table, whatever the write changed: the endpoint attests that table
     * (#2350). Recorded once; its first table ends the row that stood for its tables unknown (V138), so it then counts
     * for the tables it wrote only. Nothing for a run of no endpoint. Then adds {@code written} (rows inserted or
     * updated) and {@code removed} (rows purged) to the run's row for the table, only for a write that changed a row.
     * Nothing for a write with no run. A run id that names no run of the tenant is no run either, and records nothing:
     * the one-shot CSV ingest stamps its rows with a random one.
     */
    public static void record(Connection c, long tenantId, UUID runId, String schema, String table,
                              long written, long removed) throws SQLException {
        if (runId == null) {
            return;
        }
        Jdbc.update(c, "RunMutations.writer",
            "WITH known AS (INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) "
                + "SELECT tenant_id, endpoint_id, ?, ? FROM connector.connector_run "
                + "WHERE id = ? AND tenant_id = ? AND endpoint_id IS NOT NULL "
                + "ON CONFLICT DO NOTHING RETURNING endpoint_id) "
                + "DELETE FROM connector.endpoint_table w USING known WHERE w.endpoint_id = known.endpoint_id "
                + "AND w.table_name IS NULL",
            ps -> {
                ps.setString(1, schema);
                ps.setString(2, table);
                ps.setObject(3, runId);
                ps.setLong(4, tenantId);
            });
        if (written + removed == 0) {
            return;
        }
        Jdbc.update(c, "RunMutations.record",
            "INSERT INTO connector.run_table_mutation (tenant_id, run_id, table_schema, table_name, rows_written, "
                + "rows_removed) SELECT tenant_id, id, ?, ?, ?, ? FROM connector.connector_run "
                + "WHERE id = ? AND tenant_id = ? "
                + "ON CONFLICT (run_id, table_schema, table_name) DO UPDATE SET "
                + "rows_written = run_table_mutation.rows_written + EXCLUDED.rows_written, "
                + "rows_removed = run_table_mutation.rows_removed + EXCLUDED.rows_removed",
            ps -> {
                ps.setString(1, schema);
                ps.setString(2, table);
                ps.setLong(3, written);
                ps.setLong(4, removed);
                ps.setObject(5, runId);
                ps.setLong(6, tenantId);
            });
    }
}
