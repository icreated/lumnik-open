package io.lumnik.hub.testsupport;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.sql.TableLock;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * #2531: a test's cleanup drops its tables as a connector delete does, never under an index build. A builder holds the
 * table's build key for its whole pass ({@code IndexBuilds.guarded}); a bare DROP during a {@code CREATE INDEX
 * CONCURRENTLY} deadlocks with it, or fails with « tuple concurrently updated ».
 */
@QuarkusTest
class TestTablesIT {

    private static final String TABLE = "t_tt_held";

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void aDropWaitsForTheBuildOnItsTableThenDrops() throws Exception {
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
        execSql(adminDs, "CREATE TABLE connector." + TABLE + " (tenant_id bigint NOT NULL)");
        CompletableFuture<Void> drop;
        try (Connection builder = adminDs.getConnection()) {
            assertThat(TableLock.tryBuilding(builder, "connector", TABLE)).isTrue();   // a build pass on the table
            try {
                drop = CompletableFuture.runAsync(() -> TestTables.dropHeld(adminDs, "connector", TABLE),
                    TestThreads.OWN);
                Thread.sleep(1_000);
                assertThat(drop).as("the drop waits while the build runs").isNotDone();
                assertThat(exists()).isTrue();
            } finally {
                TableLock.releaseBuilding(builder, "connector", TABLE);
            }
        }
        drop.get(30, TimeUnit.SECONDS);
        assertThat(exists()).isFalse();
    }

    private boolean exists() {
        return scalar(adminDs, "SELECT count(*) FROM pg_tables WHERE schemaname = 'connector' AND tablename = '" + TABLE + "'") == 1;
    }
}
