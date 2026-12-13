package io.lumnik.hub.metric;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.MetricBuilds;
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

/** #2156 V104: the materialisation tables are tenant-isolated for every role, the system sentinel included. */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricMaterializationSchemaIT {

    private static final String METRIC = "v104_schema_it";
    private static final String METRIC_ID = MetricBuilds.idOf(METRIC);

    @Inject AgroalDataSource defaultDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    @BeforeEach
    void seedManifest() throws SQLException {
        execSql(adminDs, "INSERT INTO core.metric_manifest (name, yaml_text, entity, scope) VALUES ('" + METRIC
            + "', 'x', 'customer', 'ventes')");
    }

    @AfterEach
    void clean() throws SQLException {
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'"); // cascades
    }

    private void refresh(long tenant) throws SQLException {
        execSql(adminDs, "INSERT INTO core.metric_refresh (tenant_id, metric, request_seq, definition_version, "
            + "reason, requested_at, next_attempt_at) VALUES (" + tenant + ", '" + METRIC + "', 1, 1, 'run', now(), "
            + "now())");
    }

    private long generation(long tenant, boolean current) throws SQLException {
        return generation(tenant, current, METRIC_ID);
    }

    /** A generation of {@code METRIC} carrying {@code metricId}, an SQL expression. */
    private long generation(long tenant, boolean current, String metricId) throws SQLException {
        return scalar(adminDs,
            "INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, request_seq, "
                + "watermark, computed_at, points, current) VALUES (" + tenant + ", '" + METRIC + "', " + metricId
                + ", 1, 1, '{}', now(), 1, " + current + ") RETURNING id");
    }

    private void point(long generation, long tenant) throws SQLException {
        execSql(adminDs, "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed) "
            + "VALUES (" + generation + ", " + tenant + ", '{}', '{}', 0)");
    }

    private static final String OWN_GENERATIONS = "FROM core.metric_generation WHERE metric = '" + METRIC + "'";
    private static final String OWN_POINTS = "FROM core.metric_point p JOIN core.metric_generation g "
        + "ON g.id = p.generation_id WHERE g.metric = '" + METRIC + "'";

    /** Runs the count in a transaction with the tenant set, the way the hub's own connections do. */
    private long count(AgroalDataSource ds, String tenant, String from) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
                try (ResultSet rs = st.executeQuery("SELECT count(*) " + from)) {
                    rs.next();
                    return rs.getLong(1);
                }
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    void a_point_of_another_tenant_than_its_generation_is_refused() throws SQLException {
        long g = generation(1, false);
        assertThatThrownBy(() -> point(g, 2)).satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23503"));
    }

    /** 42501 is also "permission denied for table": the grant itself must be proven, not only the policy's refusal. */
    @Test
    void lumnik_app_inserts_a_generation_and_a_point_for_its_own_tenant() throws SQLException {
        try (Connection c = defaultDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL app.current_tenant = '1'");
                long g;
                try (ResultSet rs = st.executeQuery(
                    "INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, "
                        + "request_seq, watermark, computed_at, points) VALUES (1, '" + METRIC + "', " + METRIC_ID
                        + ", 1, 1, '{}', now(), 1) "
                        + "RETURNING id")) {
                    rs.next();
                    g = rs.getLong(1);
                }
                assertThat(st.executeUpdate(
                    "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed) "
                        + "VALUES (" + g + ", 1, '{}', '{}', 0)")).isEqualTo(1);
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    void with_check_refuses_an_insert_for_another_tenant() throws SQLException {
        try (Connection c = defaultDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL app.current_tenant = '1'");
                assertThatThrownBy(() -> st.execute(
                    "INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, "
                        + "request_seq, watermark, computed_at, points) VALUES (2, '" + METRIC + "', " + METRIC_ID
                        + ", 1, 1, '{}', now(), 0)"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    void with_check_refuses_a_point_for_another_tenant() throws SQLException {
        long g = generation(1, false);
        try (Connection c = defaultDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL app.current_tenant = '1'");
                assertThatThrownBy(() -> st.execute(
                    "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed) "
                        + "VALUES (" + g + ", 2, '{}', '{}', 0)"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    void a_tenant_reads_only_its_own_generations_and_points() throws SQLException {
        long g1 = generation(1, false);
        long g2 = generation(2, false);
        point(g1, 1);
        point(g2, 2);
        assertThat(count(readonlyDs, "1", OWN_GENERATIONS)).isEqualTo(1);
        assertThat(count(readonlyDs, "1", OWN_POINTS)).isEqualTo(1);
        assertThat(count(readonlyDs, "2", OWN_GENERATIONS)).isEqualTo(1);
        assertThat(count(readonlyDs, "2", OWN_POINTS)).isEqualTo(1);
    }

    @Test
    void the_system_sentinel_reads_nothing() throws SQLException {
        point(generation(1, false), 1);
        assertThat(count(readonlyDs, "0", OWN_GENERATIONS)).isZero();
        assertThat(count(readonlyDs, "0", OWN_POINTS)).isZero();
        assertThat(count(defaultDs, "0", OWN_GENERATIONS)).isZero();
    }

    @Test
    void two_current_generations_of_one_tenant_and_metric_are_refused() throws SQLException {
        generation(1, true);
        assertThatThrownBy(() -> generation(1, true)).satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23505"));
        generation(2, true); // another tenant's current one is no conflict
    }

    @Test
    void the_order_token_never_goes_back() throws SQLException {
        try (Connection c = defaultDs.getConnection(); Statement st = c.createStatement()) {
            long first = next(st);
            long second = next(st);
            assertThat(second).isGreaterThan(first);
        }
    }

    private static long next(Statement st) throws SQLException {
        try (ResultSet rs = st.executeQuery("SELECT nextval('core.metric_request_seq')")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void readonly_cannot_read_metric_refresh() throws SQLException {
        try (Connection c = readonlyDs.getConnection(); Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.executeQuery("SELECT count(*) FROM core.metric_refresh"))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
    }

    @Test
    void an_orphan_generation_is_refused() throws SQLException {
        UUID id = MetricBuilds.metricId(adminDs, METRIC);
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        assertThatThrownBy(() -> generation(1, false, "'" + id + "'"))
            .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23503"));
    }

    /** #2427: readers name a generation's metric by the id it carries, so it is its own metric's, never another's. */
    @Test
    void a_generation_carries_its_own_metrics_id() throws SQLException {
        String other = METRIC + "_other";
        execSql(adminDs, "INSERT INTO core.metric_manifest (name, yaml_text, entity, scope) VALUES ('" + other
            + "', 'x', 'customer', 'ventes')");
        try {
            UUID others = MetricBuilds.metricId(adminDs, other);
            assertThatThrownBy(() -> generation(1, false, "'" + others + "'"))
                .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23503"));
        } finally {
            execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + other + "'");
        }
    }

    @Test
    void an_orphan_obligation_is_refused() throws SQLException {
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        assertThatThrownBy(() -> refresh(1)).satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23503"));
    }

    @Test
    void deleting_the_manifest_removes_generations_points_and_obligation() throws SQLException {
        long g1 = generation(1, true);
        long g2 = generation(2, true);
        point(g1, 1);
        point(g2, 2);
        refresh(1);
        refresh(2);
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        assertThat(scalar(adminDs, "SELECT count(*) " + OWN_GENERATIONS)).isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.metric_point WHERE generation_id IN (" + g1 + ", " + g2
            + ")")).isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.metric_refresh WHERE metric = '" + METRIC + "'"))
            .isZero();
    }
}
