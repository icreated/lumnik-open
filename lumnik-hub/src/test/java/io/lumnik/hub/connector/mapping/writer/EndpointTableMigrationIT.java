package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2350: V138 knows the endpoints from before it, which no write recorded. Flyway ran it before the test boots, so the
 * test makes the state from before (endpoints, their runs, the run-table ledger, no row in connector.endpoint_table)
 * and replays the migration's own two backfill statements. Each case runs in one transaction rolled back after it.
 */
@QuarkusTest
class EndpointTableMigrationIT {

    private static final String V138 = "db/migration/connector/V138__endpoint_table.sql";
    private static final long TENANT = 23_501;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000023500001");

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private Connection tx;

    @BeforeEach
    void before() throws Exception {
        tx = adminDs.getConnection();
        tx.setAutoCommit(false);
        exec("DELETE FROM connector.endpoint_table",   // the state from before V138: no row, the backfill alone
            "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + CONNECTOR + "', " + TENANT
                + ", 'mig2350', 'jdbc-generic')");
    }

    @AfterEach
    void rollback() throws Exception {
        tx.rollback();
        tx.setAutoCommit(true);
        tx.close();
    }

    @Test
    void an_endpoint_whose_runs_changed_rows_is_known_by_their_tables() throws Exception {
        UUID orders = endpoint("orders", true);
        changed(run(orders), "t_orders2350");
        changed(run(orders), "t_orders2350");
        changed(run(null), "t_flat2350");   // a run of the connector alone names no endpoint

        replayBackfill();

        assertThat(writes(orders)).containsExactly("connector.t_orders2350");
        assertThat(rowsOfTheTenant()).isEqualTo(1);
    }

    @Test
    void an_endpoint_the_ledger_never_names_counts_for_every_table() throws Exception {
        UUID quiet = endpoint("quiet", true);
        run(quiet);

        replayBackfill();

        assertThat(writes(quiet)).containsExactly("every table");
    }

    @Test
    void a_disabled_endpoint_is_known_as_an_enabled_one_is() throws Exception {
        UUID returns = endpoint("returns", false);
        changed(run(returns), "t_returns2350");
        UUID idle = endpoint("idle", false);

        replayBackfill();

        assertThat(writes(returns)).containsExactly("connector.t_returns2350");
        assertThat(writes(idle)).as("not known: counts nowhere while disabled").containsExactly("every table");
    }

    @Test
    void a_deleted_endpoint_gets_no_row() throws Exception {
        UUID gone = endpoint("gone", true);
        exec("UPDATE connector.connector_endpoint SET deleted_at = now() WHERE id = '" + gone + "'");

        replayBackfill();

        assertThat(writes(gone)).isEmpty();
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private UUID endpoint(String name, boolean enabled) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config, enabled) "
            + "VALUES ('" + id + "', '" + CONNECTOR + "', " + TENANT + ", '" + name + "', '/" + name + "', '{}'::jsonb, "
            + enabled + ")");
        return id;
    }

    /** A run of {@code endpoint} ({@code null}: of the connector alone). */
    private UUID run(UUID endpoint) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, sync_mode, "
            + "triggered_by) VALUES ('" + id + "', " + TENANT + ", '" + CONNECTOR + "', "
            + (endpoint == null ? "NULL" : "'" + endpoint + "'") + ", 'Completed', 'Full', 'test')");
        return id;
    }

    /** The ledger says {@code run} changed a row of {@code connector.<table>} (V106). */
    private void changed(UUID run, String table) throws Exception {
        exec("INSERT INTO connector.run_table_mutation (tenant_id, run_id, table_schema, table_name, rows_written) "
            + "VALUES (" + TENANT + ", '" + run + "', 'connector', '" + table + "', 1)");
    }

    /** V138's statements that fill connector.endpoint_table, as the migration holds them. */
    private void replayBackfill() throws Exception {
        String sql;
        try (InputStream in = Objects.requireNonNull(getClass().getClassLoader().getResourceAsStream(V138),
            V138 + " is not on the test classpath")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> backfill = Stream.of(sql.split(";")).map(String::strip)
            .filter(s -> s.startsWith("INSERT INTO connector.endpoint_table")).toList();
        assertThat(backfill).as("the ledger's tables, then the unknown rows").hasSize(2);
        exec(backfill.toArray(String[]::new));
    }

    /** The tables {@code endpoint} is recorded a writer of; {@code every table} for its unknown row. */
    private List<String> writes(UUID endpoint) throws Exception {
        try (PreparedStatement ps = tx.prepareStatement("SELECT coalesce(table_schema || '.' || table_name, "
            + "'every table') FROM connector.endpoint_table WHERE endpoint_id = ? ORDER BY 1")) {
            ps.setObject(1, endpoint);
            List<String> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
            return out;
        }
    }

    private long rowsOfTheTenant() throws Exception {
        try (Statement st = tx.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM connector.endpoint_table WHERE tenant_id = "
                 + TENANT)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void exec(String... sql) throws Exception {
        try (Statement st = tx.createStatement()) {
            for (String s : sql) st.execute(s);
        }
    }
}
