package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2168: the run-table mutation ledger. RlsEnforcedProfile, an existing profile: its default datasource is the real
 * {@code lumnik_app}, which reads a tenant's rows and writes none.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RunMutationsIT {

    private static final UUID CONNECTOR_A = UUID.fromString("00000000-0000-0000-0000-000021680001");
    private static final UUID CONNECTOR_B = UUID.fromString("00000000-0000-0000-0000-000021680002");
    private static final UUID RUN_A = UUID.fromString("00000000-0000-0000-0000-000021680011");
    private static final UUID RUN_B = UUID.fromString("00000000-0000-0000-0000-000021680012");

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject AgroalDataSource appDs;   // the default datasource: lumnik_app, RLS-enforced

    @BeforeEach
    void twoTenantsEachWithARun() {
        clean();
        seedRun(1, CONNECTOR_A, RUN_A);
        seedRun(2, CONNECTOR_B, RUN_B);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM connector.connector WHERE id IN ('" + CONNECTOR_A + "', '" + CONNECTOR_B + "')");
    }

    @Test
    void record_adds_to_the_runs_row() throws Exception {
        record(1, RUN_A, 3, 0);
        record(1, RUN_A, 1, 2);

        assertThat(counts(RUN_A)).containsExactly("4/2");
    }

    @Test
    void record_without_a_run_or_a_change_writes_nothing() throws Exception {
        record(1, null, 5, 5);
        record(1, RUN_A, 0, 0);

        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.run_table_mutation WHERE tenant_id IN (1, 2) "
            + "AND table_name = 't_ledger2168'")).isZero();
    }

    @Test
    void a_run_id_that_names_no_run_records_nothing() throws Exception {
        UUID noRun = UUID.randomUUID();

        record(1, noRun, 3, 1);

        assertThat(counts(noRun)).isEmpty();
    }

    @Test
    void a_run_recorded_under_another_tenant_records_nothing() throws Exception {
        record(2, RUN_A, 3, 1);

        assertThat(counts(RUN_A)).isEmpty();
    }

    @Test
    void the_app_role_reads_its_tenant_only_and_writes_nothing() throws Exception {
        record(1, RUN_A, 1, 0);
        record(2, RUN_B, 1, 0);

        List<UUID> seenByOne = QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = appDs.getConnection()) {
                TenantRlsScope.applyTo(c, 1);
                return Jdbc.query(c, "read", "SELECT run_id FROM connector.run_table_mutation "
                    + "WHERE table_name = 't_ledger2168'", ps -> {}, rs -> rs.getObject(1, UUID.class));
            }
        });
        assertThat(seenByOne).containsExactly(RUN_A);

        assertThatThrownBy(() -> QuarkusTransaction.requiringNew().run(() -> {
            try (Connection c = appDs.getConnection()) {
                TenantRlsScope.applyTo(c, 1);
                Jdbc.update(c, "write", "INSERT INTO connector.run_table_mutation (tenant_id, run_id, table_schema, "
                    + "table_name) VALUES (1, '" + RUN_A + "', 'connector', 't_other2168')", ps -> {});
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        })).hasStackTraceContaining("42501");
    }

    @Test
    void a_run_delete_cascades() throws Exception {
        record(1, RUN_A, 1, 0);

        execSql(adminDs, "DELETE FROM connector.connector_run WHERE id = '" + RUN_A + "'");

        assertThat(counts(RUN_A)).isEmpty();
    }

    private void record(long tenant, UUID run, long written, long removed) throws SQLException {
        try (Connection c = adminDs.getConnection()) {
            RunMutations.record(c, tenant, run, "connector", "t_ledger2168", written, removed);
        }
    }

    private List<String> counts(UUID run) {
        return Jdbc.query(adminDs, "counts", "SELECT rows_written || '/' || rows_removed FROM "
            + "connector.run_table_mutation WHERE run_id = ?", ps -> ps.setObject(1, run), rs -> rs.getString(1));
    }

    private void seedRun(long tenant, UUID connector, UUID run) {
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + connector
            + "', " + tenant + ", 'ledger-" + connector + "', 'rest-generic')");
        execSql(adminDs, "INSERT INTO connector.connector_run (id, tenant_id, connector_id, status, sync_mode, "
            + "triggered_by) VALUES ('" + run + "', " + tenant + ", '" + connector + "', 'Completed', 'Full', 'test')");
    }
}
