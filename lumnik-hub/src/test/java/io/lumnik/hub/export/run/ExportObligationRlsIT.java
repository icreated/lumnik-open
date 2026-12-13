package io.lumnik.hub.export.run;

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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V111 (#2233): an Export's waiting deliveries stay in their tenant, the read-only role never reads them, and the
 * ledger holds an entry run to its event — one event per run, delivered at most once. Rows are written on the admin
 * datasource (BYPASSRLS); only the non-owner {@code lumnik_app} role proves the policy.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ExportObligationRlsIT {

    private static final long TENANT_A = 7701L;
    private static final long TENANT_B = 7702L;
    private static final String EXPORT = "export-obligation-rls-it";
    private static final UUID EXPORT_ID = UUID.randomUUID();

    @Inject AgroalDataSource appDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean obligations", "DELETE FROM connector.export_obligation WHERE export_name = ?",
            ps -> ps.setString(1, EXPORT));
        Jdbc.update(adminDs, "clean runs", "DELETE FROM connector.export_run WHERE export_name = ?",
            ps -> ps.setString(1, EXPORT));
    }

    private void obligation(long tenant) {
        Jdbc.update(adminDs, "seed obligation", "INSERT INTO connector.export_obligation (tenant_id, export_name, "
            + "event_id, event_xact, doc_key, entry_seq, observed_at, workflow, entry, entity_name, scope, status, export_id) "
            + "VALUES (?, ?, 42, 9, 'L-42', 1, now(), 'loading', 'ready-to-ship', 'Parcel', 'logistics', 'Pending', "
            + "gen_random_uuid())",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, EXPORT);
            });
    }

    /** An entry run of {@code event}, Completed when asked; {@code event} null leaves the entry columns empty. */
    private void run(Long event, String status) {
        Jdbc.update(adminDs, "seed run", "INSERT INTO connector.export_run (tenant_id, export_id, export_name, scope, "
            + "entity_name, destination_kind, manifest_sha256, trigger, artifact_time, status, started_at, ended_at, "
            + "row_count, byte_count, sha256, location, event_id, doc_key, entry_seq) VALUES (?, ?, ?, 'logistics', "
            + "'Parcel', 'sftp', 'sha', 'entry', now(), ?, now(), now(), 1, 1, 'h', '/in/x.csv', ?, ?, ?)", ps -> {
                ps.setLong(1, TENANT_A);
                ps.setObject(2, EXPORT_ID);   // one Export's: an event is delivered once per Export (#2394)
                ps.setString(3, EXPORT);
                ps.setString(4, status);
                ps.setObject(5, event);
                ps.setString(6, event == null ? null : "L-42");
                ps.setObject(7, event == null ? null : 1L);
            });
    }

    private long countVisibleTo(long tenant) {
        try (Connection c = appDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("BEGIN");
            st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
            try (ResultSet rs = st.executeQuery(
                    "SELECT count(*) FROM connector.export_obligation WHERE export_name = '" + EXPORT + "'")) {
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
    void the_policy_keeps_a_delivery_in_its_tenant() {
        obligation(TENANT_A);

        assertThat(countVisibleTo(TENANT_B)).isZero();
        assertThat(countVisibleTo(TENANT_A)).isEqualTo(1L);
    }

    @Test
    void the_read_only_role_reads_no_delivery() {
        assertThat(Jdbc.queryOne(adminDs, "readonly privilege",
            "SELECT has_table_privilege('lumnik_readonly', 'connector.export_obligation', 'SELECT')",
            ps -> {}, rs -> rs.getBoolean(1))).contains(false);
    }

    @Test
    void an_entry_run_names_its_event() {
        assertThatThrownBy(() -> run(null, "Completed")).hasStackTraceContaining("export_run_entry_event_check");
    }

    @Test
    void an_event_is_delivered_once() {
        run(42L, "Completed");

        assertThatThrownBy(() -> run(42L, "Completed")).hasStackTraceContaining("uq_export_run_event_delivered");
    }
}
