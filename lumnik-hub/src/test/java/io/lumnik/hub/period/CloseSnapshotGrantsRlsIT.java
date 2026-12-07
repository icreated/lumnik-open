package io.lumnik.hub.period;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2302: a close is immutable by the database itself — {@code lumnik_app} may read and insert a close snapshot, never
 * update or delete it — and each tenant reads its own; the read-only role reads none.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class CloseSnapshotGrantsRlsIT {

    private static final String HEADER = "INSERT INTO core.close_snapshot (tenant_id, name, scope, source, tiers, "
        + "default_tier, metrics, freshness, closed_at, subjects) VALUES (%d, 'rls-q3', 'desk', "
        + "'{\"kind\":\"entity\",\"name\":\"DeskOrder\"}', '[]', 'standard', '[]', '[]', now(), 1)";
    private static final String SUBJECT = "INSERT INTO core.close_snapshot_subject (tenant_id, name, ordinal, subject, "
        + "tier, membership, \"values\") VALUES (%d, 'rls-q3', 0, '{\"code\":\"P-1\"}', 'standard', '{}', '[]')";

    @Inject AgroalDataSource appDs;                         // lumnik_app, RLS enforced
    @Inject @DataSource("admin") AgroalDataSource adminDs;  // the owner, for the cleanup

    @AfterEach
    void clean() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM core.close_snapshot_subject WHERE name = 'rls-q3'");
            st.execute("DELETE FROM core.close_snapshot WHERE name = 'rls-q3'");
        }
    }

    /** Runs {@code sql} as lumnik_app under {@code tenant}, in a transaction it commits, or rolls back on a refusal. */
    private void asApp(long tenant, String... sql) throws SQLException {
        try (Connection c = appDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("BEGIN");
            try {
                st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
                for (String s : sql) st.execute(s);
                st.execute("COMMIT");
            } catch (SQLException e) {
                st.execute("ROLLBACK");   // never hand the pool an aborted transaction
                throw e;
            }
        }
    }

    private long count(long tenant, String table) throws SQLException {
        try (Connection c = appDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("BEGIN");
            st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM " + table + " WHERE name = 'rls-q3'")) {
                rs.next();
                long n = rs.getLong(1);
                st.execute("COMMIT");
                return n;
            }
        }
    }

    @Test
    void theAppInsertsAndReadsItsTenantsCloseOnly() throws SQLException {
        asApp(4301, HEADER.formatted(4301), SUBJECT.formatted(4301));
        assertThat(count(4301, "core.close_snapshot")).isEqualTo(1);
        assertThat(count(4301, "core.close_snapshot_subject")).isEqualTo(1);
        assertThat(count(4302, "core.close_snapshot")).as("another tenant reads none").isZero();
        assertThat(count(4302, "core.close_snapshot_subject")).isZero();
    }

    @Test
    void theAppNeverUpdatesNorDeletesAClose() throws SQLException {
        asApp(4301, HEADER.formatted(4301), SUBJECT.formatted(4301));
        for (String sql : new String[]{
            "UPDATE core.close_snapshot SET subjects = 2 WHERE name = 'rls-q3'",
            "DELETE FROM core.close_snapshot WHERE name = 'rls-q3'",
            "UPDATE core.close_snapshot_subject SET tier = 'gold' WHERE name = 'rls-q3'",
            "DELETE FROM core.close_snapshot_subject WHERE name = 'rls-q3'",
            "TRUNCATE core.close_snapshot_subject",          // RLS does not see a TRUNCATE
            "TRUNCATE core.close_snapshot CASCADE"})
            assertThatThrownBy(() -> asApp(4301, sql)).as(sql).isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("42501"));
        assertThat(count(4301, "core.close_snapshot")).isEqualTo(1);
    }

    /** A close cannot name itself as the close it replaces: the database refuses it, not only the store. */
    @Test
    void aCloseNeverReplacesItself() {
        assertThatThrownBy(() -> asApp(4301, HEADER.formatted(4301).replace("subjects)", "subjects, replaces)")
            .replace("now(), 1)", "now(), 1, 'rls-q3')"))).isInstanceOf(SQLException.class)
            .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23514"));
    }

    @Test
    void theReadOnlyRoleReadsNoClose() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT has_table_privilege('lumnik_readonly', 'core.close_snapshot', "
                 + "'SELECT') OR has_table_privilege('lumnik_readonly', 'core.close_snapshot_subject', 'SELECT')")) {
            rs.next();
            assertThat(rs.getBoolean(1)).isFalse();
        }
    }
}
