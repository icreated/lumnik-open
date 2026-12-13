package io.lumnik.hub.metric;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * #2455: {@code connector.table_as_of} (V147), the data's date an Entity view reads, as the roles that read the views
 * call it. One table, shared by two tenants as every {@code connector.t_*} is, each writing it with a connector of its
 * own: each tenant reads its own instant, the one {@link MetricCoverage#AS_OF} reads, and a tenant that does not write
 * it learns what it would of a table nobody writes: nothing. The connection's tenant is the only one it reads, and none,
 * or the cross-tenant sentinel, is refused; so is a table the caller may not read. The read-only role, which runs the
 * model's SQL, executes no other function that runs with its owner's rights, and not the core that names the streams.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TableAsOfRlsIT {

    private static final long A = 924_551L;
    private static final long B = 924_552L;
    private static final long C = 924_553L;
    private static final String SHARED = "t_asof2455";
    private static final String NOBODYS = "t_asof2455_nobody";
    private static final String HIDDEN = "t_asof2455_hidden";
    /** Two endpoints of tenant A write it, one attesting an hour earlier. */
    private static final String TWO = "t_asof2455_two";
    /** Two endpoints of tenant A write it, one never attesting. */
    private static final String SILENT = "t_asof2455_silent";
    /** Named with a dot: read as {@code schema.name}, it would split as {@link #SHARED}. */
    private static final String DOTTED = "\"t_asof2455.x\"";
    private static final List<String> TABLES = List.of(SHARED, NOBODYS, HIDDEN, TWO, SILENT, DOTTED);
    private static final Instant AT_A = Instant.parse("2026-12-13T10:20:00Z");
    private static final Instant AT_B = Instant.parse("2026-12-13T09:00:00Z");

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject AgroalDataSource appDs;

    @BeforeAll
    void two_tenants_write_one_table() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            for (String table : TABLES) {
                st.execute("CREATE TABLE IF NOT EXISTS connector." + table + " (tenant_id bigint NOT NULL, v text)");
                if (!table.equals(HIDDEN)) st.execute("GRANT SELECT ON connector." + table + " TO lumnik_readonly, lumnik_app");
            }
            writes(st, A, SHARED, AT_A);
            writes(st, B, SHARED, AT_B);
            writes(st, A, TWO, AT_A, AT_A.minusSeconds(3600));
            writes(st, A, SILENT, AT_A, null);
        }
    }

    @AfterAll
    void drop() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM connector.connector_run WHERE tenant_id IN (" + A + ", " + B + ")");
            st.execute("DELETE FROM connector.endpoint_table WHERE tenant_id IN (" + A + ", " + B + ")");
            st.execute("DELETE FROM connector.dynamic_table WHERE tenant_id IN (" + A + ", " + B + ")");
            st.execute("DELETE FROM connector.connector WHERE tenant_id IN (" + A + ", " + B + ")");
            for (String table : TABLES) {
                st.execute("DROP TABLE IF EXISTS connector." + table);
            }
        }
    }

    @Test
    void each_tenant_reads_its_own_instant_the_one_data_as_of_reads() throws SQLException {
        assertThat(asOf(readonlyDs, A, SHARED)).as("tenant A, as the read-only role").isEqualTo(AT_A);
        assertThat(asOf(readonlyDs, B, SHARED)).as("tenant B, the same table").isEqualTo(AT_B);
        assertThat(asOf(appDs, A, SHARED)).as("tenant A, as the app role").isEqualTo(AT_A);

        Dated dated = Jdbc.transaction(adminDs, "TableAsOfRlsIT.asOf", (Jdbc.TxFunction<Dated>) c ->
            MetricCoverage.asOf(c, A, List.of("connector." + SHARED)).orElseThrow());
        assertThat(dated.at()).as("the instant « data as of » shows for the same table").isEqualTo(AT_A);
    }

    @Test
    void the_oldest_stream_holds_the_date_and_a_stream_that_attests_nothing_holds_it_back() throws SQLException {
        assertThat(asOf(readonlyDs, A, TWO)).as("two endpoints: the older one's").isEqualTo(AT_A.minusSeconds(3600));
        assertThat(asOf(readonlyDs, A, SILENT)).as("an endpoint no run attests yet: no date").isNull();
    }

    @Test
    void a_name_holding_a_dot_dates_nothing() throws SQLException {
        assertThat(asOf(readonlyDs, A, DOTTED)).as("never the table its name would split as").isNull();
    }

    @Test
    void a_relation_that_does_not_exist_is_refused() {
        assertThatThrownBy(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    TenantRlsScope.applyToOwnTransaction(c, A);
                    st.executeQuery("SELECT connector.table_as_of(2147483000::oid::regclass)");
                } finally {
                    c.rollback();
                }
            }
        }).isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
    }

    @Test
    void a_tenant_learns_nothing_of_a_table_another_tenant_writes() throws SQLException {
        assertThat(asOf(readonlyDs, C, SHARED)).as("tenant C does not write it: no date").isNull();
        assertThat(asOf(readonlyDs, C, NOBODYS)).as("what it learns of a table nobody writes: the same").isNull();
    }

    @Test
    void a_connection_with_no_tenant_or_the_sentinel_is_refused() {
        assertThatThrownBy(() -> raw(readonlyDs, null, SHARED)).as("no tenant")
            .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        assertThatThrownBy(() -> raw(readonlyDs, "0", SHARED)).as("the cross-tenant sentinel")
            .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        assertThatThrownBy(() -> raw(readonlyDs, "-1", SHARED)).as("a negative tenant")
            .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
    }

    @Test
    void a_table_the_caller_may_not_read_is_refused() {
        assertThatThrownBy(() -> asOf(readonlyDs, A, HIDDEN)).as("a table the read-only role is not granted")
            .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        assertThatThrownBy(() -> raw(readonlyDs, String.valueOf(A), "connector_run", "connector")).as("the runs")
            .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
    }

    @Test
    void the_read_only_role_executes_the_public_face_only() {
        List<String> definers = Jdbc.query(adminDs, "table_as_of.definers", """
            SELECT p.oid::pg_catalog.regprocedure::text FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
            WHERE p.prosecdef AND n.nspname NOT IN ('pg_catalog', 'information_schema')
              AND pg_catalog.has_function_privilege('lumnik_readonly', p.oid, 'EXECUTE')
            ORDER BY 1""", ps -> {}, rs -> rs.getString(1));
        assertThat(definers).as("functions running with their owner's rights the read-only role may call")
            .containsExactly("connector.table_as_of(regclass)");

        Boolean core = Jdbc.queryOne(adminDs, "table_as_of.core", "SELECT pg_catalog.has_function_privilege("
                + "'lumnik_readonly', 'connector.table_streams(text[], bigint)', 'EXECUTE')", ps -> {},
            rs -> rs.getBoolean(1)).orElseThrow();
        assertThat(core).as("the core names the streams: not the read-only role's").isFalse();
    }

    /**
     * {@code tenant} writes {@code table} with a connector of its own, one endpoint per instant in {@code attests}: its
     * last run attesting that instant, or, when null, none of its runs attesting anything yet.
     */
    private static void writes(Statement st, long tenant, String table, Instant... attests) throws SQLException {
        UUID connector = UUID.randomUUID();
        st.execute("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + connector + "', " + tenant + ", 'asof2455-" + tenant + "-" + table + "', "
            + "'rest-generic', '{}'::jsonb, true, ARRAY['cold'], 'Incremental', "
            + "'{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        st.execute("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (" + tenant + ", 'asof2455', 'connector', '" + table
            + "', '{}'::jsonb, '" + connector + "')");
        for (int i = 0; i < attests.length; i++) {
            UUID endpoint = UUID.randomUUID();
            st.execute("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
                + "VALUES ('" + endpoint + "', '" + connector + "', " + tenant + ", 'readings-" + i + "', '/r" + i
                + "', '{}'::jsonb)");
            st.execute("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) "
                + "VALUES (" + tenant + ", '" + endpoint + "', 'connector', '" + table + "')");
            if (attests[i] != null) runs(st, tenant, connector, endpoint, attests[i]);
        }
    }

    /** Two Completed runs of {@code endpoint}, the last attesting {@code at}. */
    private static void runs(Statement st, long tenant, UUID connector, UUID endpoint, Instant at) throws SQLException {
        for (Instant run : List.of(at.minusSeconds(600), at)) {
            st.execute("INSERT INTO connector.connector_run (tenant_id, connector_id, endpoint_id, status, sync_mode, "
                + "triggered_by, started_at, ended_at, source_coverage_at) VALUES (" + tenant + ", '" + connector
                + "', '" + endpoint + "', 'Completed', 'Incremental', 'test', '" + run + "', '" + run.plusSeconds(5)
                + "', '" + run + "')");
        }
    }

    /** {@code connector.table_as_of} of {@code connector.<table>}, read in {@code ds}'s own transaction for {@code tenant}. */
    private static Instant asOf(AgroalDataSource ds, long tenant, String table) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                TenantRlsScope.applyToOwnTransaction(c, tenant);
                return call(c, "connector", table);
            } finally {
                c.rollback();
            }
        }
    }

    private static Instant raw(AgroalDataSource ds, String tenant, String table) throws SQLException {
        return raw(ds, tenant, table, "connector");
    }

    /** The same call, the tenant set by hand ({@code SET LOCAL}), or never when null. */
    private static Instant raw(AgroalDataSource ds, String tenant, String table, String schema) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (tenant != null) {
                    try (Statement st = c.createStatement()) {
                        st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
                    }
                }
                return call(c, schema, table);
            } finally {
                c.rollback();
            }
        }
    }

    private static Instant call(Connection c, String schema, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT connector.table_as_of(?::regclass)")) {
            ps.setString(1, schema + "." + table);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return Jdbc.instant(rs, 1);
            }
        }
    }
}
