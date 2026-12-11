package io.lumnik.hub.sql;

import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.rls.RlsEnforcedPgResource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.sql.ManagedIndex.Spec;
import io.lumnik.hub.sql.ManagedIndex.State;
import io.lumnik.hub.sql.TableLock.Ref;
import io.lumnik.hub.testsupport.LockWaits;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #2337: a connector delete drops its table only once the index builds on it are over. A {@code CREATE INDEX
 * CONCURRENTLY} releases its lock on the table before its last transaction, which marks the index valid in
 * {@code pg_index}, commits: a {@code DROP TABLE} in that window fails with « tuple concurrently updated ». The
 * builders hold the table's build key shared for the whole build; the drop polls it exclusive ({@link TableLock}). That last
 * transaction is held here by hand, as the superuser, as {@code RowBaselineIT#theSeedWaitsForAnIndexBuildInFlight} does.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
@Timeout(value = 90, unit = SECONDS)
class TableDropVersusIndexBuildIT {

    /** Every call that may wait on the database runs here, so a red run fails with a message instead of hanging. */
    private static final ExecutorService THREADS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "drop2337");
        t.setDaemon(true);
        return t;
    });

    @AfterAll
    static void stopThreads() {
        THREADS.shutdownNow();
    }

    @Inject DynamicTableRegistry registry;
    @Inject ManagedIndex indexes;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private String table;

    private String buildKey() {
        return "index-build:connector." + table;
    }
    private UUID connector;

    private void tableWithAConnector() {
        table = "t_drop2337_" + System.nanoTime();
        connector = UUID.randomUUID();
        exec("CREATE TABLE connector." + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, num text)");
        exec("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + connector + "', 1, 'drop2337-"
            + System.nanoTime() + "', 'csv-file')");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (1, 'm-" + table + "', 'connector', '" + table + "', '{}'::jsonb, '" + connector + "')");
    }

    @Test
    void aDeleteWaitsForAnIndexBuildInFlightThenDropsTheTable() throws Exception {
        tableWithAConnector();
        exec("CREATE INDEX drop2337_in_flight ON connector." + table + " (num)");
        CompletableFuture<Void> purge = null;
        try (Connection build = RlsEnforcedPgResource.superuser()) {
            try {
                assertThat(TableLock.tryBuilding(build, "connector", table)).isTrue();
                build.setAutoCommit(false);
                try (Statement st = build.createStatement()) {
                    st.execute("UPDATE pg_catalog.pg_index SET indisvalid = true "
                        + "WHERE indexrelid = 'connector.drop2337_in_flight'::regclass");
                }
                purge = CompletableFuture.runAsync(() -> registry.purgeForConnector(connector), THREADS);
                CompletableFuture<Void> waiting = purge;
                assertThat(catchThrowable(() -> waiting.get(1, SECONDS))).as("the delete is still waiting after a second")
                    .isInstanceOf(TimeoutException.class);
                assertThat(tableExists()).as("the delete waits for the build").isTrue();
                build.commit();
            } finally {
                TableLock.releaseBuilding(build, "connector", table);
            }
            CompletableFuture<Void> done = purge;
            within("the delete, once the build is over", () -> done.get());
        }
        assertThat(tableExists()).as("the delete went through once the build was over").isFalse();
    }

    /**
     * A delete waiting for a build must not hold up the build's own wait for older snapshots: {@code CREATE INDEX
     * CONCURRENTLY} would wait for it, and it for the build's lock. The build is a real one, run under the build key.
     */
    @Test
    void aDeleteWaitingForABuildDoesNotDeadlockWithIt() throws Exception {
        tableWithAConnector();
        CompletableFuture<Void> purge = null;
        try (Connection build = adminDs.getConnection()) {
            try {
                assertThat(TableLock.tryBuilding(build, "connector", table)).isTrue();
                purge = CompletableFuture.runAsync(() -> registry.purgeForConnector(connector), THREADS);
                CompletableFuture<Void> waiting = purge;
                assertThat(catchThrowable(() -> waiting.get(500, MILLISECONDS))).as("the delete waits for the build")
                    .isInstanceOf(TimeoutException.class);
                within("a real CREATE INDEX CONCURRENTLY under the build key, while a delete waits for it", () -> {
                    try (Statement st = build.createStatement()) {
                        st.execute("CREATE INDEX CONCURRENTLY drop2337_real ON connector." + table + " (num)");
                    }
                    return null;
                });
            } finally {
                TableLock.releaseBuilding(build, "connector", table);
            }
            CompletableFuture<Void> done = purge;
            within("the delete, once the build is over", () -> done.get());
        }
        assertThat(tableExists()).isFalse();
    }

    @Test
    void aBuilderLeavesATableAloneWhileADropHoldsIt() throws Exception {
        tableWithAConnector();
        Spec spec = new Spec("connector", table, List.of("tenant_id", "num"));
        try (Connection drop = adminDs.getConnection()) {
            drop.setAutoCommit(false);
            try {
                TableLock.pollBuildsOver(drop, polled -> List.of(new Ref("connector", table)), Duration.ofSeconds(5));
                within("a builder while a drop holds the table", () -> {
                    indexes.ensure(spec);   // returns at once: the next pass builds it
                    return null;
                });
                assertThat(indexes.state(spec)).as("no index while a drop holds the table").isEqualTo(State.PENDING);
                assertThat(LockWaits.advisoryHeld(adminDs, buildKey(), "ShareLock")).as("no shared session lock left behind").isZero();
                assertThat(LockWaits.advisoryHeld(adminDs, spec.buildLockKey(), "ExclusiveLock")).isZero();
            } finally {
                drop.rollback();
            }
        }
        indexes.ensure(spec);
        assertThat(indexes.state(spec)).as("the next pass builds it").isEqualTo(State.VALID);
        assertThat(LockWaits.advisoryHeld(adminDs, buildKey(), "ShareLock")).as("a pooled connection goes back holding nothing").isZero();
        assertThat(LockWaits.advisoryHeld(adminDs, spec.buildLockKey(), "ExclusiveLock")).isZero();
    }

    /**
     * A writer takes the table's lock exclusively (a first write, a hybrid table's {@code ensureTable}) in a transaction
     * that already read: it holds a snapshot, and a {@code CREATE INDEX CONCURRENTLY} waits for it. A build that held the
     * table's lock would make the writer wait for the build and the build for the writer: PostgreSQL ends one with
     * 40P01. The build holds its own key, which no writer takes.
     */
    @Test
    void aWriterTakingTheTableLockDoesNotDeadlockWithABuildInFlight() throws Exception {
        tableWithAConnector();
        Spec spec = new Spec("connector", table, List.of("tenant_id", "num"));
        CompletableFuture<Void> build = null;
        try (Connection writer = adminDs.getConnection()) {
            writer.setAutoCommit(false);
            try {
                Jdbc.queryOne(writer, "TableDropVersusIndexBuildIT.snapshot", "SELECT count(*) FROM connector." + table,
                    ps -> { }, rs -> rs.getLong(1));
                build = CompletableFuture.runAsync(() -> {
                    try {
                        indexes.ensure(spec);
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                }, THREADS);
                LockWaits.awaitBlockedBy(adminDs, writer);   // the build is now waiting for the writer's snapshot
                within("the writer's exclusive table lock, with a build waiting for its snapshot", () -> {
                    TableLock.exclusive(writer, "connector", table);
                    return null;
                });
                writer.commit();
            } finally {
                writer.rollback();
            }
        }
        CompletableFuture<Void> done = build;
        within("the build, once the writer is over", () -> done.get());
        assertThat(indexes.state(spec)).isEqualTo(State.VALID);
    }

    @Test
    void aDeleteGivesUpInWordsWhenABuildOutlastsTheWait() throws Exception {
        tableWithAConnector();
        try (Connection build = adminDs.getConnection(); Connection drop = adminDs.getConnection()) {
            try {
                assertThat(TableLock.tryBuilding(build, "connector", table)).isTrue();
                drop.setAutoCommit(false);
                Throwable refused = catchThrowable(() -> TableLock.pollBuildsOver(drop,
                    polled -> List.of(new Ref("connector", table)), Duration.ofMillis(300)));
                assertThat(refused).isInstanceOf(TableLock.BuildRunning.class)
                    .hasMessage("an index build on connector." + table + " is still running; delete the connector again in a moment");
            } finally {
                TableLock.releaseBuilding(build, "connector", table);
            }
        }
    }

    /**
     * Runs {@code call} and fails, with what every backend of this table is doing, when it has not returned in 15 s;
     * the stuck statements are cancelled first, so nothing outlives the test.
     */
    private <T> T within(String what, Callable<T> call) throws Exception {
        Future<T> f = THREADS.submit(call);
        try {
            return f.get(15, SECONDS);
        } catch (TimeoutException e) {
            String waits = LockWaits.describeWaits(adminDs, table);
            LockWaits.cancelStuck(adminDs, table);
            throw new AssertionError(what + " did not return in 15 s. Backends: " + waits);
        }
    }

    private boolean tableExists() {
        return Jdbc.exists(adminDs, "TableDropVersusIndexBuildIT.exists", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, "connector." + table));
    }

    private void exec(String sql) {
        Jdbc.update(adminDs, "TableDropVersusIndexBuildIT.exec", sql, ps -> { });
    }
}
