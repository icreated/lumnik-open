package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.mapping.writer.RunMutations;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.connector.runtime.RunReaper;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.Availability.State;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

/**
 * #2156: the sweep reconciles what the events missed, and the drain serves what is due. RlsEnforcedProfile, an
 * existing profile, as the materializer's own IT: the build runs on the real {@code lumnik_app} pool. The scheduled
 * triggers are off in {@code %test}; the tests call {@code sweep()}, {@code drain()} and {@code tick()} themselves.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricSweepIT {

    private static final String TABLE = "t_metric2156_sweep";
    private static final String ENTITY = "AcmeSweep2156";
    private static final String ENTITY_VIEW = "v_acmesweep2156";
    private static final String METRIC = "metric2156_sweep";
    private static final String SHARED = "metric2156_sweep_shared";
    /** A materialised metric over {@code OUTER_ENTITY}, an Entity that reads {@code ENTITY}'s view. */
    private static final String OUTER = "metric2156_sweep_outer";
    private static final String OUTER_ENTITY = "AcmeSweepOuter2156";
    private static final long NEW_TENANT = 91571L;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000021560011");
    /** A second writer of the source table (#2168). */
    private static final UUID OTHER_CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000021680012");
    /** When the runs of the #2168 tests end, in order. */
    private static final Instant T1 = Instant.parse("2026-11-01T10:00:00Z");
    private static final Instant T2 = Instant.parse("2026-11-02T10:00:00Z");
    private static final Instant T3 = Instant.parse("2026-11-03T10:00:00Z");

    @Inject MetricMaterializeScheduler scheduler;
    @Inject MetricViewCompiler compiler;
    @InjectSpy MetricMaterializer materializer;
    @Inject EntityViewCompiler entities;
    @Inject MetricReader reader;
    @Inject RunReaper reaper;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void anEntityOverATable() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "order_no", "segment", "amount numeric");
        RegisteredTables.register(adminDs, 2L, TABLE);
        String yaml = """
            kind: Entity
            name: AcmeSweep2156
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2156_sweep
                map: { order_no: order_no, segment: segment, amount: amount }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    @AfterEach
    void clean() {
        scheduler.hookForTest(null);
        for (String metric : List.of(METRIC, SHARED, OUTER)) {
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(metric));
            sql("DELETE FROM core.metric_manifest WHERE name = '" + metric + "'"); // cascades
            sql("DELETE FROM core.metric_definition WHERE name = '" + metric + "'");
        }
        sql("DELETE FROM identity.tenant WHERE id = " + NEW_TENANT);
        sql("DROP VIEW IF EXISTS connector.v_" + OUTER_ENTITY.toLowerCase());
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + OUTER_ENTITY.toLowerCase() + "'");
        sql("DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
        // cascades to runs
        sql("DELETE FROM connector.connector WHERE id IN ('" + CONNECTOR + "', '" + OTHER_CONNECTOR + "')");
    }

    @Test
    void a_lost_run_event_is_caught_by_the_next_sweep() throws Exception {
        applied(METRIC, 1L);
        scheduler.tick();
        assertThat(obligation(METRIC, 1L)).as("served and gone").isNull();
        assertThat(generations(METRIC, 1L)).isEqualTo(1);

        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).as("nothing changed: nothing asked").isNull();

        aRunLandsAndItsEventIsLost();

        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).isEqualTo("sweep");
        scheduler.tick();
        assertThat(obligation(METRIC, 1L)).isNull();
        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).as("the new generation carries the watermark").isNull();
    }

    /**
     * #2172: an obligation committed between the sweep's judge and its write is newer than the sweep's decision, and
     * keeps its whole row: token, version, cause, run and schedule.
     */
    @Test
    void an_obligation_arriving_after_the_sweeps_judge_keeps_its_row() throws Exception {
        builtOverAMutatingRun();
        mutates(run(CONNECTOR, "Completed", T2)); // the sweep's judge answers OWED
        UUID resolutionRun = UUID.randomUUID();
        AtomicLong arrived = new AtomicLong();
        scheduler.hookForTest(c -> arrived.set(Jdbc.queryOne(adminDs, "MetricSweepIT.arrives", "INSERT INTO "
            + "core.metric_refresh (tenant_id, metric, request_seq, definition_version, reason, triggering_run_id, "
            + "requested_at, next_attempt_at) VALUES (1, ?, nextval('core.metric_request_seq'), 1, 'resolution', ?, "
            + "now(), now() + interval '1 hour') RETURNING request_seq", ps -> {
                ps.setString(1, METRIC);
                ps.setObject(2, resolutionRun);
            }, rs -> rs.getLong(1)).orElseThrow()));

        scheduler.sweep();

        assertThat(arrived.get()).as("the hook ran between the judge and the write").isPositive();
        assertThat(Jdbc.queryOne(adminDs, "MetricSweepIT.row", "SELECT request_seq || ' ' || definition_version || ' ' "
            + "|| reason || ' ' || coalesce(triggering_run_id::text, 'null') || ' ' || (next_attempt_at > now() + interval '50 minutes') "
            + "FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> rs.getString(1))).contains(arrived.get() + " 1 resolution " + resolutionRun + " true");
    }

    /** An Entity over another's view: its metric's watermark maps the inner's base table, and a lost run is caught. */
    @Test
    void a_lost_run_event_on_the_inner_entitys_table_is_caught_for_a_metric_over_the_outer_one() throws Exception {
        String entity = """
            kind: Entity
            name: AcmeSweepOuter2156
            scopes: [desk]
            match: [order_no]
            sources:
              - table: v_acmesweep2156
                map: { order_no: order_no, segment: segment }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(entity), entity, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        String yaml = metric(OUTER).replace("entity: " + ENTITY, "entity: " + OUTER_ENTITY);
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
        scheduler.tick();
        assertThat(obligation(OUTER, 1L)).as("served and gone").isNull();
        assertThat(watermark(OUTER, 1L)).isEqualTo("{\"connector." + TABLE + "\": null}");

        aRunLandsAndItsEventIsLost();

        scheduler.sweep();
        assertThat(obligation(OUTER, 1L)).isEqualTo("sweep");
        scheduler.tick();
        assertThat(watermark(OUTER, 1L)).startsWith("{\"connector." + TABLE + "\": {\"run\": ");
        scheduler.sweep();
        assertThat(obligation(OUTER, 1L)).as("the new generation carries the watermark").isNull();
    }

    @Test
    void a_tenant_created_after_a_shared_apply_gets_its_generation() {
        applied(SHARED, DeploymentTenancy.HUBADMIN_TENANT);
        sql("INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (" + NEW_TENANT
            + ", 't2156sweep', 'Sweep', now(), now())");
        assertThat(obligation(SHARED, NEW_TENANT)).isNull();

        scheduler.sweep();
        assertThat(obligation(SHARED, NEW_TENANT)).isEqualTo("sweep");
        scheduler.tick();
        assertThat(generations(SHARED, NEW_TENANT)).isEqualTo(1);
    }

    @Test
    void a_tenant_with_no_connector_gets_an_empty_generation() {
        applied(METRIC, 1L);
        sql("DELETE FROM core.metric_refresh WHERE metric = '" + METRIC + "'"); // the apply's own was lost
        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).isEqualTo("sweep");

        scheduler.tick();
        assertThat(Jdbc.queryOne(adminDs, "MetricSweepIT.empty", "SELECT points || ' ' || coalesce(as_of::text, '-') "
            + "FROM core.metric_generation WHERE tenant_id = 1 AND metric = ? AND current",
            ps -> ps.setString(1, METRIC), rs -> rs.getString(1))).contains("0 -");
    }

    /** #2869: a deactivated tenant is paused, its results are there when it comes back. */
    @Test
    void a_paused_tenant_keeps_its_rows_through_the_sweep() {
        sql("INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (" + NEW_TENANT
            + ", 't2156sweep', 'Sweep', now(), now())");
        applied(SHARED, DeploymentTenancy.HUBADMIN_TENANT);
        scheduler.tick();
        assertThat(generations(SHARED, NEW_TENANT)).isEqualTo(1);
        assertThat(generations(SHARED, 1L)).isEqualTo(1);
        sql("DELETE FROM core.metric_refresh WHERE metric = '" + SHARED + "'");
        sql("INSERT INTO core.metric_refresh (tenant_id, metric, request_seq, definition_version, reason, "
            + "requested_at, next_attempt_at) VALUES (" + NEW_TENANT + ", '" + SHARED + "', "
            + "nextval('core.metric_request_seq'), 1, 'run', now(), now() + interval '1 hour')");
        sql("UPDATE identity.tenant SET archived_at = now() WHERE id = " + NEW_TENANT);

        scheduler.sweep();
        assertThat(generations(SHARED, NEW_TENANT)).isEqualTo(1);
        assertThat(obligation(SHARED, NEW_TENANT)).isNotNull();
        assertThat(generations(SHARED, 1L)).as("a live tenant keeps its own").isEqualTo(1);
    }

    @Test
    void two_sweeps_at_once_write_one_obligation() {
        sql("INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (" + NEW_TENANT
            + ", 't2156sweep', 'Sweep', now(), now())");
        applied(SHARED, DeploymentTenancy.HUBADMIN_TENANT);
        sql("DELETE FROM core.metric_refresh WHERE metric = '" + SHARED + "'");

        CompletableFuture<Void> a = CompletableFuture.runAsync(scheduler::sweep, TestThreads.OWN);
        CompletableFuture<Void> b = CompletableFuture.runAsync(scheduler::sweep, TestThreads.OWN);
        a.join();
        b.join();

        assertThat(Jdbc.queryOne(adminDs, "MetricSweepIT.rows", "SELECT count(*) = count(DISTINCT tenant_id) "
            + "FROM core.metric_refresh WHERE metric = ?", ps -> ps.setString(1, SHARED), rs -> rs.getBoolean(1)))
            .contains(true);
        assertThat(obligation(SHARED, 1L)).isEqualTo("sweep");
        assertThat(obligation(SHARED, NEW_TENANT)).isEqualTo("sweep");
    }

    @Test
    void one_failing_obligation_never_stops_the_batch() {
        sql("INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (" + NEW_TENANT
            + ", 't2156sweep', 'Sweep', now(), now())");
        applied(SHARED, DeploymentTenancy.HUBADMIN_TENANT);
        doThrow(new IllegalStateException("boom")).when(materializer)
            .materialize(argThat(d -> d != null && d.tenant() == 1L && SHARED.equals(d.metric())));

        scheduler.drain();

        assertThat(generations(SHARED, NEW_TENANT)).as("the next obligation was served").isEqualTo(1);
        assertThat(obligation(SHARED, 1L)).as("the failed one stays due").isEqualTo("apply");
    }

    /** #2869: the batch is read once; a tenant paused while another's metric is built keeps its obligation. */
    @Test
    void a_tenant_paused_during_the_batch_waits_for_its_return() {
        TenantPause.pause(adminDs, NEW_TENANT);
        TenantPause.resume(adminDs, NEW_TENANT);
        applied(SHARED, DeploymentTenancy.HUBADMIN_TENANT);
        doAnswer(build -> {
            TenantPause.pause(adminDs, NEW_TENANT);
            return build.callRealMethod();
        }).when(materializer).materialize(argThat(d -> d != null && d.tenant() == 1L && SHARED.equals(d.metric())));

        scheduler.drain();

        assertThat(generations(SHARED, 1L)).isEqualTo(1);
        assertThat(generations(SHARED, NEW_TENANT)).as("not built in the pause").isZero();
        assertThat(obligation(SHARED, NEW_TENANT)).isEqualTo("apply");
        TenantPause.resume(adminDs, NEW_TENANT);
        scheduler.drain();
        assertThat(generations(SHARED, NEW_TENANT)).isEqualTo(1);
    }

    // --- a run that changed nothing moves the date, a mutation owes a build (#2168) ---

    @Test
    void after_an_unchanged_run_the_sweep_writes_no_obligation() throws Exception {
        builtOverAMutatingRun();
        Generation built = generation();
        run(CONNECTOR, "Completed", T2);

        scheduler.sweep();

        assertThat(obligation(METRIC, 1L)).isNull();
        assertThat(generation()).isEqualTo(new Generation(built.id(), built.points(), built.computedAt(), T2));
        assertThat(state()).isEqualTo(State.CURRENT + " " + T2);
        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).as("the advanced generation is the live one").isNull();
    }

    @Test
    void a_failed_run_whose_chunks_committed_is_owed_by_the_sweep() throws Exception {
        builtOverAMutatingRun();
        UUID failed = run(CONNECTOR, "Running", null);
        mutates(failed);
        end(failed, "Failed", T2);

        scheduler.sweep();

        assertThat(obligation(METRIC, 1L)).isEqualTo("sweep");
    }

    @Test
    void a_reaped_run_whose_chunks_committed_is_owed_by_the_sweep() throws Exception {
        builtOverAMutatingRun();
        UUID killed = run(CONNECTOR, "Running", null);
        mutates(killed);
        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).as("a Running run's chunks owe nothing until it ends").isNull();

        reaper.reapAndReport();
        assertThat(Jdbc.queryOne(adminDs, "MetricSweepIT.status", "SELECT status FROM connector.connector_run "
            + "WHERE id = ?", ps -> ps.setObject(1, killed), rs -> rs.getString(1))).contains("Failed");
        scheduler.sweep();

        assertThat(obligation(METRIC, 1L)).isEqualTo("sweep");
    }

    /**
     * A is Running with committed chunks; B, a no-change run of a second writer, ends: nothing is owed, and the date
     * stays the oldest stream's (A's writer, at T1, #2343); A ends: the build is owed.
     */
    @Test
    void the_ab_interleaving() throws Exception {
        builtOverAMutatingRun();
        writer(OTHER_CONNECTOR);
        UUID a = run(CONNECTOR, "Running", null);
        mutates(a);
        UUID b = run(OTHER_CONNECTOR, "Completed", T2);

        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).isNull();
        assertThat(watermark(METRIC, 1L)).as("advanced over B").contains(b.toString());
        assertThat(state()).isEqualTo(State.CURRENT + " " + T1);

        end(a, "Completed", T3);
        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).isEqualTo("sweep");
        assertThat(state()).isEqualTo(State.REFRESHING + " " + T1);
    }

    /** A generation from before the ledger never equals a live digest: one build, then the dates move alone. */
    @Test
    void a_generation_without_mutations_rebuilds_once_then_advances() throws Exception {
        builtOverAMutatingRun();
        sql("UPDATE core.metric_generation SET mutations = NULL WHERE tenant_id = 1 AND metric = '" + METRIC + "'");

        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).isEqualTo("sweep");
        scheduler.tick(); // the build, then a sweep that owes nothing
        assertThat(obligation(METRIC, 1L)).isNull();
        Generation rebuilt = generation();
        run(CONNECTOR, "Completed", T2);

        scheduler.sweep();
        assertThat(obligation(METRIC, 1L)).isNull();
        assertThat(generation()).isEqualTo(new Generation(rebuilt.id(), rebuilt.points(), rebuilt.computedAt(), T2));
    }

    /** A {@link MetricFreshness.Live} read before a later advance (the sweep's memo, a slower hook) moves nothing. */
    @Test
    void a_stale_live_never_moves_the_date_backwards() throws Exception {
        builtOverAMutatingRun();
        run(CONNECTOR, "Completed", T2);
        MetricFreshness.Live stale = live();
        run(CONNECTOR, "Completed", T3);
        scheduler.sweep();
        assertThat(generation().asOf()).isEqualTo(T3);

        assertThat(judge(stale)).isEqualTo(MetricFreshness.Verdict.NOTHING);

        assertThat(generation().asOf()).isEqualTo(T3);
        assertThat(obligation(METRIC, 1L)).isNull();
    }

    /**
     * A second writer whose newest run attests older than the generation's date (#2343: the date is the oldest
     * stream's): the live date falls behind the generation's; it keeps the later one, owes nothing.
     */
    @Test
    void a_live_date_older_than_the_generations_moves_nothing() throws Exception {
        builtOverAMutatingRun();
        run(CONNECTOR, "Completed", T2);
        scheduler.sweep();
        assertThat(generation().asOf()).isEqualTo(T2);
        writer(OTHER_CONNECTOR);
        run(OTHER_CONNECTOR, "Completed", T3, T1);

        assertThat(judge(live())).isEqualTo(MetricFreshness.Verdict.NOTHING);
        scheduler.sweep();

        assertThat(generation().asOf()).isEqualTo(T2);
        assertThat(obligation(METRIC, 1L)).isNull();
    }

    // --- helpers ---

    /** What tenant 1's metric reads now, as the sweep's read phase reads it. */
    private MetricFreshness.Live live() throws SQLException {
        try (Connection c = adminDs.getConnection()) {
            return MetricFreshness.live(c, 1L, ENTITY).orElseThrow();
        }
    }

    /** {@link MetricFreshness#judge} of tenant 1's metric over {@code live}, in a transaction of its own. */
    private MetricFreshness.Verdict judge(MetricFreshness.Live live) {
        int version = Jdbc.queryOne(adminDs, "MetricSweepIT.version", "SELECT definition_version FROM "
            + "core.metric_manifest WHERE name = ?", ps -> ps.setString(1, METRIC), rs -> rs.getInt(1)).orElseThrow();
        return Jdbc.transaction(adminDs, "MetricSweepIT.judge", c -> {
            return MetricFreshness.judge(c, 1L, METRIC, version, live);
        });
    }

    /** A current generation, as the #2168 tests compare it. */
    private record Generation(long id, int points, Instant computedAt, Instant asOf) {}

    private Generation generation() {
        return Jdbc.queryOne(adminDs, "MetricSweepIT.generation", "SELECT id, points, computed_at, as_of FROM "
            + "core.metric_generation WHERE tenant_id = 1 AND metric = ? AND current", ps -> ps.setString(1, METRIC),
            rs -> new Generation(rs.getLong(1), rs.getInt(2), Jdbc.instant(rs, 3), Jdbc.instant(rs, 4))).orElseThrow();
    }

    /** {@code "<state> <dataAsOf>"} of tenant 1's metric, as a read answers it. */
    private String state() {
        Availability a = reader.read(1L, METRIC, 100).materialized().orElseThrow();
        return a.state() + " " + a.asOf();
    }

    /** Tenant 1's metric, built over a run of its connector that changed the source table; nothing owed after. */
    private void builtOverAMutatingRun() throws SQLException {
        applied(METRIC, 1L);
        writer(CONNECTOR);
        mutates(run(CONNECTOR, "Completed", T1));
        scheduler.tick();
        assertThat(obligation(METRIC, 1L)).isNull();
        assertThat(generation().asOf()).isEqualTo(T1);
    }

    private static String metric(String name) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Orders
              source:
                entity: AcmeSweep2156
              materialize: true
              by: [segment]
              measures:
                n: { count: rows }
            """.formatted(name);
    }

    private void applied(String name, long tenant) {
        String yaml = metric(name);
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, tenant))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** A run of tenant 1 changed the source table, and its event was lost: no obligation was written. */
    private void aRunLandsAndItsEventIsLost() throws SQLException {
        writer(CONNECTOR);
        mutates(run(CONNECTOR, "Completed", Instant.now()));
    }

    /** A connector of tenant 1 that queries its source, registered as a writer of the source table. */
    private void writer(UUID connector) {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + connector + "', 1, 'c2156_sweep_" + connector.toString().substring(32)
            + "', 'jdbc-generic', '{}'::jsonb, true, ARRAY['desk'], 'Incremental', "
            + "'{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (1, 'w2156s:" + connector + "', 'connector', '" + TABLE + "', '{}', '"
            + connector + "')");
    }

    /**
     * A run of {@code connector} started at {@code at} and ended a minute later; a completed one attests its start, as
     * a queried source does. {@code at} null for one still running, started now.
     */
    private UUID run(UUID connector, String status, Instant at) {
        return run(connector, status, at, "Completed".equals(status) ? at : null);
    }

    /** {@link #run(UUID, String, Instant)}, attesting {@code attested} (null: nothing). */
    private UUID run(UUID connector, String status, Instant at, Instant attested) {
        return Jdbc.queryOne(adminDs, "MetricSweepIT.run", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, status, sync_mode, triggered_by, started_at, ended_at, source_coverage_at) VALUES (1, ?, ?, "
            + "'Incremental', 'test', coalesce(?, now()), ?, ?) RETURNING id", ps -> {
                ps.setObject(1, connector);
                ps.setString(2, status);
                ps.setTimestamp(3, at == null ? null : Timestamp.from(at));
                ps.setTimestamp(4, at == null ? null : Timestamp.from(at.plusSeconds(60)));
                ps.setTimestamp(5, attested == null ? null : Timestamp.from(attested));
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private void end(UUID run, String status, Instant endedAt) {
        Jdbc.update(adminDs, "MetricSweepIT.end", "UPDATE connector.connector_run SET status = ?, ended_at = ? "
            + "WHERE id = ?", ps -> {
                ps.setString(1, status);
                ps.setTimestamp(2, Timestamp.from(endedAt));
                ps.setObject(3, run);
            });
    }

    /** The run changed a row of the source table, as a write records it. */
    private void mutates(UUID run) throws SQLException {
        try (Connection c = adminDs.getConnection()) {
            RunMutations.record(c, 1L, run, "connector", TABLE, 1, 0);
        }
    }

    /** The current generation's watermark, as stored. */
    private String watermark(String metric, long tenant) {
        return Jdbc.queryOne(adminDs, "MetricSweepIT.watermark", "SELECT watermark::text FROM core.metric_generation "
            + "WHERE tenant_id = ? AND metric = ? AND current", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> rs.getString(1)).orElseThrow();
    }

    /** The pending obligation's reason, or null. */
    private String obligation(String metric, long tenant) {
        return Jdbc.queryOne(adminDs, "MetricSweepIT.obligation", "SELECT reason FROM core.metric_refresh "
            + "WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> rs.getString(1)).orElse(null);
    }

    private long generations(String metric, long tenant) {
        return Jdbc.queryOne(adminDs, "MetricSweepIT.generations", "SELECT count(*) FROM core.metric_generation "
            + "WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
