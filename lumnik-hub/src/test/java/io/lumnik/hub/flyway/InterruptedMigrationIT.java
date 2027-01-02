package io.lumnik.hub.flyway;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.EventItSupport;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2900: a hub stopped during a long migration leaves its statement running in PostgreSQL, which sees nothing of it until
 * the statement ends. The next start runs the same migration beside it: the two met on the same rows, and the hub died on
 * {@code deadlock detected}.
 */
@QuarkusTest
class InterruptedMigrationIT {

    private static final List<String> LOCATIONS = List.of("classpath:migration-2900");

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @ConfigProperty(name = "quarkus.datasource.\"admin\".username") String user;
    @ConfigProperty(name = "quarkus.datasource.\"admin\".password") String password;

    /** The connections it gave, so that a hub's sudden end can be played: every socket closed, no goodbye. */
    private final class Hub extends PGSimpleDataSource {
        final transient ConcurrentLinkedQueue<Connection> open = new ConcurrentLinkedQueue<>();

        Hub() throws SQLException {
            try (Connection c = adminDs.getConnection()) {
                setUrl(c.getMetaData().getURL());
            }
            setUser(user);
            setPassword(password);
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection c = super.getConnection();
            open.add(c);
            return c;
        }

        void stop() throws SQLException {
            for (Connection c : open) c.abort(Runnable::run);
        }
    }

    @BeforeEach
    @AfterEach
    void dropTheSchema() {
        EventItSupport.execSql(adminDs, "DROP SCHEMA IF EXISTS mig2900 CASCADE");
    }

    /** Flyway looks for its migrations with the class loader of the thread it runs on: this test's. */
    private static CompletableFuture<?> start(Hub hub) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return CompletableFuture.runAsync(() -> {
            Thread.currentThread().setContextClassLoader(loader);
            PlatformFlywayRunner.migration(hub, "mig2900", LOCATIONS).migrate();
        }, TestThreads.OWN);
    }

    private long passes() {
        return Jdbc.queryOne(adminDs, "passes", "SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM mig2900.passes", ps -> { },
            rs -> rs.getLong(1)).orElseThrow();
    }

    @Test
    void theNextStartWaitsForTheMigrationAnEarlierOneLeftRunning() throws Exception {
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            Jdbc.queryOne(held, "hold", "SELECT pg_advisory_xact_lock(2900)", ps -> { }, rs -> true);
            Hub first = new Hub();
            CompletableFuture<?> interrupted = start(first);
            int left = LockWaits.awaitBlockedBy(adminDs, held);
            first.stop();
            assertThatThrownBy(() -> interrupted.get(30, TimeUnit.SECONDS)).as("the hub stopped").isNotNull();

            CompletableFuture<?> next = start(new Hub());
            LockWaits.awaitBlockedBy(adminDs, left);   // the statement PostgreSQL still runs for a client that is gone

            assertThat(passes()).as("the next start runs nothing beside it").isEqualTo(1);
            assertThat(next).isNotDone();
            held.commit();
            next.get(30, TimeUnit.SECONDS);
        }

        assertThat(Jdbc.query(adminDs, "rows", "SELECT changed FROM mig2900.shared ORDER BY id", ps -> { }, rs -> rs.getInt(1)))
            .as("the one left running wrote nothing, the next one did it all").containsExactly(1, 1);
        assertThat(passes()).isEqualTo(2);
    }
}
