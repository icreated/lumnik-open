package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DDL takes precedence over a metric build (#2156). A build holds {@code ACCESS SHARE} on the compute view, the
 * entity's view and its {@code t_*} tables for its whole run; an entity apply or delete, a {@code dropOver} or a
 * {@code reshape} waiting behind it for an exclusive lock would make PostgreSQL queue every later reader of them. The
 * build is derived and replayable, so it yields: while it runs, a watch looks about every second whether a backend
 * waiting for a lock ({@code pg_locks}, {@code NOT granted}) has the build among its {@code pg_blocking_pids()}, and if
 * one does, cancels the build's query ({@code pg_cancel_backend}, never {@code pg_terminate_backend}). The waiters are
 * read from {@code pg_locks}, which every role sees whole, never from {@code pg_stat_activity.wait_event_type}, which
 * reads null for another role's backend, as a DDL's on {@code lumnik_admin} is.
 *
 * <p><b>Only that build's query.</b> A pooled connection outlives the build, so the pid and {@code backend_start} alone
 * would also match the connection's next user: the one statement that cancels re-checks, in its {@code WHERE}, the
 * recorded pid, {@code backend_start}, the build's own {@code application_name} (a fresh token, set local to the
 * build's transaction, gone with it) and {@code state = 'active'}.
 *
 * <p><b>Privilege.</b> Each look borrows a {@code default}-pool connection, as {@code lumnik_app}, the build's own
 * role, and gives it back: a role may signal its own backends without {@code pg_signal_backend}. It sees every
 * backend's pid in {@code pg_stat_activity} (another role's state and query read null, which nothing here needs), and
 * {@code pg_locks} and {@code pg_blocking_pids} ask no privilege. {@code 02-extensions.sql} takes
 * {@code pg_stat_activity} and {@code pg_cancel_backend} from {@code PUBLIC} and gives them back to {@code lumnik_app};
 * nothing is granted here.
 *
 * <p><b>Safe when it fails.</b> A look that cannot get its connection logs a warning and is skipped; a look whose
 * statement fails logs a warning and stops the watch: the build runs on, bounded by its statement timeout, which bounds
 * the DDL's wait too. Its failure never fails the build. A look's statement runs under a query timeout of
 * {@value #LOOK_TIMEOUT_SECONDS} s, so {@link Watch#close()}, which waits for a look in flight, waits a bounded time.
 */
@ApplicationScoped
public class BuildWatchdog {

    private static final Logger LOG = Logger.getLogger(BuildWatchdog.class);

    /**
     * Cancels the build's query when, and only when, it still runs and a waiting backend is blocked by it:
     * {@code pg_blocking_pids} is asked of the waiting pids only.
     */
    static final String CANCEL = "SELECT pg_cancel_backend(a.pid) FROM pg_stat_activity a WHERE a.pid = ? "
        + "AND a.backend_start = ? AND a.application_name = ? AND a.state = 'active' AND EXISTS (SELECT 1 "
        + "FROM (SELECT DISTINCT pid FROM pg_locks WHERE NOT granted) w WHERE ? = ANY (pg_blocking_pids(w.pid)))";

    /** A look's own bound: its statement is cancelled past it, and the watch stops. */
    static final int LOOK_TIMEOUT_SECONDS = 5;

    @Inject AgroalDataSource defaultDs;

    /**
     * How long between two looks. Package-visible for tests: most shorten it on an instance of their own; the
     * delete-deadlock IT lengthens it on the live bean for one test (restored in {@code finally}), so the deadlock
     * detector, not the watchdog, decides the race it pins.
     */
    Duration interval = Duration.ofSeconds(1);

    /** The watches whose thread has not ended yet. */
    private final AtomicInteger running = new AtomicInteger();

    /**
     * Starts watching the build running as {@code token} on backend {@code pid}, started at {@code backendStart}.
     * {@link Watch#close()} stops the watch and waits for it to end: called before the build's transaction ends, no
     * cancellation reaches the connection's next user.
     */
    public Watch watch(long pid, OffsetDateTime backendStart, String token) {
        Watch watch = new Watch();
        watch.thread = Thread.ofVirtual().name("metric-build-watchdog").start(() -> run(watch, pid, backendStart, token));
        return watch;
    }

    private void run(Watch watch, long pid, OffsetDateTime backendStart, String token) {
        running.incrementAndGet();
        try {
            while (!watch.stop.await(interval.toMillis(), TimeUnit.MILLISECONDS)) {
                // kept looking after a cancellation: one landing between two statements is dropped by the server
                try (Connection c = connection(token)) {
                    if (c != null && cancel(c, pid, backendStart, token)) watch.cancelled = true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warnf(e, "metric build %s: the watchdog stopped, the build runs on to its statement timeout", token);
        } finally {
            running.decrementAndGet();
        }
    }

    /** A pooled connection for one look, or {@code null}: that look is skipped, the next one tries again. */
    private Connection connection(String token) {
        try {
            return defaultDs.getConnection();
        } catch (SQLException e) {
            LOG.warnf(e, "metric build %s: the watchdog skipped a look, no connection", token);
            return null;
        }
    }

    /** One look: true when it cancelled the build's query. Package-visible for a test that counts the looks. */
    boolean cancel(Connection c, long pid, OffsetDateTime backendStart, String token) throws Exception {
        return Jdbc.queryOne(c, "BuildWatchdog.cancel", CANCEL, ps -> {
            ps.setQueryTimeout(LOOK_TIMEOUT_SECONDS);
            ps.setLong(1, pid);
            ps.setObject(2, backendStart);
            ps.setString(3, token);
            ps.setLong(4, pid);
        }, rs -> rs.getBoolean(1)).orElse(false);
    }

    /** How many watches have not ended yet. */
    int running() {
        return running.get();
    }

    /** One build's watch. */
    public static final class Watch implements AutoCloseable {

        private final CountDownLatch stop = new CountDownLatch(1);
        private volatile boolean cancelled;
        private Thread thread;

        private Watch() {
        }

        /** Whether this watch cancelled the build's query: read after {@link #close()}, which makes it final. */
        public boolean cancelled() {
            return cancelled;
        }

        /** Stops the watch and waits for its thread to end, a look in flight included. Idempotent. */
        @Override
        public void close() {
            stop.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    thread.join();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
