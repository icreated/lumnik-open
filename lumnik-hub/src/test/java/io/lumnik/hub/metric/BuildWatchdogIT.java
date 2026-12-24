package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricMaterializer.Stage;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.metric.MetricViewCompiler.MetricDelete;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static io.lumnik.hub.metric.MaterializeOutcome.DDL_PREEMPTED;
import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static io.lumnik.hub.metric.MaterializeOutcome.SUPERSEDED;
import static io.lumnik.hub.metric.MaterializeOutcome.TIMEOUT;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * #2156: DDL takes precedence. A build holds {@code ACCESS SHARE} on the compute view, the entity's view and its
 * {@code t_*} table; a DDL waiting behind it would queue every later reader, so the build yields: a watchdog cancels
 * that build's query, and only it. RlsEnforcedProfile, the profile {@link MetricMaterializerIT} uses: the build and
 * the watchdog connect as the real {@code lumnik_app}, the DDL as the real {@code lumnik_admin}, with the production
 * grants of {@code 02-extensions.sql}: what the watchdog may see and signal here is what it may in production.
 *
 * <p>The slow build is a statement inside the watchdog's window that reads the compute view, then sleeps: it holds the
 * same locks the points' {@code INSERT … SELECT} takes, for as long as the test needs.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class BuildWatchdogIT {

    private static final String TABLE = "t_metric2156_dog";
    private static final String ENTITY_VIEW = "v_acmedog2156";
    private static final String METRIC = "metric2156_dog";
    private static final String ENTITY = """
        kind: Entity
        name: AcmeDog2156
        scopes: [desk]
        match: [order_no]
        sources:
          - table: t_metric2156_dog
            map: { order_no: order_no, segment: segment, amount: amount }
        """;

    @Inject MetricMaterializer materializer;
    @Inject MetricViewCompiler compiler;
    @Inject EntityViewCompiler entities;
    @Inject BuildWatchdog watchdog;
    @Inject MetricRefreshStore refreshes;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject AgroalDataSource defaultDs;

    @BeforeEach
    void aMaterialisedMetricOverAnEntity() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "order_no", "segment", "amount bigint");
        RegisteredTables.register(adminDs, 2L, TABLE);
        entity();
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, segment, amount) VALUES (1, 'A', 'retail', 10)");
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: metric2156_dog
            spec:
              scope: desk
              title: Orders
              source:
                entity: AcmeDog2156
              materialize: true
              by: [segment]
              measures:
                total: { sum: amount, unit: EUR }
            """;
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    @AfterEach
    void clean() {
        materializer.hookForTest(Stage.BUILD, null);
        materializer.hookForTest(Stage.WATCHED, null);
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
        sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(METRIC));
        sql("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'"); // cascades
        sql("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        sql("DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        sql("DELETE FROM connector.entity_manifest WHERE name = 'acmedog2156'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    }

    @Test
    void an_entity_apply_waiting_behind_a_build_cancels_it_and_completes_within_5s() throws Exception {
        CompletableFuture<MaterializeOutcome> build = slowBuild();

        long started = System.nanoTime();
        entity();
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(took).as("the apply waited one detection interval, not the build").isLessThan(Duration.ofSeconds(5));
        assertThat(build.get(30, TimeUnit.SECONDS)).isEqualTo(DDL_PREEMPTED);
    }

    @Test
    void a_reshape_waiting_behind_a_build_cancels_it() throws Exception {
        CompletableFuture<MaterializeOutcome> build = slowBuild();

        long started = System.nanoTime();
        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", TABLE, List.of("amount"),
                tx -> execOn(tx, "ALTER TABLE connector." + TABLE + " ALTER COLUMN amount TYPE numeric"));
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));

        assertThat(build.get(30, TimeUnit.SECONDS)).isEqualTo(DDL_PREEMPTED);
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.type", "SELECT data_type FROM information_schema.columns "
            + "WHERE table_schema = 'connector' AND table_name = ? AND column_name = 'amount'",
            ps -> ps.setString(1, TABLE), rs -> rs.getString(1))).contains("numeric");
    }

    /** The current generation keeps serving; the build's own rolled back; the obligation is due again in 30 s, as is. */
    @Test
    void a_preempted_build_leaves_no_point_and_is_due_in_30s() throws Exception {
        assertThat(materializer.materialize(due())).isEqualTo(PUBLISHED);
        long published = currentGeneration();
        request();
        Due due = due();

        CompletableFuture<MaterializeOutcome> build = slowBuild(due);
        sql("ALTER TABLE connector." + TABLE + " ADD COLUMN note2156 text");

        assertThat(build.get(30, TimeUnit.SECONDS)).isEqualTo(DDL_PREEMPTED);
        assertThat(Jdbc.query(adminDs, "BuildWatchdogIT.generations", "SELECT id FROM core.metric_generation "
            + "WHERE metric = ?", ps -> ps.setString(1, METRIC), rs -> rs.getLong(1)))
            .as("the build's generation rolled back with it").containsExactly(published);
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.points", "SELECT count(*) FROM core.metric_point p "
            + "JOIN core.metric_generation g ON g.id = p.generation_id WHERE g.metric = ? AND g.id <> ?", ps -> {
                ps.setString(1, METRIC);
                ps.setLong(2, published);
            }, rs -> rs.getLong(1))).contains(0L);
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.obligation", "SELECT attempts || ' ' || coalesce(last_error, "
            + "'-') || ' ' || request_seq FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?",
            ps -> ps.setString(1, METRIC), rs -> rs.getString(1)))
            .as("attempts and last_error untouched").contains("0 - " + due.requestSeq());
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.due in", "SELECT extract(epoch FROM next_attempt_at - now()) "
            + "FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> rs.getDouble(1)).orElseThrow()).isCloseTo(30, within(5.0));
    }

    /**
     * Same pid, same {@code backend_start}, a DDL waiting on it: the backend serves another statement (another
     * {@code application_name}), and is left alone. The same backend under the token is cancelled: only the name
     * differed.
     */
    @Test
    void the_watchdog_never_cancels_the_same_backend_serving_another_statement() throws Exception {
        CountingWatchdog dog = new CountingWatchdog();
        try (Connection other = defaultDs.getConnection()) {
            other.setAutoCommit(false);
            String token = "lumnik-metric-build:" + UUID.randomUUID();
            execOn(other, "SET LOCAL application_name = 'another-user'");
            Backend backend = backend(other);
            CompletableFuture<Void> statement = CompletableFuture.runAsync(() -> Jdbc.queryOne(other,
                "BuildWatchdogIT.sleep", "SELECT pg_sleep(30), (SELECT count(*) FROM connector." + TABLE + ")",
                ps -> {}, rs -> true), TestThreads.OWN);
            await("the statement sleeps", () -> sleeping("another-user"));
            CompletableFuture<Void> ddl = CompletableFuture.runAsync(() ->
                sql("ALTER TABLE connector." + TABLE + " ADD COLUMN note2156 text"), TestThreads.OWN);
            await("the DDL waits on it", () -> blocking(backend.pid()));

            BuildWatchdog.Watch watch = dog.watch(backend.pid(), backend.start(), token);
            await("five looks", () -> dog.looks.get() >= 5);
            watch.close();
            assertThat(watch.cancelled()).isFalse();
            assertThat(statement).as("the other statement still runs").isNotDone();
            assertThat(ddl).as("and the DDL still waits on it").isNotDone();

            // the control: the same pid and backend_start, under the name the statement runs as
            try (BuildWatchdog.Watch control = dog.watch(backend.pid(), backend.start(), "another-user")) {
                await("the watchdog cancels it", statement::isDone);
                control.close();
                assertThat(control.cancelled()).isTrue();
            }
            assertThatThrownBy(() -> statement.get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("57014"));
            other.rollback();
            ddl.get(30, TimeUnit.SECONDS);
        }
    }

    /**
     * A live backend under the token, active, a DDL waiting on it: another {@code backend_start} (a reused pid) is left
     * alone. The control, its own {@code backend_start}, is cancelled: only the start differed.
     */
    @Test
    void the_watchdog_never_cancels_a_backend_whose_start_differs() throws Exception {
        try (Connection other = defaultDs.getConnection(); Connection look = defaultDs.getConnection()) {
            other.setAutoCommit(false);
            String token = "lumnik-metric-build:" + UUID.randomUUID();
            execOn(other, "SET LOCAL application_name = '" + token + "'");
            Backend backend = backend(other);
            CompletableFuture<Void> statement = CompletableFuture.runAsync(() -> Jdbc.queryOne(other,
                "BuildWatchdogIT.sleep", "SELECT pg_sleep(30), (SELECT count(*) FROM connector." + TABLE + ")",
                ps -> {}, rs -> true), TestThreads.OWN);
            await("the statement sleeps", () -> sleeping(token));
            CompletableFuture<Void> ddl = CompletableFuture.runAsync(() ->
                sql("ALTER TABLE connector." + TABLE + " ADD COLUMN note2156 text"), TestThreads.OWN);
            await("the DDL waits on it", () -> blocking(backend.pid()));

            assertThat(watchdog.cancel(look, backend.pid(), backend.start().minusSeconds(1), token)).isFalse();
            assertThat(statement).as("the statement still runs").isNotDone();

            assertThat(watchdog.cancel(look, backend.pid(), backend.start(), token)).as("the control").isTrue();
            assertThatThrownBy(() -> statement.get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("57014"));
            other.rollback();
            ddl.get(30, TimeUnit.SECONDS);
        }
    }

    /** A backend under the token, its pid and start, a DDL waiting on the lock it holds, but idle: never cancelled. */
    @Test
    void the_watchdog_never_cancels_a_backend_that_is_not_active() throws Exception {
        try (Connection other = defaultDs.getConnection(); Connection look = defaultDs.getConnection()) {
            other.setAutoCommit(false);
            String token = "lumnik-metric-build:" + UUID.randomUUID();
            execOn(other, "SET LOCAL application_name = '" + token + "'");
            Backend backend = backend(other);
            Jdbc.queryOne(other, "BuildWatchdogIT.read", "SELECT count(*) FROM connector." + TABLE, ps -> {},
                rs -> true); // holds ACCESS SHARE, then idles in its transaction
            CompletableFuture<Void> ddl = CompletableFuture.runAsync(() ->
                sql("ALTER TABLE connector." + TABLE + " ADD COLUMN note2156 text"), TestThreads.OWN);
            await("the DDL waits on it", () -> blocking(backend.pid()));

            assertThat(watchdog.cancel(look, backend.pid(), backend.start(), token)).isFalse();
            assertThat(ddl).as("the DDL still waits").isNotDone();
            other.rollback();
            ddl.get(30, TimeUnit.SECONDS);
        }
    }

    /**
     * The watchdog has ended before the build's connection is back: inside the window it runs, once the build's
     * transaction is over it does not. And {@code close()} joins: a look in flight is waited for.
     */
    @Test
    void the_watchdog_has_ended_before_the_connection_returns() throws Exception {
        AtomicInteger inside = new AtomicInteger(-1);
        AtomicInteger after = new AtomicInteger(-1);
        materializer.hookForTest(Stage.WATCHED, c -> {
            await("the watchdog runs", () -> watchdog.running() == 1);
            inside.set(watchdog.running());
        });
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, c -> after.set(watchdog.running()));

        assertThat(materializer.materialize(due())).isEqualTo(PUBLISHED);
        assertThat(inside.get()).isEqualTo(1);
        assertThat(after.get()).as("the build's connection went back after the watchdog ended").isZero();

        CountingWatchdog slow = new CountingWatchdog();
        slow.lookTakes = Duration.ofMillis(300);
        BuildWatchdog.Watch watch = slow.watch(Long.MAX_VALUE, OffsetDateTime.now(), "lumnik-metric-build:none");
        await("a look in flight", () -> slow.looks.get() >= 1);
        watch.close();
        assertThat(slow.running()).as("close() joined the look in flight").isZero();
    }

    /** A watchdog whose look fails stops by itself, and its failure never reaches the build that closes it. */
    @Test
    void a_failing_watchdog_stops_without_failing_the_build() throws Exception {
        CountingWatchdog broken = new CountingWatchdog();
        broken.lookFails = true;
        BuildWatchdog.Watch watch = broken.watch(Long.MAX_VALUE, OffsetDateTime.now(), "lumnik-metric-build:none");
        await("the watch stopped on its failure", () -> broken.looks.get() >= 1 && broken.running() == 0);

        watch.close();
        assertThat(watch.cancelled()).isFalse();
    }

    /**
     * A metric delete issued while a build holds its lock and has not yet written its generation: the build's lock
     * order is the view, then the manifest row (its generation's foreign key). A delete taking the row first, then the
     * view, closes a cycle that PostgreSQL's deadlock detector breaks by aborting one of them, the delete when it waited
     * first. The watchdog looks slowly here, so it cannot break the cycle first: the worst case.
     */
    @Test
    void a_metric_delete_while_a_build_holds_its_lock_completes_without_deadlock() throws Exception {
        BuildWatchdog live = ClientProxy.unwrap(watchdog);
        Duration interval = live.interval;
        live.interval = Duration.ofMinutes(5);
        AtomicReference<CompletableFuture<MetricDelete>> delete = new AtomicReference<>();
        materializer.hookForTest(Stage.BUILD, c -> {
            long pid = Jdbc.queryOne(c, "BuildWatchdogIT.pid", "SELECT pg_backend_pid()", ps -> {},
                rs -> rs.getLong(1)).orElseThrow();
            delete.set(CompletableFuture.supplyAsync(() -> compiler.delete(1L, METRIC, null), TestThreads.OWN));
            await("the delete waits on the build", () -> blocking(pid));
        });
        MaterializeOutcome build;
        try {
            build = materializer.materialize(due());
        } finally {
            live.interval = interval;
        }

        assertThat(delete.get().get(30, TimeUnit.SECONDS)).isInstanceOf(MetricDelete.Deleted.class);
        assertThat(build).isIn(DDL_PREEMPTED, SUPERSEDED);
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.left", "SELECT (SELECT count(*) FROM core.metric_generation "
            + "WHERE metric = ?) + (SELECT count(*) FROM core.metric_refresh WHERE metric = ?)", ps -> {
                ps.setString(1, METRIC);
                ps.setString(2, METRIC);
            }, rs -> rs.getLong(1))).as("no generation, no obligation of the metric").contains(0L);
    }

    /** A DDL holding the compute view when the build reaches its lock: the build yields within its lock timeout. */
    @Test
    void a_build_whose_lock_waits_on_a_ddl_yields_within_its_lock_timeout() throws Exception {
        Due due = due();
        try (Connection ddl = adminDs.getConnection()) {
            ddl.setAutoCommit(false);
            execOn(ddl, "LOCK TABLE " + MetricCompiler.computeViewName(METRIC) + " IN ACCESS EXCLUSIVE MODE");
            long started = System.nanoTime();
            CompletableFuture<MaterializeOutcome> build = CompletableFuture.supplyAsync(() -> materializer.materialize(due), TestThreads.OWN);

            assertThat(build.get(10, TimeUnit.SECONDS)).isEqualTo(DDL_PREEMPTED);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            ddl.rollback();
        }
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.obligation", "SELECT attempts || ' ' || coalesce(last_error, "
            + "'-') || ' ' || request_seq FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?",
            ps -> ps.setString(1, METRIC), rs -> rs.getString(1)))
            .as("attempts and last_error untouched").contains("0 - " + due.requestSeq());
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.due in", "SELECT extract(epoch FROM next_attempt_at - now()) "
            + "FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> rs.getDouble(1)).orElseThrow()).isCloseTo(30, within(5.0));
    }

    /** A statement timeout under a running watchdog is a timeout: only a cancellation the watchdog sent preempts. */
    @Test
    void a_timeout_ends_as_timeout_not_ddl_preempted() {
        materializer.hookForTest(Stage.WATCHED, c -> {
            Jdbc.update(c, "BuildWatchdogIT.budget", "SET LOCAL statement_timeout = '1s'", ps -> {});
            Jdbc.queryOne(c, "BuildWatchdogIT.sleep", "SELECT pg_sleep(5)", ps -> {}, rs -> true);
        });

        assertThat(materializer.materialize(due())).isEqualTo(TIMEOUT);
        assertThat(Jdbc.queryOne(adminDs, "BuildWatchdogIT.obligation", "SELECT attempts || ' ' || last_error FROM "
            + "core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> rs.getString(1))).contains("1 timeout");
    }

    // --- helpers ---

    /** A watchdog of its own, looking every 20 ms, counting its looks; a look may be made to take longer, or to fail. */
    private final class CountingWatchdog extends BuildWatchdog {
        final AtomicInteger looks = new AtomicInteger();
        volatile Duration lookTakes = Duration.ZERO;
        volatile boolean lookFails;

        CountingWatchdog() {
            this.defaultDs = BuildWatchdogIT.this.defaultDs;
            this.interval = Duration.ofMillis(20);
        }

        @Override
        boolean cancel(Connection c, long pid, OffsetDateTime backendStart, String token) throws Exception {
            looks.incrementAndGet();
            if (lookFails) throw new SQLException("the watchdog's statement failed", "08006");
            Thread.sleep(lookTakes.toMillis());
            return super.cancel(c, pid, backendStart, token);
        }
    }

    private CompletableFuture<MaterializeOutcome> slowBuild() throws Exception {
        return slowBuild(due());
    }

    /** {@code due}'s build, in the background, inside its window reading the compute view then sleeping 30 s. */
    private CompletableFuture<MaterializeOutcome> slowBuild(Due due) throws Exception {
        materializer.hookForTest(Stage.WATCHED, c -> Jdbc.queryOne(c, "BuildWatchdogIT.slow",
            "SELECT (SELECT count(*) FROM " + MetricCompiler.computeViewName(METRIC) + "), pg_sleep(30)", ps -> {},
            rs -> true));
        CompletableFuture<MaterializeOutcome> build = CompletableFuture.supplyAsync(() -> materializer.materialize(due), TestThreads.OWN);
        await("the build sleeps holding its locks", () -> sleeping("lumnik-metric-build:%"));
        return build;
    }

    /** A backend named like {@code name} sleeps in {@code pg_sleep}: seen as {@code lumnik_app}, its own role. */
    private boolean sleeping(String name) {
        return Jdbc.exists(defaultDs, "BuildWatchdogIT.sleeping", "SELECT 1 FROM pg_stat_activity "
            + "WHERE application_name LIKE ? AND wait_event = 'PgSleep'", ps -> ps.setString(1, name));
    }

    private record Backend(long pid, OffsetDateTime start) {}

    /** {@code c}'s own backend: its pid and {@code backend_start}. */
    private static Backend backend(Connection c) {
        return Jdbc.queryOne(c, "BuildWatchdogIT.backend", "SELECT pid, backend_start FROM pg_stat_activity "
            + "WHERE pid = pg_backend_pid()", ps -> {},
            rs -> new Backend(rs.getLong(1), rs.getObject(2, OffsetDateTime.class))).orElseThrow();
    }

    private boolean blocking(long pid) {
        return Jdbc.exists(adminDs, "BuildWatchdogIT.blocking", "SELECT 1 FROM pg_locks "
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

    private void entity() {
        assertThat(entities.apply(new EntityManifestParser().parse(ENTITY), ENTITY, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    private void request() throws SQLException {
        int version = Jdbc.queryOne(adminDs, "BuildWatchdogIT.version", "SELECT definition_version FROM "
            + "core.metric_manifest WHERE name = ?", ps -> ps.setString(1, METRIC), rs -> rs.getInt(1)).orElseThrow();
        try (Connection c = adminDs.getConnection()) {
            refreshes.request(c, 1L, METRIC, version, "run", null);
        }
    }

    private Due due() {
        return Jdbc.queryOne(adminDs, "BuildWatchdogIT.due", "SELECT tenant_id, metric, request_seq, definition_version, "
            + "attempts FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    private long currentGeneration() {
        return Jdbc.queryOne(adminDs, "BuildWatchdogIT.current", "SELECT id FROM core.metric_generation "
            + "WHERE tenant_id = 1 AND metric = ? AND current", ps -> ps.setString(1, METRIC), rs -> rs.getLong(1))
            .orElseThrow();
    }

    private static void execOn(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
