package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.mapping.writer.RunMutations;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricMaterializer.Stage;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.metric.MetricWatermark.Landed;
import io.lumnik.hub.metric.MetricWatermark.Watermark;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static io.lumnik.hub.metric.MaterializeOutcome.DDL_PREEMPTED;
import static io.lumnik.hub.metric.MaterializeOutcome.ERROR;
import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static io.lumnik.hub.metric.MaterializeOutcome.SUPERSEDED;
import static io.lumnik.hub.metric.MaterializeOutcome.TIMEOUT;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * #2156: one build is one snapshot, published by compare-and-set. RlsEnforcedProfile, an existing profile: the build
 * and the publish run on the {@code default} pool, which only there connects as the real {@code lumnik_app} under RLS,
 * and the published view is read as the chat reads it, the real {@code lumnik_readonly} bound to a tenant.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricMaterializerIT {

    private static final String TABLE = "t_metric2156_work";
    private static final String OTHER_TABLE = "t_metric2156_work_b";
    private static final String ENTITY = "AcmeWork2156";
    private static final String ENTITY_VIEW = "v_acmework2156";
    private static final String METRIC = "metric2156_work";
    private static final String SHARED = "metric2156_shared";
    /** {@code lumnik.metric.materialize.max-points}'s default, which {@code %test} keeps. */
    private static final int DEFAULT_MAX_POINTS = 1_000_000;
    private static final List<UUID> CONNECTORS = List.of(UUID.fromString("00000000-0000-0000-0000-000021560001"),
        UUID.fromString("00000000-0000-0000-0000-000021560002"), UUID.fromString("00000000-0000-0000-0000-000021560003"),
        UUID.fromString("00000000-0000-0000-0000-000021560004"));

    @Inject MetricMaterializer materializer;
    @Inject MetricReader reader;
    @Inject MetricViewCompiler compiler;
    @InjectSpy MetricRefreshStore refreshes;
    @Inject EntityViewCompiler entities;
    @Inject MeterRegistry registry;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject AgroalDataSource defaultDs;

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        // qty: an integer column a reshape may widen
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "order_no", "segment", "amount numeric",
            "qty bigint");
        RegisteredTables.register(adminDs, 2L, TABLE);
        String yaml = """
            kind: Entity
            name: AcmeWork2156
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2156_work
                map: { order_no: order_no, segment: segment, amount: amount, qty: qty }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    @AfterEach
    void clean() {
        materializer.hookForTest(Stage.WATCHED, null);
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
        materializer.hookForTest(Stage.BUILD, null);
        ClientProxy.unwrap(materializer).maxPoints = DEFAULT_MAX_POINTS;
        materializer.hookForTest(Stage.PUBLISH, null);
        for (String metric : List.of(METRIC, SHARED)) {
            sql("DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:" + metric + "'");
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(metric));
            sql("DELETE FROM core.metric_manifest WHERE name = '" + metric + "'"); // cascades
            sql("DELETE FROM core.metric_definition WHERE name = '" + metric + "'");
        }
        sql("DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        for (String t : List.of(TABLE, OTHER_TABLE)) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
        }
        sql("DELETE FROM connector.connector WHERE id IN (" + String.join(", ",
            CONNECTORS.stream().map(id -> "'" + id + "'").toList()) + ")"); // cascades to runs
    }

    @Test
    void build_then_publish_makes_the_view_read_the_new_generation() {
        rows(1, "('A', 'retail', 10)", "('B', 'retail', 20)", "('C', 'pro', 5)");
        applied(METRIC, 1L);
        assertThat(read(1L)).as("nothing published yet").isEmpty();
        double published = registry.counter("lumnik_metric_materialize_total", "outcome", "published").count();

        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        assertThat(read(1L)).containsExactly(List.of("pro", "1", "5"), List.of("retail", "2", "30"));
        assertThat(obligation(1L)).as("the obligation it answered is done").isNull();
        assertThat(registry.counter("lumnik_metric_materialize_total", "outcome", "published").count())
            .isEqualTo(published + 1);
        Generation first = current(1L);
        assertThat(first.points()).isEqualTo(2);
        assertThat(first.version()).isEqualTo(1);

        rows(1, "('D', 'retail', 1)");
        request(1L);
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        assertThat(read(1L)).containsExactly(List.of("pro", "1", "5"), List.of("retail", "3", "31"));
        assertThat(generations(1L)).as("the old generation is deleted").singleElement()
            .satisfies(g -> assertThat(g.id()).isNotEqualTo(first.id()));
        assertThat(pointRows(1L)).isEqualTo(2);
        assertThat(published(1L)).as("one metric.published per publication").extracting(e -> e.get("dedup_key"))
            .containsExactly("metric-published:1:" + first.id(), "metric-published:1:" + current(1L).id());
    }

    @Test
    void an_empty_tenant_gets_an_empty_current_generation() {
        applied(METRIC, 1L);
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        Generation g = current(1L);
        assertThat(g.points()).isZero();
        assertThat(g.asOf()).as("no source landed").isNull();
        assertThat(g.watermark()).isEqualTo("{\"connector.t_metric2156_work\": null}");
        assertThat(read(1L)).isEmpty();
    }

    @Test
    void an_event_during_the_build_publishes_then_runs_again() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due first = due(1L);
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, c -> request(1L));

        assertThat(materializer.materialize(first)).isEqualTo(PUBLISHED);
        assertThat(current(1L).requestSeq()).isEqualTo(first.requestSeq());
        Due again = due(1L);
        assertThat(again.requestSeq()).as("the event's own, newer token stays due").isGreaterThan(first.requestSeq());

        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
        assertThat(materializer.materialize(again)).isEqualTo(PUBLISHED);
        assertThat(current(1L).requestSeq()).isEqualTo(again.requestSeq());
        assertThat(obligation(1L)).isNull();
    }

    @Test
    void a_second_build_of_the_same_token_ends_superseded() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due due = due(1L);
        assertThat(materializer.materialize(due)).isEqualTo(PUBLISHED);
        Generation published = current(1L);
        double superseded = registry.counter("lumnik_metric_materialize_total", "outcome", "superseded").count();

        assertThat(materializer.materialize(due)).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).as("the refused build left no generation").containsExactly(published);
        assertThat(registry.counter("lumnik_metric_materialize_total", "outcome", "superseded").count())
            .isEqualTo(superseded + 1);
    }

    @Test
    void a_late_build_never_replaces_a_newer_generation() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due late = due(1L);
        AtomicReference<MaterializeOutcome> newer = new AtomicReference<>();
        AtomicReference<Due> newerDue = new AtomicReference<>();
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, c -> {
            // a newer event, and another worker that builds and publishes it while this one waits to publish
            materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
            rows(1, "('B', 'retail', 20)");
            request(1L);
            newerDue.set(due(1L));
            newer.set(materializer.materialize(newerDue.get()));
        });

        assertThat(materializer.materialize(late)).isEqualTo(SUPERSEDED);
        assertThat(newer.get()).isEqualTo(PUBLISHED);
        assertThat(generations(1L)).singleElement()
            .satisfies(g -> assertThat(g.requestSeq()).isEqualTo(newerDue.get().requestSeq()));
        assertThat(read(1L)).containsExactly(List.of("retail", "2", "30"));
        assertThat(published(1L)).as("the superseded build writes no event").extracting(e -> e.get("dedup_key"))
            .containsExactly("metric-published:1:" + current(1L).id());
    }

    /** Another worker's build holds the lock: nothing is done, and the obligation is neither ended nor backed off. */
    @Test
    void a_build_another_worker_holds_is_skipped() throws Exception {
        applied(METRIC, 1L);
        String before = Jdbc.queryOne(adminDs, "MetricMaterializerIT.next", "SELECT next_attempt_at::text FROM "
            + "core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> rs.getString(1)).orElseThrow();
        try (Connection other = adminDs.getConnection()) {
            other.setAutoCommit(false);
            Jdbc.advisoryXactLock(other, "MetricMaterializerIT.hold", "metric-build:1:" + METRIC);
            assertThat(materializer.materialize(due(1L))).isEqualTo(MaterializeOutcome.SKIPPED);
            other.rollback();
        }
        assertThat(generations(1L)).isEmpty();
        assertThat(obligation(1L)).isEqualTo("0 -");
        assertThat(Jdbc.queryOne(adminDs, "MetricMaterializerIT.next", "SELECT next_attempt_at::text FROM "
            + "core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> rs.getString(1))).contains(before);
    }

    @Test
    void a_reapply_during_the_build_discards_it() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due due = due(1L);
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, c -> applied(METRIC, "Orders again", 1L));

        assertThat(materializer.materialize(due)).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).as("the version-1 build is discarded").isEmpty();
        Due reapplied = due(1L);
        assertThat(reapplied.definitionVersion()).isEqualTo(2);

        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
        assertThat(materializer.materialize(reapplied)).isEqualTo(PUBLISHED);
        assertThat(current(1L).version()).isEqualTo(2);
        assertThat(read(1L)).containsExactly(List.of("retail", "1", "10"));
    }

    @Test
    void the_build_reads_one_snapshot() {
        UUID connector = CONNECTORS.get(0);
        connector(connector, 1L);
        writes(connector, 1L, TABLE);
        UUID before = run(connector, 1L, "Completed", "2026-11-01T10:00:00Z");
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        AtomicReference<UUID> during = new AtomicReference<>();
        materializer.hookForTest(Stage.BUILD, c -> {
            // committed on another connection once the build's snapshot is taken
            rows(1, "('B', 'retail', 20)");
            during.set(run(connector, 1L, "Completed", "2026-11-02T10:00:00Z"));
            // the row it wrote, as a write records it: a run that changed nothing would move the date (#2170)
            try (Connection a = adminDs.getConnection()) {
                RunMutations.record(a, 1L, during.get(), "connector", TABLE, 1, 0);
            }
        });

        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        assertThat(read(1L)).as("the row is not in the points").containsExactly(List.of("retail", "1", "10"));
        Generation g = current(1L);
        assertThat(g.watermark()).as("nor its run in the watermark").contains(before.toString())
            .doesNotContain(during.get().toString());
        assertThat(g.asOf()).isEqualTo(Instant.parse("2026-11-01T10:00:00Z"));

        materializer.hookForTest(Stage.BUILD, null);
        request(1L);
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        assertThat(read(1L)).containsExactly(List.of("retail", "2", "30"));
        assertThat(current(1L).watermark()).contains(during.get().toString());
    }

    @Test
    void the_watermark_maps_each_source_with_null_for_none() throws Exception {
        EntitySourceTableFixture.create(adminDs, OTHER_TABLE, "v_unused2156", "order_no");
        UUID first = CONNECTORS.get(0);
        UUID second = CONNECTORS.get(1);
        UUID deleted = CONNECTORS.get(2);
        UUID foreign = CONNECTORS.get(3);
        connector(first, 1L);
        connector(second, 1L);
        connector(deleted, 1L);
        connector(foreign, 2L);
        for (UUID c : List.of(first, second, deleted)) writes(c, 1L, TABLE);
        writes(foreign, 2L, TABLE);
        sql("UPDATE connector.connector SET deleted_at = now() WHERE id = '" + deleted + "'");
        run(first, 1L, "Completed", "2026-11-01T10:00:00Z");
        UUID newest = run(second, 1L, "Partial", "2026-11-03T10:00:00.123456Z");
        run(second, 1L, "Failed", "2026-11-04T10:00:00Z");
        run(deleted, 1L, "Completed", "2026-11-05T10:00:00Z");
        run(foreign, 2L, "Completed", "2026-11-06T10:00:00Z");

        Watermark w = Jdbc.transaction(defaultDs, "MetricMaterializerIT.watermark", c -> {
            TenantRlsScope.applyToOwnTransaction(c, 1L);
            return MetricWatermark.read(c, 1L, List.of("connector." + TABLE, "connector." + OTHER_TABLE), List.of());
        });

        Instant at = Instant.parse("2026-11-03T10:00:00.123456Z");
        assertThat(w.sources()).containsOnlyKeys("connector." + TABLE, "connector." + OTHER_TABLE);
        assertThat(w.sources().get("connector." + TABLE)).isEqualTo(new Landed(newest, at));
        assertThat(w.sources().get("connector." + OTHER_TABLE)).as("registered, never landed").isNull();
        // #2343: no live writer attests OTHER_TABLE, so the metric has no date
        assertThat(w.asOf()).isNull();
        // TABLE alone is as recent as its oldest stream, the first writer's: the second's Partial run dates with its
        // start, the deleted writer and the other tenant's date nothing
        Watermark table = Jdbc.transaction(defaultDs, "MetricMaterializerIT.watermark", c -> {
            TenantRlsScope.applyToOwnTransaction(c, 1L);
            return MetricWatermark.read(c, 1L, List.of("connector." + TABLE), List.of());
        });
        assertThat(table.asOf()).isEqualTo(Instant.parse("2026-11-01T10:00:00Z"));
    }

    @Test
    void a_failure_keeps_the_old_generation_and_backs_off() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        Generation published = current(1L);
        rows(1, "('B', 'retail', 20)");
        request(1L);
        materializer.hookForTest(Stage.BUILD, c -> Jdbc.queryOne(c, "MetricMaterializerIT.boom", "SELECT 1 / 0",
            ps -> {}, rs -> true));

        assertThat(materializer.materialize(due(1L))).isEqualTo(ERROR);
        assertThat(generations(1L)).as("the build rolled back whole").containsExactly(published);
        assertThat(read(1L)).containsExactly(List.of("retail", "1", "10"));
        assertThat(obligation(1L)).isEqualTo("1 a database statement failed (SQLSTATE 22012)");
        assertThat(secondsUntilDue(1L)).isCloseTo(60, within(10.0));
    }

    /** #2464: what {@code lm metric get} shows of a failure is words, never a code label or a Java class. */
    @Test
    void a_failure_outside_the_database_is_stored_in_words() {
        applied(METRIC, 1L);
        materializer.hookForTest(Stage.BUILD, c -> { throw new IllegalArgumentException("share over an average"); });

        assertThat(materializer.materialize(due(1L))).isEqualTo(ERROR);
        assertThat(obligation(1L)).isEqualTo("1 an internal step failed");
    }

    @Test
    void a_failed_publish_is_stored_in_words() {
        applied(METRIC, 1L);
        materializer.hookForTest(Stage.PUBLISH, c -> { throw new IllegalStateException("publish broke"); });

        assertThat(materializer.materialize(due(1L))).isEqualTo(ERROR);
        assertThat(obligation(1L)).isEqualTo("1 an internal step failed");
    }

    @Test
    void a_build_past_its_time_budget_ends_timeout() {
        applied(METRIC, 1L);
        materializer.hookForTest(Stage.BUILD, c -> {
            Jdbc.update(c, "MetricMaterializerIT.budget", "SET LOCAL statement_timeout = '50ms'", ps -> {});
            Jdbc.queryOne(c, "MetricMaterializerIT.sleep", "SELECT pg_sleep(2)", ps -> {}, rs -> true);
        });

        assertThat(materializer.materialize(due(1L))).isEqualTo(TIMEOUT);
        assertThat(generations(1L)).isEmpty();
        assertThat(obligation(1L)).isEqualTo("1 timeout");
    }

    @Test
    void more_points_than_the_cap_fails_by_name() {
        rows(1, "('A', 'retail', 10)", "('B', 'pro', 20)", "('C', 'public', 30)");
        applied(METRIC, 1L);
        ClientProxy.unwrap(materializer).maxPoints = 2;

        assertThat(materializer.materialize(due(1L))).isEqualTo(ERROR);
        assertThat(generations(1L)).isEmpty();
        assertThat(obligation(1L)).isEqualTo("1 the metric has more than 2 groups");

        ClientProxy.unwrap(materializer).maxPoints = 3;
        assertThat(materializer.materialize(due(1L))).as("at the cap, it builds").isEqualTo(PUBLISHED);
    }

    @Test
    void a_shared_metric_builds_one_generation_per_tenant_and_rls_keeps_them_apart() {
        rows(1, "('A', 'retail', 10)", "('B', 'retail', 20)");
        rows(2, "('A', 'retail', 7)");
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(metric(SHARED, "Orders")),
            metric(SHARED, "Orders"), null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
        for (long tenant : List.of(1L, 2L)) {
            request(SHARED, tenant);
            assertThat(materializer.materialize(due(SHARED, tenant))).isEqualTo(PUBLISHED);
        }

        assertThat(read(SHARED, 1L)).containsExactly(List.of("retail", "2", "30"));
        assertThat(read(SHARED, 2L)).containsExactly(List.of("retail", "1", "7"));
        assertThat(Jdbc.query(adminDs, "MetricMaterializerIT.currents", "SELECT tenant_id FROM core.metric_generation "
            + "WHERE metric = ? AND current AND tenant_id IN (1, 2) ORDER BY tenant_id", ps -> ps.setString(1, SHARED),
            rs -> rs.getLong(1))).containsExactly(1L, 2L);
        for (long tenant : List.of(1L, 2L))
            assertThat(published(SHARED, tenant)).as("one event per tenant, under its own").extracting(e -> e.get("dedup_key"))
                .containsExactly("metric-published:" + tenant + ":" + current(SHARED, tenant).id());
    }

    // --- fix round 1 (#2156 PR 2, review) ---

    /** The obligation's ending fails once the publish has committed: what was published stays current. */
    @Test
    void ended_failing_after_a_committed_publish_leaves_the_new_generation_current() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due due = due(1L);
        doThrow(new IllegalStateException("the admin pool is down")).when(refreshes)
            .ended(eq(1L), eq(METRIC), anyLong(), anyInt(), eq(PUBLISHED), any());

        assertThatThrownBy(() -> materializer.materialize(due)).hasMessage("the admin pool is down");
        assertThat(current(1L).requestSeq()).isEqualTo(due.requestSeq());
        assertThat(read(1L)).containsExactly(List.of("retail", "1", "10"));
    }

    /** A withdrawal after the build's snapshot: the build never publishes, and nothing serves until the next token. */
    @Test
    void a_build_snapshotted_before_a_withdrawal_is_superseded() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        request(1L);
        Due before = due(1L);
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, c -> withdraw(1L));

        assertThat(materializer.materialize(before)).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).noneMatch(Generation::current);
        Due after = due(1L);
        assertThat(after.requestSeq()).isGreaterThan(before.requestSeq());

        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
        assertThat(materializer.materialize(after)).isEqualTo(PUBLISHED);
        assertThat(current(1L).requestSeq()).isEqualTo(after.requestSeq());
    }

    /**
     * A token published then withdrawn is never served again by a late duplicate of its build: the build answers the
     * obligation as its own snapshot reads it, the withdrawal's token, from rows read after the withdrawal.
     */
    @Test
    void a_late_duplicate_build_of_a_withdrawn_token_answers_the_withdrawal() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due due = due(1L);
        assertThat(materializer.materialize(due)).isEqualTo(PUBLISHED);
        withdraw(1L);
        long withdrawal = due(1L).requestSeq();

        assertThat(materializer.materialize(due)).isEqualTo(PUBLISHED);
        assertThat(current(1L).requestSeq()).as("never its own, served token").isEqualTo(withdrawal);
        assertThat(obligation(1L)).isNull();
    }

    // --- final review (#2156 PR 2) ---

    /** I2: the build answers the obligation its snapshot reads, a newer token than the one claimed included. */
    @Test
    void a_build_answers_the_newest_pending_token() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due claimed = due(1L);
        request(1L); // a newer event after the claim, before the build
        long newer = due(1L).requestSeq();

        assertThat(materializer.materialize(claimed)).isEqualTo(PUBLISHED);
        assertThat(current(1L).requestSeq()).isEqualTo(newer);
        assertThat(obligation(1L)).as("the newer token is served").isNull();
    }

    /** I2: an obligation another replica served between the claim and the build is not computed again. */
    @Test
    void an_obligation_served_before_the_build_is_not_recomputed() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due due = due(1L);
        assertThat(materializer.materialize(due)).isEqualTo(PUBLISHED);
        Generation published = current(1L);
        AtomicBoolean computed = new AtomicBoolean();
        materializer.hookForTest(Stage.WATCHED, c -> computed.set(true));

        assertThat(materializer.materialize(due)).isEqualTo(SUPERSEDED);
        assertThat(computed).as("no generation was written").isFalse();
        assertThat(generations(1L)).containsExactly(published);
        verify(refreshes, never()).ended(eq(1L), eq(METRIC), anyLong(), anyInt(), eq(SUPERSEDED), any());
    }

    /** C2: the compute view gone (the metric deleted, invalid, or no longer materialised) is the metric gone. */
    @Test
    void a_build_whose_compute_view_is_gone_ends_superseded() {
        applied(METRIC, 1L);
        sql("DROP VIEW " + MetricCompiler.computeViewName(METRIC));

        assertThat(materializer.materialize(due(1L))).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).isEmpty();
        assertThat(obligation(1L)).as("ended as a vanished metric's").isNull();
    }

    /**
     * C2: a table-rewriting reshape (a widening, through the production path) committed after the build's snapshot
     * would leave that snapshot reading the rewritten table empty. The build locks what it reads before its snapshot:
     * the reshape waits for it, and the build yields to it or computes the rows as they were; an empty generation is
     * never current.
     */
    @Test
    void a_reshape_after_the_snapshot_never_publishes_an_empty_generation() throws Exception {
        rows(1, "('A', 'retail', 10)", "('B', 'pro', 5)");
        applied(METRIC, 1L);
        AtomicReference<CompletableFuture<Void>> reshape = new AtomicReference<>();
        materializer.hookForTest(Stage.BUILD, c -> {
            long pid = Jdbc.queryOne(c, "MetricMaterializerIT.pid", "SELECT pg_backend_pid()", ps -> {},
                rs -> rs.getLong(1)).orElseThrow();
            reshape.set(CompletableFuture.runAsync(this::widenQty, TestThreads.OWN));
            // committed (nothing holds it back), or waiting behind what the build holds
            await("the reshape committed or waits on the build", () -> reshape.get().isDone() || blocking(pid));
        });

        MaterializeOutcome first = materializer.materialize(due(1L));
        assertThat(generations(1L)).as("no empty generation is current").noneMatch(g -> g.current() && g.points() == 0);
        reshape.get().get(30, TimeUnit.SECONDS);
        assertThat(first).isIn(DDL_PREEMPTED, PUBLISHED);

        materializer.hookForTest(Stage.BUILD, null);
        if (first == DDL_PREEMPTED) assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        assertThat(read(1L)).containsExactly(List.of("pro", "1", "5"), List.of("retail", "1", "10"));
        assertThat(Jdbc.queryOne(adminDs, "MetricMaterializerIT.type", "SELECT data_type FROM "
            + "information_schema.columns WHERE table_schema = 'connector' AND table_name = ? AND column_name = 'qty'",
            ps -> ps.setString(1, TABLE), rs -> rs.getString(1))).contains("numeric");
    }

    /** The promote changes no row (the built generation went meanwhile): the publish rolls back, the old one serves. */
    @Test
    void a_built_generation_gone_before_its_promotion_rolls_the_publish_back() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        Generation published = current(1L);
        rows(1, "('B', 'retail', 20)");
        request(1L);
        materializer.hookForTest(Stage.PUBLISH, c -> sql("DELETE FROM core.metric_generation WHERE tenant_id = 1 "
            + "AND metric = '" + METRIC + "' AND NOT current"));

        assertThat(materializer.materialize(due(1L))).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).containsExactly(published);
        assertThat(read(1L)).containsExactly(List.of("retail", "1", "10"));
        assertThat(published(1L)).as("the rolled-back publish leaves no event").extracting(e -> e.get("dedup_key"))
            .containsExactly("metric-published:1:" + published.id());
    }

    /** The withdrawal holds the publish lock: the publish waits, then sees its floor and refuses. */
    @Test
    void a_withdrawal_holding_the_lock_makes_the_waiting_publish_refuse() throws Exception {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        Due due = due(1L);
        CompletableFuture<MaterializeOutcome> outcome;
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            refreshes.withdraw(c, 1L, METRIC, 1, "purge");
            outcome = CompletableFuture.supplyAsync(() -> materializer.materialize(due), TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, "metric-publish:1:" + METRIC, 1);
            c.commit();
        }
        assertThat(outcome.get(30, TimeUnit.SECONDS)).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).noneMatch(Generation::current);
        assertThat(published(1L)).as("a publish refused by the withdrawal floor writes no event").isEmpty();
    }

    /** The publish holds the lock: the withdrawal waits, then demotes what was just published. */
    @Test
    void a_withdrawal_waiting_on_a_publish_demotes_what_it_published() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        AtomicReference<CompletableFuture<Void>> withdrawal = new AtomicReference<>();
        materializer.hookForTest(Stage.PUBLISH, c -> {
            withdrawal.set(CompletableFuture.runAsync(() -> withdraw(1L), TestThreads.OWN));
            LockWaits.awaitAdvisoryWaiters(adminDs, "metric-publish:1:" + METRIC, 1);
        });

        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        withdrawal.get().join();
        assertThat(generations(1L)).noneMatch(Generation::current);
        assertThat(due(1L).requestSeq()).as("the withdrawal's own token is due").isPositive();
        assertThat(read(1L)).isEmpty();
        assertThat(published(1L)).as("the withdrawal writes no event").hasSize(1);
    }

    @Test
    void a_publish_is_refused_when_the_metric_became_invalid() {
        applied(METRIC, 1L);
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, c -> sql("UPDATE core.metric_manifest "
            + "SET status = 'invalid', invalid_reason = 'test' WHERE name = '" + METRIC + "'"));

        assertThat(materializer.materialize(due(1L))).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).isEmpty();
        assertThat(published(1L)).as("a refused publish writes no event").isEmpty();
    }

    @Test
    void a_publish_is_refused_when_the_metric_stopped_materialising() {
        applied(METRIC, 1L);
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, c -> sql("UPDATE core.metric_manifest "
            + "SET materialize = false WHERE name = '" + METRIC + "'"));

        assertThat(materializer.materialize(due(1L))).isEqualTo(SUPERSEDED);
        assertThat(generations(1L)).isEmpty();
        assertThat(published(1L)).as("a refused publish writes no event").isEmpty();
    }

    // --- metric.published (#2210) ---

    @Test
    void a_publish_writes_one_metric_published_event() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);

        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        Generation g = current(1L);
        assertThat(published(1L)).singleElement().satisfies(e -> {
            assertThat(e.get("source")).isEqualTo("metric:" + METRIC);
            assertThat(e.get("entity")).isEqualTo("connector.metric_" + METRIC);
            assertThat(e.get("entity_key")).isEqualTo(METRIC);
            assertThat(e.get("dedup_key")).isEqualTo("metric-published:1:" + g.id());
            assertThat(json(e.get("payload"))).isEqualTo(json(MetricPublishedEvent.payload(METRIC, g.id(), g.version(),
                g.asOf(), g.computedAt())));
        });
    }

    @Test
    void the_build_runs_under_the_configured_statement_timeout() {
        applied(METRIC, 1L);
        AtomicReference<String> setting = new AtomicReference<>();
        materializer.hookForTest(Stage.BUILD, c -> setting.set(Jdbc.queryOne(c, "MetricMaterializerIT.timeout",
            "SELECT current_setting('statement_timeout')", ps -> {}, rs -> rs.getString(1)).orElseThrow()));

        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        assertThat(setting.get()).as("lumnik.metric.materialize.timeout's default").isEqualTo("2min");
    }

    /**
     * The state as the door reads it, as the real {@code lumnik_readonly} under RLS (Task 10): the catalogue says the
     * view is materialised, tenant 1 has its generation, tenant 2 (no generation of its own, RLS hiding tenant 1's)
     * reads computing, never another tenant's.
     */
    @Test
    void the_reader_states_the_generation_as_the_readonly_role_under_rls() {
        rows(1, "('A', 'retail', 10)");
        applied(METRIC, 1L);
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);

        MetricReader.MetricRows mine = reader.read(1L, METRIC, 100);
        assertThat(mine.rows()).hasSize(1);
        assertThat(mine.materialized()).hasValueSatisfying(a -> {
            assertThat(a.state()).isEqualTo(Availability.State.CURRENT);
            assertThat(a.computedAt()).isNotNull();
            assertThat(a.asOf()).as("no source landed").isNull();
        });
        assertThat(reader.read(2L, METRIC, 100).materialized())
            .hasValueSatisfying(a -> assertThat(a.state()).isEqualTo(Availability.State.COMPUTING));
    }

    /**
     * What the published view says is what the live compute view says, byte for byte as text: a text dimension holding
     * a single quote, a double quote and a backslash (the points store it as JSON, the view reads it back).
     */
    @Test
    void a_text_dimension_with_quotes_and_a_backslash_reads_back_as_the_live_view_reads_it() {
        rows(1, "('A', 'it''s', 10)", "('B', 'say \"hi\"', 20)", "('C', 'back\\slash', 5)",
            "('D', 'all '' \" \\ three', 1)");
        applyRaw(roundTripMetric("by: [segment]"));

        assertRoundTrips(4);
    }

    /** A group with a disputed row (two sources disagree on the measured column) keeps its {@code _disputed} count. */
    @Test
    void a_disputed_group_reads_back_as_the_live_view_reads_it() throws Exception {
        EntitySourceTableFixture.create(adminDs, OTHER_TABLE, "v_unused2156", "order_no", "amount numeric");
        String yaml = """
            kind: Entity
            name: AcmeWork2156
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2156_work
                map: { order_no: order_no, segment: segment, amount: amount, qty: qty }
              - table: t_metric2156_work_b
                map: { order_no: order_no, amount: amount }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
        rows(1, "('O1', 'retail', 10)", "('O2', 'retail', 20)", "('O3', 'pro', 5)");
        sql("INSERT INTO connector." + OTHER_TABLE + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12), (1, 'O2', 20)");
        applyRaw(roundTripMetric("by: [segment]"));

        List<List<String>> live = assertRoundTrips(2);
        assertThat(live).as("the dispute is in the points").anySatisfy(r -> assertThat(r.get(3)).isNotEqualTo("0"));
    }

    /** A {@code date} grain (the business date itself, not a {@code timestamptz}) reads back as the live view reads it. */
    @Test
    void a_date_grain_reads_back_as_the_live_view_reads_it() throws Exception {
        sql("ALTER TABLE connector." + TABLE + " ADD COLUMN on_day date");
        RegisteredTables.register(adminDs, 2L, TABLE);
        String yaml = """
            kind: Entity
            name: AcmeWork2156
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2156_work
                map: { order_no: order_no, segment: segment, amount: amount, qty: qty, on_day: on_day }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, segment, amount, on_day) VALUES "
            + "(1, 'A', 'x', 10, '2026-03-29'), (1, 'B', 'x', 20, '2026-03-29'), (1, 'C', 'x', 5, '2026-10-25')");
        applyRaw(roundTripMetric("by: { day: on_day }"));

        List<List<String>> live = assertRoundTrips(2);
        assertThat(live.get(0).get(0)).isEqualTo("2026-03-29");
    }

    // --- helpers ---

    record Generation(long id, long requestSeq, int version, boolean current, int points, String watermark,
                      Instant asOf, Instant computedAt) {}

    private static String metric(String name, String title) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: %s
              source:
                entity: AcmeWork2156
              materialize: true
              by: [segment]
              measures:
                n:     { count: rows }
                total: { sum: amount, unit: EUR }
            """.formatted(name, title);
    }

    /** {@link #metric}'s measures under the {@code by} line given. */
    private static String roundTripMetric(String by) {
        return metric(METRIC, "Round trip").replace("  by: [segment]\n", "  " + by + "\n");
    }

    private void applyRaw(String yaml) {
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /**
     * Builds the metric, then reads the compute view as {@code lumnik_app} bound to tenant 1 and the published view as
     * the Ask reads it: every cell, as text, in the same order, equal. Returns the live rows, {@code expectedRows} of them.
     */
    private List<List<String>> assertRoundTrips(int expectedRows) {
        assertThat(materializer.materialize(due(1L))).isEqualTo(PUBLISHED);
        List<List<String>> live = Jdbc.transaction(defaultDs, "MetricMaterializerIT.live", c -> {
            TenantRlsScope.applyToOwnTransaction(c, 1L);
            return Jdbc.query(c, "MetricMaterializerIT.live", "SELECT * FROM " + MetricCompiler.computeViewName(METRIC)
                + " ORDER BY 1, 2", ps -> {}, MetricMaterializerIT::row);
        });
        List<List<String>> published = QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, 1L);
                return Jdbc.query(c, "MetricMaterializerIT.published", "SELECT * FROM "
                    + MetricCompiler.viewName(METRIC) + " ORDER BY 1, 2", ps -> {}, MetricMaterializerIT::row);
            }
        });
        assertThat(live).hasSize(expectedRows);
        assertThat(published).isEqualTo(live);
        return live;
    }

    private void applied(String name, long tenant) {
        applied(name, "Orders", tenant);
    }

    private void applied(String name, String title, long tenant) {
        String yaml = metric(name, title);
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, tenant))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    private void rows(long tenant, String... values) {
        for (String v : values)
            sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, segment, amount) VALUES (" + tenant + ", "
                + v.substring(1));
    }

    private void request(long tenant) {
        request(METRIC, tenant);
    }

    private void request(String metric, long tenant) {
        int version = Jdbc.queryOne(adminDs, "MetricMaterializerIT.version", "SELECT definition_version FROM "
            + "core.metric_manifest WHERE name = ?", ps -> ps.setString(1, metric), rs -> rs.getInt(1)).orElseThrow();
        try (Connection c = adminDs.getConnection()) {
            refreshes.request(c, tenant, metric, version, "run", null);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An endpoint purge's withdrawal for {@code tenant}, in a transaction of its own on the admin pool. */
    private void withdraw(long tenant) {
        Jdbc.transaction(adminDs, "MetricMaterializerIT.withdraw", c -> {
            refreshes.withdraw(c, tenant, METRIC, 1, "purge");
        });
    }

    private Due due(long tenant) {
        return due(METRIC, tenant);
    }

    private Due due(String metric, long tenant) {
        return Jdbc.queryOne(adminDs, "MetricMaterializerIT.due", "SELECT tenant_id, metric, request_seq, "
            + "definition_version, attempts FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    /** {@code "<attempts> <last_error>"} of the obligation, or null when there is none. */
    private String obligation(long tenant) {
        return Jdbc.queryOne(adminDs, "MetricMaterializerIT.obligation", "SELECT attempts || ' ' || "
            + "coalesce(last_error, '-') FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, METRIC);
            }, rs -> rs.getString(1)).orElse(null);
    }

    private double secondsUntilDue(long tenant) {
        return Jdbc.queryOne(adminDs, "MetricMaterializerIT.due in", "SELECT extract(epoch FROM next_attempt_at - now()) "
            + "FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, METRIC);
            }, rs -> rs.getDouble(1)).orElseThrow();
    }

    private List<Generation> generations(long tenant) {
        return generations(METRIC, tenant);
    }

    private List<Generation> generations(String metric, long tenant) {
        return Jdbc.query(adminDs, "MetricMaterializerIT.generations", "SELECT id, request_seq, definition_version, "
            + "current, points, watermark::text, as_of, computed_at FROM core.metric_generation WHERE tenant_id = ? "
            + "AND metric = ? ORDER BY id", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> new Generation(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getBoolean(4), rs.getInt(5),
                rs.getString(6), Jdbc.instant(rs, 7), Jdbc.instant(rs, 8)));
    }

    /** The tenant's {@code metric.published} events of {@code metric}, oldest first, as the admin pool reads them. */
    private List<Map<String, String>> published(String metric, long tenant) {
        return Jdbc.query(adminDs, "MetricMaterializerIT.published", "SELECT source, entity, entity_key, dedup_key, "
            + "payload::text FROM core.event_outbox WHERE tenant_id = ? AND event_type = 'metric.published' "
            + "AND source = ? ORDER BY id", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, "metric:" + metric);
            }, rs -> Map.of("source", rs.getString(1), "entity", rs.getString(2), "entity_key", rs.getString(3),
                "dedup_key", rs.getString(4), "payload", rs.getString(5)));
    }

    private List<Map<String, String>> published(long tenant) {
        return published(METRIC, tenant);
    }

    private static JsonNode json(String text) {
        try {
            return new ObjectMapper().readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Generation current(long tenant) {
        return current(METRIC, tenant);
    }

    private Generation current(String metric, long tenant) {
        return generations(metric, tenant).stream().filter(Generation::current).findFirst().orElseThrow();
    }

    private long pointRows(long tenant) {
        return Jdbc.queryOne(adminDs, "MetricMaterializerIT.points", "SELECT count(*) FROM core.metric_point p "
            + "JOIN core.metric_generation g ON g.id = p.generation_id WHERE g.tenant_id = ? AND g.metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, METRIC);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    private void connector(UUID id, long tenant) {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + id + "', " + tenant + ", 'c2156_" + id.toString().substring(32) + "', 'csv-file', '{}'::jsonb, "
            + "true, ARRAY['desk'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
    }

    /** {@code connector} writes {@code table} for {@code tenant}: a registration of its own, as a mapping makes one. */
    private void writes(UUID connector, long tenant, String table) {
        sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (" + tenant + ", 'w2156:" + connector + "', 'connector', '" + table + "', '{}', '"
            + connector + "')");
    }

    /** A run of {@code connector} started and ended at {@code at}; a completed one attests {@code at}. */
    private UUID run(UUID connector, long tenant, String status, String at) {
        return Jdbc.queryOne(adminDs, "MetricMaterializerIT.run", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, status, sync_mode, triggered_by, started_at, ended_at, source_coverage_at) VALUES (?, ?, ?, "
            + "'Incremental', 'test', ?::timestamptz, ?::timestamptz, ?::timestamptz) RETURNING id", ps -> {
                ps.setLong(1, tenant);
                ps.setObject(2, connector);
                ps.setString(3, status);
                ps.setString(4, at);
                ps.setString(5, at);
                ps.setString(6, "Completed".equals(status) ? at : null);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private List<List<String>> read(long tenant) {
        return read(METRIC, tenant);
    }

    /** The published view's rows, each column as text, read as the Ask reads: the readonly pool, bound to {@code tenant}. */
    private List<List<String>> read(String metric, long tenant) {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenant);
                return Jdbc.query(c, "MetricMaterializerIT.read", "SELECT segment, n::text, total::text FROM "
                    + MetricCompiler.viewName(metric) + " ORDER BY segment", ps -> {}, MetricMaterializerIT::row);
            }
        });
    }

    private static List<String> row(ResultSet rs) throws SQLException {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
        return row;
    }

    /** The production reshape of the source table: {@code qty} widened from bigint to numeric, a table rewrite. */
    private void widenQty() {
        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", TABLE, List.of("qty"), tx -> Jdbc.update(tx, "MetricMaterializerIT.widen",
                "ALTER TABLE connector." + TABLE + " ALTER COLUMN qty TYPE numeric", ps -> {}));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A backend waits for a lock {@code pid} holds. */
    private boolean blocking(long pid) {
        return Jdbc.exists(adminDs, "MetricMaterializerIT.blocking", "SELECT 1 FROM pg_locks "
            + "WHERE NOT granted AND ? = ANY (pg_blocking_pids(pid))", ps -> ps.setLong(1, pid));
    }

    /** Polls {@code condition} every 20 ms, 30 seconds at most. */
    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("never: " + what);
            Thread.sleep(20);
        }
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
