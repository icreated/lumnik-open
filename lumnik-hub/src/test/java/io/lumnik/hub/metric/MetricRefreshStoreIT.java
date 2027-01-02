package io.lumnik.hub.metric;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.quarkus.agroal.DataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2156: the durable refresh obligations and the universe. RlsEnforcedProfile, an existing profile: the store runs on
 * the admin pool, but a request is also written from a tenant-bound {@code default} connection (the endpoint purge).
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricRefreshStoreIT {

    private static final String METRIC = "metric2156_store";
    private static final String METRIC_ID = MetricBuilds.idOf(METRIC);
    private static final long LIVE = 91561L;
    private static final long ARCHIVED = 91562L;
    /** Materialised metrics owned by LIVE, by ARCHIVED, and shared: the universe test's. */
    private static final String OWNED_LIVE = "metric2156_u_live";
    private static final String OWNED_ARCHIVED = "metric2156_u_arch";
    private static final String SHARED = "metric2156_u_shared";

    @Inject MetricRefreshStore store;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject AgroalDataSource defaultDs;

    @BeforeEach
    void aMetricAndTwoTenants() {
        clean();
        sql("INSERT INTO core.metric_manifest (name, yaml_text, entity, scope) VALUES ('" + METRIC
            + "', 'x', 'customer', 'ventes')");
        sql("INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (" + LIVE
            + ", 't2156live', 'Live', now(), now()), (" + ARCHIVED + ", 't2156arch', 'Archived', now(), now())");
        sql("UPDATE identity.tenant SET archived_at = now() WHERE id = " + ARCHIVED);
    }

    @AfterEach
    void clean() {
        sql("DELETE FROM core.metric_manifest WHERE name IN ('" + METRIC + "', '" + OWNED_LIVE + "', '" + OWNED_ARCHIVED
            + "', '" + SHARED + "')"); // cascades
        sql("DELETE FROM identity.tenant WHERE id IN (" + LIVE + ", " + ARCHIVED + ")");
    }

    @Test
    void request_draws_a_token_above_every_earlier_one_even_after_the_row_was_deleted() {
        request(5L, "run");
        long first = seq(5L);
        sql("DELETE FROM core.metric_refresh WHERE metric = '" + METRIC + "'");
        request(5L, "run");
        assertThat(seq(5L)).isGreaterThan(first);
        long second = seq(5L);
        request(5L, "resolution");
        assertThat(seq(5L)).isGreaterThan(second);
        assertThat(row(5L, "reason")).isEqualTo("resolution");
    }

    /** The recheck's write (#2170): an obligation another path wrote meanwhile keeps its token and its cause. */
    @Test
    void requestUnlessPending_never_overwrites_a_pending_obligation() throws Exception {
        request(5L, "resolution");
        long seq = seq(5L);
        String run = row(5L, "triggering_run_id");
        try (Connection c = connection()) {
            store.requestUnlessPending(c, 5L, METRIC, 1, "recheck");
        }
        assertThat(row(5L, "reason")).isEqualTo("resolution");
        assertThat(row(5L, "triggering_run_id")).isEqualTo(run);
        assertThat(seq(5L)).isEqualTo(seq);

        sql("DELETE FROM core.metric_refresh WHERE metric = '" + METRIC + "'");
        try (Connection c = connection()) {
            store.requestUnlessPending(c, 5L, METRIC, 1, "recheck");
        }
        assertThat(row(5L, "reason")).isEqualTo("recheck");
        assertThat(row(5L, "triggering_run_id")).isNull();
        assertThat(seq(5L)).isGreaterThan(seq);
    }

    @Test
    void requested_at_is_kept_while_pending() {
        request(5L, "run");
        sql("UPDATE core.metric_refresh SET requested_at = now() - interval '1 hour' WHERE metric = '" + METRIC + "'");
        String before = row(5L, "requested_at");
        request(5L, "run");
        assertThat(row(5L, "requested_at")).isEqualTo(before);
        sql("DELETE FROM core.metric_refresh WHERE metric = '" + METRIC + "'");
        request(5L, "run");
        assertThat(row(5L, "requested_at")).isNotEqualTo(before);
    }

    @Test
    void a_shared_metric_universe_is_every_tenant_but_hubadmin() {
        try (Connection c = connection()) {
            assertThat(store.universe(c, null)).contains(LIVE, ARCHIVED).doesNotContain(DeploymentTenancy.HUBADMIN_TENANT);
            Jdbc.transaction(c, "test", cc -> {
                store.requestUniverse(cc, METRIC, null, 3, "apply");
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        assertThat(tenantsWithObligation()).contains(LIVE, ARCHIVED).doesNotContain(DeploymentTenancy.HUBADMIN_TENANT);
        assertThat(row(LIVE, "definition_version")).isEqualTo("3");
        assertThat(row(LIVE, "reason")).isEqualTo("apply");
    }

    @Test
    void an_owned_metric_universe_is_its_owner() throws Exception {
        try (Connection c = connection()) {
            assertThat(store.universe(c, LIVE)).containsExactly(LIVE);
            store.requestUniverse(c, METRIC, LIVE, 1, "apply");
        }
        assertThat(tenantsWithObligation()).containsExactly(LIVE);
    }

    /** #2869: a deactivated tenant is paused. It keeps its results and what it is owed; nothing is built until it returns. */
    @Test
    void a_paused_owner_keeps_its_metric_and_is_built_nothing() throws Exception {
        materialised(OWNED_ARCHIVED, ARCHIVED);
        try (Connection c = connection()) {
            assertThat(store.universe(c, ARCHIVED)).containsExactly(ARCHIVED);
            assertThat(store.materialisedOver(c, ARCHIVED, null))
                .extracting(MetricRefreshStore.Materialised::metric).contains(OWNED_ARCHIVED);
            store.requestUniverse(c, METRIC, ARCHIVED, 1, "apply");
        }
        assertThat(tenantsWithObligation()).containsExactly(ARCHIVED);
        assertThat(due()).as("owed, and waiting").doesNotContain(ARCHIVED);

        sql("UPDATE identity.tenant SET archived_at = NULL, resumed_at = now() WHERE id = " + ARCHIVED);
        assertThat(due()).contains(ARCHIVED);
    }

    private List<Long> due() {
        return store.due(1000).stream().filter(d -> d.metric().equals(METRIC)).map(MetricRefreshStore.Due::tenant).toList();
    }

    /**
     * universe() and READS_UNIVERSE state one rule from either side: for an owned, a paused tenant's and a shared metric,
     * the tenants of its universe are the tenants whose reads select it, hubadmin and a paused tenant included.
     */
    @Test
    void the_universe_of_a_metric_is_the_tenants_whose_reads_select_it() throws Exception {
        Map<String, Long> owners = new LinkedHashMap<>();
        owners.put(OWNED_LIVE, LIVE);
        owners.put(OWNED_ARCHIVED, ARCHIVED);
        owners.put(SHARED, null);
        owners.forEach(this::materialised);
        List<Long> tenants = List.of(1L, LIVE, ARCHIVED, DeploymentTenancy.HUBADMIN_TENANT);
        try (Connection c = connection()) {
            for (Map.Entry<String, Long> metric : owners.entrySet()) {
                List<Long> selecting = tenants.stream().filter(t -> reads(c, t, metric.getKey())).toList();
                assertThat(store.universe(c, metric.getValue())).as(metric.getKey()).filteredOn(tenants::contains)
                    .containsExactlyInAnyOrderElementsOf(selecting);
            }
        }
    }

    /** Whether both of READS_UNIVERSE's readers select {@code metric} for {@code tenant}; they must agree. */
    private boolean reads(Connection c, long tenant, String metric) {
        boolean over = store.materialisedOver(c, tenant, null).stream().anyMatch(m -> m.metric().equals(metric));
        boolean overEntity = store.materialisedOverEntity(c, tenant, "customer").stream()
            .anyMatch(m -> m.metric().equals(metric));
        assertThat(overEntity).as("materialisedOverEntity agrees with materialisedOver").isEqualTo(over);
        return over;
    }

    private void materialised(String name, Long owner) {
        sql("INSERT INTO core.metric_manifest (name, yaml_text, entity, scope, owner_tenant_id, materialize) VALUES ('"
            + name + "', 'x', 'customer', 'ventes', " + owner + ", true)");
    }

    @Test
    void an_obligation_written_in_a_rolled_back_transaction_leaves_none() throws Exception {
        try (Connection c = connection()) {
            c.setAutoCommit(false);
            store.requestUniverse(c, METRIC, null, 1, "apply");
            assertThat(tenantsWithObligation()).as("not visible before the commit").isEmpty();
            c.rollback();
        }
        assertThat(tenantsWithObligation()).isEmpty();
    }

    @Test
    void forget_removes_every_tenants_rows() {
        for (long t : List.of(5L, 6L)) {
            request(t, "run");
            sql("WITH g AS (INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, "
                + "request_seq, watermark, computed_at, points, current) VALUES (" + t + ", '" + METRIC + "', "
                + METRIC_ID + ", 1, 1, '{}', now(), 1, "
                + "true) RETURNING id) INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, "
                + "disputed) SELECT id, " + t + ", '{}', '{}', 0 FROM g");
        }
        try (Connection c = connection()) {
            store.forget(c, METRIC);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        assertThat(count("core.metric_refresh")).isZero();
        assertThat(count("core.metric_generation")).isZero();
        assertThat(count("core.metric_point")).isZero();
    }

    @Test
    void withdraw_leaves_no_current_generation_and_a_due_obligation() throws Exception {
        sql("INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, request_seq, "
            + "watermark, computed_at, points, current) VALUES (5, '" + METRIC + "', " + METRIC_ID
            + ", 1, 1, '{}', now(), 1, true)");
        try (Connection c = connection()) {
            store.withdraw(c, 5L, METRIC, 2, "purge");
        }
        assertThat(Jdbc.queryOne(adminDs, "current", "SELECT count(*) FROM core.metric_generation WHERE metric = ? "
            + "AND current", ps -> ps.setString(1, METRIC), rs -> rs.getLong(1))).contains(0L);
        assertThat(store.due(100)).anySatisfy(d -> {
            assertThat(d.tenant()).isEqualTo(5L);
            assertThat(d.metric()).isEqualTo(METRIC);
            assertThat(d.definitionVersion()).isEqualTo(2);
        });
    }

    @Test
    void ended_publishing_deletes_the_row_only_for_the_request_it_answered() {
        request(5L, "run");
        long old = seq(5L);
        request(5L, "run"); // a newer event while the build ran
        store.ended(5L, METRIC, old, 1, MaterializeOutcome.PUBLISHED, null);
        assertThat(count("core.metric_refresh")).as("the newer request survives").isEqualTo(1);
        store.ended(5L, METRIC, seq(5L), 1, MaterializeOutcome.SUPERSEDED, null);
        assertThat(count("core.metric_refresh")).isZero();
    }

    @Test
    void ddl_preempted_is_due_in_30s_without_counting() {
        request(5L, "run");
        store.ended(5L, METRIC, seq(5L), 1, MaterializeOutcome.DDL_PREEMPTED, null);
        assertThat(row(5L, "attempts")).isEqualTo("0");
        assertThat(row(5L, "last_error")).isNull();
        assertThat(secondsAhead(5L)).isCloseTo(30.0, offset(5.0));
        assertThat(dueFor(5L)).isEmpty();
    }

    @Test
    void timeout_backs_off_1m_then_2m_capped_at_1h() {
        request(5L, "run");
        store.ended(5L, METRIC, seq(5L), 1, MaterializeOutcome.TIMEOUT, "timeout");
        assertThat(row(5L, "attempts")).isEqualTo("1");
        assertThat(row(5L, "last_error")).isEqualTo("timeout");
        assertThat(secondsAhead(5L)).isCloseTo(60.0, offset(5.0));
        store.ended(5L, METRIC, seq(5L), 1, MaterializeOutcome.ERROR, "XX000");
        assertThat(row(5L, "attempts")).isEqualTo("2");
        assertThat(row(5L, "last_error")).isEqualTo("XX000");
        assertThat(secondsAhead(5L)).isCloseTo(120.0, offset(5.0));
        sql("UPDATE core.metric_refresh SET attempts = 20 WHERE metric = '" + METRIC + "'");
        store.ended(5L, METRIC, seq(5L), 1, MaterializeOutcome.ERROR, "XX000");
        assertThat(secondsAhead(5L)).isCloseTo(3600.0, offset(5.0));
    }

    /**
     * The cap holds however many attempts: 1 min * 2^attempts leaves interval's range near 38 attempts (22008), and
     * {@code least} computes both arguments, so the ending itself would fail at every build from then on.
     */
    @ParameterizedTest
    @ValueSource(ints = {40, 2000})
    void the_backoff_stays_capped_at_1h_however_many_attempts(int attempts) {
        request(5L, "run");
        sql("UPDATE core.metric_refresh SET attempts = " + attempts + " WHERE metric = '" + METRIC + "'");
        store.ended(5L, METRIC, seq(5L), 1, MaterializeOutcome.ERROR, "XX000");
        assertThat(row(5L, "attempts")).isEqualTo(String.valueOf(attempts + 1));
        assertThat(secondsAhead(5L)).isCloseTo(3600.0, offset(5.0));
    }

    @Test
    void a_late_failure_never_touches_the_row_of_a_newer_request() {
        request(5L, "run");
        long old = seq(5L);
        request(5L, "run");
        store.ended(5L, METRIC, old, 1, MaterializeOutcome.ERROR, "XX000");
        assertThat(row(5L, "attempts")).isEqualTo("0");
        assertThat(dueFor(5L)).hasSize(1);
    }

    /** #2897: a run asked again while the build ran out of time. The metric is as heavy for it, and it waits too. */
    @Test
    void a_late_timeout_holds_back_what_a_run_asked_meanwhile() {
        request(5L, "run");
        long building = seq(5L);
        request(5L, "run");
        long asked = seq(5L);

        store.ended(5L, METRIC, building, 1, MaterializeOutcome.TIMEOUT, "timeout");

        assertThat(dueFor(5L)).isEmpty();
        assertThat(seq(5L)).as("the newer request keeps its token").isEqualTo(asked);
    }

    /** Another definition may be light, and what an apply or a purge asks is not a run's. */
    @ParameterizedTest
    @CsvSource({"run, 2", "apply, 1", "purge, 1"})
    void a_late_timeout_holds_back_nothing_else(String reason, int definitionVersion) {
        request(5L, "run");
        long building = seq(5L);
        request(5L, reason);
        sql("UPDATE core.metric_refresh SET definition_version = " + definitionVersion + " WHERE tenant_id = 5 AND metric = '" + METRIC + "'");

        store.ended(5L, METRIC, building, 1, MaterializeOutcome.TIMEOUT, "timeout");

        assertThat(dueFor(5L)).hasSize(1);
    }

    @Test
    void due_lists_a_request_made_now() {
        request(5L, "run");
        assertThat(dueFor(5L)).singleElement().satisfies(d -> assertThat(d.attempts()).isZero());
    }

    /** A withdrawal's floor is its own token: a later request keeps it, a later withdrawal raises it, nothing lowers it. */
    @Test
    void withdraw_sets_the_floor_to_its_own_token_and_never_lowers_it() throws Exception {
        try (Connection c = connection()) {
            store.withdraw(c, 5L, METRIC, 1, "purge");
        }
        long first = seq(5L);
        assertThat(row(5L, "withdrawn_seq")).isEqualTo(Long.toString(first));
        request(5L, "run");
        assertThat(seq(5L)).isGreaterThan(first);
        assertThat(row(5L, "withdrawn_seq")).as("a request keeps the floor").isEqualTo(Long.toString(first));
        try (Connection c = connection()) {
            store.withdraw(c, 5L, METRIC, 1, "purge");
        }
        assertThat(row(5L, "withdrawn_seq")).isEqualTo(Long.toString(seq(5L)));
        sql("UPDATE core.metric_refresh SET withdrawn_seq = 1000000000000000 WHERE metric = '" + METRIC + "'");
        try (Connection c = connection()) {
            store.withdraw(c, 5L, METRIC, 1, "purge");
        }
        assertThat(row(5L, "withdrawn_seq")).isEqualTo("1000000000000000");
    }

    /** The endpoint purge's JPA transaction: a connection of lumnik_app bound to one tenant writes that tenant's row. */
    @Test
    void a_tenant_bound_connection_requests_and_withdraws_for_its_own_tenant() throws Exception {
        sql("INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, request_seq, "
            + "watermark, computed_at, points, current) VALUES (5, '" + METRIC + "', " + METRIC_ID
            + ", 1, 1, '{}', now(), 1, true)");
        try (Connection c = defaultDs.getConnection()) {
            c.setAutoCommit(false);
            bind(c, 5L);
            store.request(c, 5L, METRIC, 1, "run", null);
            store.request(c, 5L, METRIC, 2, "purge", null); // the conflict-update
            store.withdraw(c, 5L, METRIC, 3, "purge");
            c.commit();
        }
        assertThat(row(5L, "definition_version")).isEqualTo("3");
        assertThat(count("core.metric_refresh")).isEqualTo(1);
        assertThat(Jdbc.queryOne(adminDs, "current", "SELECT count(*) FROM core.metric_generation WHERE metric = ? "
            + "AND current", ps -> ps.setString(1, METRIC), rs -> rs.getLong(1))).contains(0L);
    }

    @Test
    void a_tenant_bound_connection_cannot_request_for_another_tenant() throws Exception {
        try (Connection c = defaultDs.getConnection()) {
            c.setAutoCommit(false);
            bind(c, 5L);
            assertThatThrownBy(() -> store.request(c, 6L, METRIC, 1, "run", null))
                .hasStackTraceContaining("42501");
            c.rollback();
        }
        assertThat(count("core.metric_refresh")).isZero();
    }

    private static void bind(Connection c, long tenant) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
        }
    }

    private List<Due> dueFor(long tenant) {
        return store.due(1000).stream().filter(d -> d.tenant() == tenant && d.metric().equals(METRIC)).toList();
    }

    private void request(long tenant, String reason) {
        try (Connection c = connection()) {
            store.request(c, tenant, METRIC, 1, reason, UUID.randomUUID());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private Connection connection() {
        try {
            return adminDs.getConnection();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private long seq(long tenant) {
        return Long.parseLong(row(tenant, "request_seq"));
    }

    private String row(long tenant, String column) {
        // a list, not queryOne: a null column is a row with a null value, which an Optional cannot hold
        return Jdbc.query(adminDs, "row", "SELECT " + column + "::text FROM core.metric_refresh WHERE tenant_id = ? "
            + "AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, METRIC);
            }, rs -> rs.getString(1)).get(0);
    }

    private double secondsAhead(long tenant) {
        return Jdbc.queryOne(adminDs, "ahead", "SELECT extract(epoch FROM next_attempt_at - now()) "
            + "FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, METRIC);
            }, rs -> rs.getDouble(1)).orElseThrow();
    }

    private List<Long> tenantsWithObligation() {
        return Jdbc.query(adminDs, "tenants", "SELECT tenant_id FROM core.metric_refresh WHERE metric = ? "
            + "ORDER BY tenant_id", ps -> ps.setString(1, METRIC), rs -> rs.getLong(1));
    }

    private long count(String table) {
        String where = table.endsWith("point")
            ? "generation_id IN (SELECT id FROM core.metric_generation WHERE metric = ?)" : "metric = ?";
        return Jdbc.queryOne(adminDs, "count", "SELECT count(*) FROM " + table + " WHERE " + where,
            ps -> ps.setString(1, METRIC), rs -> rs.getLong(1)).orElseThrow();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
