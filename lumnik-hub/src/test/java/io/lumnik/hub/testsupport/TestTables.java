package io.lumnik.hub.testsupport;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.sql.TableLock;
import io.lumnik.hub.sql.TableLock.Ref;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * A test's DDL on hub tables, taken as a connector delete takes it (#2329, #2337, #2531). An earlier apply may leave a
 * {@code CREATE INDEX CONCURRENTLY} running in the background on a table (a row Process's match index, built on apply and
 * by the reconciler's pass): a DROP TABLE during its build deadlocks with it, one during its last transaction fails with
 * « tuple concurrently updated ». The builders hold the table's build key shared for the whole pass
 * ({@code IndexBuilds.guarded}), so the DDL here waits for a build in flight, and a build that starts meanwhile gives up
 * until its next pass.
 */
public final class TestTables {

    private TestTables() { }

    /** {@code DROP TABLE IF EXISTS} of each table, with every one's build key held. */
    public static void dropHeld(AgroalDataSource adminDs, String schema, String... tables) {
        withTablesHeld(adminDs, schema, List.of(tables),
            () -> Arrays.stream(tables).forEach(t -> execSql(adminDs, "DROP TABLE IF EXISTS " + schema + "." + t)));
    }

    /** {@code ddl}, on connections of its own, while the build keys of {@code tables} are held exclusively. */
    public static void withTablesHeld(AgroalDataSource adminDs, String schema, List<String> tables, Runnable ddl) {
        List<Ref> refs = tables.stream().map(t -> new Ref(schema, t)).toList();
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try {
                TableLock.pollBuildsOver(c, polled -> refs, Duration.ofSeconds(60));
                ddl.run();
            } finally {
                c.rollback();   // nothing is written on this connection: it only holds the locks
            }
        } catch (SQLException e) { throw new RuntimeException(e); }
    }
}
