package io.lumnik.hub.testsupport;

import io.lumnik.common.sql.Jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/**
 * A move of a table out of its scope, tried while {@code writing} is between its check of the scope and its commit
 * (#2761). {@code writing} is stopped there by {@code obstacle}, a lock the test holds that it needs next; the move is
 * then tried with a short lock timeout.
 */
public final class ScopeMove {

    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private ScopeMove() {}

    /** Whether the move had to wait for {@code writing}'s commit: false when it was committed under it. */
    public static boolean waits(DataSource admin, String obstacle, Runnable writing, Jdbc.TxBody move) throws Exception {
        CompletableFuture<?>[] running = new CompletableFuture<?>[1];
        boolean waited = Jdbc.transaction(admin, "ScopeMove.obstacle", (Jdbc.TxFunction<Boolean>) c -> {
            execute(c, obstacle);
            running[0] = CompletableFuture.runAsync(writing, TestThreads.OWN);
            LockWaits.awaitBlockedBy(admin, c);
            try {
                Jdbc.transaction(admin, "ScopeMove.move", m -> {
                    execute(m, "SET LOCAL lock_timeout = '500ms'");
                    move.run(m);
                });
                return false;
            } catch (RuntimeException refused) {
                if (LOCK_NOT_AVAILABLE.equals(Jdbc.sqlStateOf(refused))) return true;
                throw refused;
            }
        });
        running[0].get(30, TimeUnit.SECONDS);
        return waited;
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (var st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
