package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.common.sql.Jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * The run-table mutation ledger (#2168): what a run changed in a table, so a materialised metric over it rebuilds only
 * when something it reads changed. Added to on the write's own connection, in the write's own transaction.
 */
public final class RunMutations {

    private RunMutations() {}

    /**
     * Adds {@code written} (rows inserted or updated) and {@code removed} (rows purged) to the run's row for the table.
     * Nothing for a write with no run, or one that changed no row. A run id that names no run of the tenant is no run
     * either, and records nothing: the one-shot CSV ingest stamps its rows with a random one.
     */
    public static void record(Connection c, long tenantId, UUID runId, String schema, String table,
                              long written, long removed) throws SQLException {
        if (runId == null || written + removed == 0) {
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
