package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.mapping.writer.RunMutations;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricMaterializer.Stage;
import io.lumnik.hub.metric.MetricMutations.Digest;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/**
 * #2168: the mutations digest, per table how many ended runs mutated it, and the build that stores it. RlsEnforcedProfile,
 * {@code MetricMaterializerIT}'s: the build runs on the {@code default} pool as the real {@code lumnik_app} under RLS,
 * and the digest is read there as the build reads it.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricMutationsIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String A = "t_mut2168_a";
    private static final String B = "t_mut2168_b";
    private static final String TABLE = "t_mut2168_work";
    private static final String ENTITY = "MutWork2168";
    private static final String ENTITY_VIEW = "v_mutwork2168";
    private static final String METRIC = "metric2168_work";
    private static final UUID MINE = UUID.fromString("00000000-0000-0000-0000-000021680101");
    private static final UUID FOREIGN = UUID.fromString("00000000-0000-0000-0000-000021680102");

    @Inject MetricMaterializer materializer;
    @Inject MetricViewCompiler compiler;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject AgroalDataSource defaultDs;

    @BeforeEach
    void aConnectorPerTenant() {
        clean();
        connector(MINE, 1L);
        connector(FOREIGN, 2L);
    }

    @AfterEach
    void clean() {
        materializer.hookForTest(Stage.BUILD, null);
        sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(METRIC));
        sql("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'"); // cascades
        sql("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        sql("DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
        sql("DELETE FROM connector.connector WHERE id IN ('" + MINE + "', '" + FOREIGN + "')"); // cascades to runs, rows
    }

    @Test
    void a_running_runs_rows_are_not_counted_until_it_ends() throws Exception {
        mutates(run(MINE, 1L, "Completed", "2026-11-01T10:00:00Z"), 1L, A);
        UUID running = run(MINE, 1L, "Running", null);
        mutates(running, 1L, A);
        mutates(running, 1L, B);

        assertThat(digest(1L, A, B).counts()).containsExactly(entry("connector." + A, 1L), entry("connector." + B, 0L));

        end(running, "Completed", "2026-11-02T10:00:00Z");
        assertThat(digest(1L, A, B).counts()).containsExactly(entry("connector." + A, 2L), entry("connector." + B, 1L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Completed", "Partial", "Failed", "Cancelled"})
    void each_ended_status_counts(String status) throws Exception {
        mutates(run(MINE, 1L, status, "2026-11-01T10:00:00Z"), 1L, A);

        assertThat(digest(1L, A).counts()).containsExactly(entry("connector." + A, 1L));
    }

    @Test
    void a_table_without_mutations_counts_zero() throws Exception {
        UUID run = run(MINE, 1L, "Completed", "2026-11-01T10:00:00Z");
        mutates(run, 1L, A);

        Digest d = digest(1L, B, A);

        assertThat(d.counts()).containsExactly(entry("connector." + A, 1L), entry("connector." + B, 0L));
        assertThat(d.json()).isEqualTo("{\"connector." + A + "\":1,\"connector." + B + "\":0}");
    }

    /** No ordering to get wrong: a run that ends after the read counts whatever its {@code ended_at}. */
    @Test
    void a_run_that_ends_after_the_build_with_an_older_end_is_still_counted() throws Exception {
        mutates(run(MINE, 1L, "Completed", "2026-11-05T10:00:00Z"), 1L, A);
        UUID x = run(MINE, 1L, "Running", null);
        mutates(x, 1L, A);
        Digest d1 = digest(1L, A);

        end(x, "Completed", "2026-11-01T10:00:00Z");

        assertThat(digest(1L, A)).isNotEqualTo(d1);
        assertThat(digest(1L, A).counts()).containsExactly(entry("connector." + A, 2L));
    }

    @Test
    void a_deleted_connectors_mutations_still_count() throws Exception {
        mutates(run(MINE, 1L, "Completed", "2026-11-01T10:00:00Z"), 1L, A);
        sql("UPDATE connector.connector SET deleted_at = now() WHERE id = '" + MINE + "'");

        assertThat(digest(1L, A).counts()).containsExactly(entry("connector." + A, 1L));
    }

    /** Read on the admin pool, which bypasses RLS: the tenant is the SQL's own filter, the Running runs' too. */
    @Test
    void another_tenants_rows_are_not_counted() throws Exception {
        mutates(run(MINE, 1L, "Completed", "2026-11-01T10:00:00Z"), 1L, A);
        mutates(run(FOREIGN, 2L, "Completed", "2026-11-01T10:00:00Z"), 2L, A);
        mutates(run(FOREIGN, 2L, "Running", null), 2L, A);

        Digest d = Jdbc.transaction(adminDs, "MetricMutationsIT.admin", c -> {
            return MetricMutations.read(c, 1L, List.of("connector." + A), Collections.emptySortedMap());
        });

        assertThat(d.counts()).containsExactly(entry("connector." + A, 1L));
    }

    /**
     * The stored digest is the build's snapshot's: an ended mutating run committed once the snapshot is taken is not in
     * it. Read back, it compares equal to the digest's own tree.
     */
    @Test
    void the_build_stores_the_digest_of_its_snapshot() throws Exception {
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "order_no", "segment", "amount numeric");
        RegisteredTables.register(adminDs, 2L, TABLE);
        applyEntity();
        mutates(run(MINE, 1L, "Completed", "2026-11-01T10:00:00Z"), 1L, TABLE);
        applyMetric();
        Digest before = digest(1L, TABLE);
        AtomicReference<Digest> after = new AtomicReference<>();
        materializer.hookForTest(Stage.BUILD, c -> {
            // committed on another connection once the build's snapshot is taken
            mutates(run(MINE, 1L, "Completed", "2026-11-02T10:00:00Z"), 1L, TABLE);
            after.set(digest(1L, TABLE));
        });

        assertThat(materializer.materialize(due())).isEqualTo(PUBLISHED);

        assertThat(after.get()).isNotEqualTo(before);
        assertThat(JSON.readTree(storedMutations())).isEqualTo(JSON.readTree(before.json()));
    }

    // --- helpers ---

    /** The digest of {@code tables} as the build reads it: {@code lumnik_app} on the default pool, bound to the tenant. */
    private Digest digest(long tenant, String... tables) {
        List<String> qualified = Arrays.stream(tables).map(t -> "connector." + t).toList();
        return Jdbc.transaction(defaultDs, "MetricMutationsIT.digest", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            return MetricMutations.read(c, tenant, qualified, Collections.emptySortedMap());
        });
    }

    private void mutates(UUID run, long tenant, String table) throws SQLException {
        try (Connection c = adminDs.getConnection()) {
            RunMutations.record(c, tenant, run, "connector", table, 1, 0);
        }
    }

    private void connector(UUID id, long tenant) {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + id + "', " + tenant + ", 'c2168_" + id.toString().substring(32) + "', 'csv-file', '{}'::jsonb, "
            + "true, ARRAY['desk'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
    }

    /** A run of {@code status}; {@code endedAt} null for one still running. */
    private UUID run(UUID connector, long tenant, String status, String endedAt) {
        return Jdbc.queryOne(adminDs, "MetricMutationsIT.run", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, status, sync_mode, triggered_by, started_at, ended_at) VALUES (?, ?, ?, 'Incremental', "
            + "'test', now(), ?::timestamptz) RETURNING id", ps -> {
                ps.setLong(1, tenant);
                ps.setObject(2, connector);
                ps.setString(3, status);
                ps.setString(4, endedAt);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private void end(UUID run, String status, String endedAt) {
        Jdbc.update(adminDs, "MetricMutationsIT.end", "UPDATE connector.connector_run SET status = ?, "
            + "ended_at = ?::timestamptz WHERE id = ?", ps -> {
                ps.setString(1, status);
                ps.setString(2, endedAt);
                ps.setObject(3, run);
            });
    }

    private void applyEntity() {
        String yaml = """
            kind: Entity
            name: MutWork2168
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_mut2168_work
                map: { order_no: order_no, segment: segment, amount: amount }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    private void applyMetric() {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: metric2168_work
            spec:
              scope: desk
              title: Work
              source:
                entity: MutWork2168
              materialize: true
              by: [segment]
              measures:
                n: { count: rows }
            """;
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    private Due due() {
        return Jdbc.queryOne(adminDs, "MetricMutationsIT.due", "SELECT tenant_id, metric, request_seq, "
            + "definition_version, attempts FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?",
            ps -> ps.setString(1, METRIC),
            rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    /** The current generation's {@code mutations}, as the database normalised it. */
    private String storedMutations() {
        return Jdbc.queryOne(adminDs, "MetricMutationsIT.stored", "SELECT mutations::text FROM core.metric_generation "
            + "WHERE tenant_id = 1 AND metric = ? AND current", ps -> ps.setString(1, METRIC),
            rs -> rs.getString(1)).orElseThrow();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
