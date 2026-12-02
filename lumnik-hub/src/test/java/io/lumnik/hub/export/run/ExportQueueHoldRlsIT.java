package io.lumnik.hub.export.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * V112 (#2234): a held queue stays in its tenant, {@code lumnik_app} — the runner's terminal write, the apply and the
 * resume doors — writes and releases its own, the read-only role never reads one, and a pause always says when it
 * ends. Rows are seeded on the admin datasource (BYPASSRLS); only the non-owner {@code lumnik_app} proves the policy.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ExportQueueHoldRlsIT {

    private static final long TENANT_A = 7711L;
    private static final long TENANT_B = 7712L;
    private static final String EXPORT = "export-queue-hold-rls-it";

    @Inject AgroalDataSource appDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean holds", "DELETE FROM connector.export_queue_hold WHERE export_name = ?",
            ps -> ps.setString(1, EXPORT));
    }

    private void hold(long tenant) {
        Jdbc.update(adminDs, "seed hold", "INSERT INTO connector.export_queue_hold (tenant_id, export_name, state, "
            + "run_id, failures) VALUES (?, ?, 'Suspended', ?, 1)", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, EXPORT);
                ps.setObject(3, UUID.randomUUID());
            });
    }

    /** {@code sql} as {@code lumnik_app} inside {@code tenant}; the number of rows it returned or touched. */
    private long asApp(long tenant, String sql) throws SQLException {
        try (Connection c = appDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("BEGIN");
            st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
            try {
                long n;
                if (st.execute(sql)) {
                    try (ResultSet rs = st.getResultSet()) {
                        rs.next();
                        n = rs.getLong(1);
                    }
                } else {
                    n = st.getUpdateCount();
                }
                st.execute("COMMIT");
                return n;
            } catch (SQLException e) {
                st.execute("ROLLBACK");
                throw e;
            }
        }
    }

    @Test
    void the_policy_keeps_a_hold_in_its_tenant() throws SQLException {
        hold(TENANT_A);

        String count = "SELECT count(*) FROM connector.export_queue_hold WHERE export_name = '" + EXPORT + "'";
        assertThat(asApp(TENANT_B, count)).isZero();
        assertThat(asApp(TENANT_A, count)).isEqualTo(1L);
        assertThat(asApp(TENANT_B, "DELETE FROM connector.export_queue_hold WHERE export_name = '" + EXPORT + "'"))
            .as("another tenant releases nothing").isZero();
    }

    @Test
    void the_app_role_holds_and_releases_its_own_queue() throws SQLException {
        assertThat(asApp(TENANT_A, "INSERT INTO connector.export_queue_hold (tenant_id, export_name, state, run_id, "
            + "failures, next_attempt_at) VALUES (" + TENANT_A + ", '" + EXPORT + "', 'Paused', gen_random_uuid(), 1, "
            + "now() + interval '1 minute')")).isEqualTo(1L);
        assertThat(asApp(TENANT_A, "DELETE FROM connector.export_queue_hold WHERE export_name = '" + EXPORT + "'"))
            .isEqualTo(1L);
        assertThatThrownBy(() -> asApp(TENANT_A, "INSERT INTO connector.export_queue_hold (tenant_id, export_name, "
            + "state, run_id, failures) VALUES (" + TENANT_B + ", '" + EXPORT + "', 'Suspended', gen_random_uuid(), 1)"))
            .as("a tenant holds no other tenant's queue").hasMessageContaining("row-level security");
    }

    @Test
    void the_read_only_role_reads_no_hold() {
        assertThat(Jdbc.queryOne(adminDs, "readonly privilege",
            "SELECT has_table_privilege('lumnik_readonly', 'connector.export_queue_hold', 'SELECT')",
            ps -> {}, rs -> rs.getBoolean(1))).contains(false);
    }

    @Test
    void a_pause_always_says_when_it_ends_and_a_suspension_never_does() {
        assertThatThrownBy(() -> Jdbc.update(adminDs, "paused without a time", "INSERT INTO connector.export_queue_hold "
            + "(tenant_id, export_name, state, run_id, failures) VALUES (?, ?, 'Paused', gen_random_uuid(), 1)", ps -> {
                ps.setLong(1, TENANT_A);
                ps.setString(2, EXPORT);
            })).hasStackTraceContaining("export_queue_hold_next_attempt_check");
        assertThatThrownBy(() -> Jdbc.update(adminDs, "suspended with a time", "INSERT INTO connector.export_queue_hold "
            + "(tenant_id, export_name, state, run_id, failures, next_attempt_at) VALUES (?, ?, 'Suspended', "
            + "gen_random_uuid(), 1, now())", ps -> {
                ps.setLong(1, TENANT_A);
                ps.setString(2, EXPORT);
            })).hasStackTraceContaining("export_queue_hold_next_attempt_check");
    }
}
