package io.lumnik.hub.workflow.entry;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V110's row-level security, enforced (#2232): an entry's watch, its documents and its counter stay in their tenant.
 * Rows are written on the admin datasource (BYPASSRLS); only the non-owner {@code lumnik_app} role proves the policy.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class WorkflowEntryRlsIT {

    private static final long TENANT_A = 7601L;
    private static final long TENANT_B = 7602L;
    private static final String WF = "wf-entry-rls-it";
    private static final String[] TABLES =
        {"core.workflow_entry_doc", "core.workflow_entry_watch", "core.workflow_entry_counter"};

    @Inject AgroalDataSource appDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    @AfterEach
    void clean() {
        for (String t : TABLES) Jdbc.update(adminDs, "clean", "DELETE FROM " + t + " WHERE workflow_name = ?",
            ps -> ps.setString(1, WF));
    }

    private void seed(long tenant) {
        Jdbc.update(adminDs, "seed watch", "INSERT INTO core.workflow_entry_watch (tenant_id, workflow_name, "
            + "entry_name, state, fingerprint) VALUES (?, ?, 'ready-to-ship', 'UNKNOWN', '{}'::jsonb)", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, WF);
            });
        Jdbc.update(adminDs, "seed doc", "INSERT INTO core.workflow_entry_doc (tenant_id, workflow_name, entry_name, "
            + "doc_digest, doc_key, state) VALUES (?, ?, 'ready-to-ship', 'd42', '42', 'INSIDE')", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, WF);
            });
        Jdbc.update(adminDs, "seed counter", "INSERT INTO core.workflow_entry_counter (tenant_id, workflow_name, "
            + "entry_name, doc_digest, last_seq) VALUES (?, ?, 'ready-to-ship', 'd42', 1)", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, WF);
            });
    }

    private long countVisibleTo(long tenant, String table) {
        try (Connection c = appDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("BEGIN");
            st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
            try (ResultSet rs = st.executeQuery(
                    "SELECT count(*) FROM " + table + " WHERE workflow_name = '" + WF + "'")) {
                rs.next();
                long n = rs.getLong(1);
                st.execute("COMMIT");
                return n;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void the_policy_keeps_an_entry_in_its_tenant() {
        seed(TENANT_A);
        for (String t : TABLES) {
            assertThat(countVisibleTo(TENANT_B, t)).as(t + " seen from the other tenant").isZero();
            assertThat(countVisibleTo(TENANT_A, t)).as(t + " seen from its tenant").isEqualTo(1L);
        }
    }

    @Test
    void a_suspended_watch_says_why() {
        assertThatThrownBy(() -> Jdbc.update(adminDs, "suspended without reason",
            "INSERT INTO core.workflow_entry_watch (tenant_id, workflow_name, entry_name, state, fingerprint) "
                + "VALUES (?, ?, 'ready-to-ship', 'SUSPENDED', '{}'::jsonb)", ps -> {
                    ps.setLong(1, TENANT_A);
                    ps.setString(2, WF);
                }))
            .hasStackTraceContaining("workflow_entry_watch_reason_check");
    }
}
