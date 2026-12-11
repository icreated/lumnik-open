package io.lumnik.hub.sql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

/**
 * The two advisory locks of one table, each keyed by its raw {@code schema.table} (#1186, #2337).
 *
 * <p><b>The table key</b> ({@code schema.table}, {@link #exclusive}, {@link #shared}): what a table's first write, a
 * hybrid write and a table drop agree on. A write holds it shared, a first write or a drop exclusive. Nothing that holds
 * it waits on an index build, so no cycle can form through it: a {@code CREATE INDEX CONCURRENTLY} waits for every
 * snapshot older than its own, a writer's included.
 *
 * <p><b>The build key</b> ({@code index-build:schema.table}, {@link #tryBuilding}): what an index builder holds shared for
 * its whole pass. A drop first <em>polls</em> it exclusive ({@link #pollBuildsOver}), which waits for the builds to end
 * and keeps new ones out, and only then takes the table key the blocking way. Writers never touch the build key, so a
 * build never waits on one and a writer never waits on a build. A drop never lands in the window where a build commits
 * its last catalog row (« tuple concurrently updated »).
 */
public final class TableLock {

    private TableLock() { }

    /** Exclusive on the table key, until the transaction ends. Blocks. */
    public static void exclusive(Connection c, String schema, String table) throws SQLException {
        call(c, "pg_advisory_xact_lock", tableKey(schema, table), false);
    }

    /** Shared on the table key, held by the session: pair it with {@link #releaseShared} in a {@code finally}, a pooled connection keeps it otherwise. */
    public static void shared(Connection c, String schema, String table) throws SQLException {
        call(c, "pg_advisory_lock_shared", tableKey(schema, table), false);
    }

    public static void releaseShared(Connection c, String schema, String table) throws SQLException {
        call(c, "pg_advisory_unlock_shared", tableKey(schema, table), true);
    }

    /**
     * Shared on the build key, without waiting, held by the session: false when a drop holds it. Pair a true with
     * {@link #releaseBuilding} in a {@code finally}.
     */
    public static boolean tryBuilding(Connection c, String schema, String table) throws SQLException {
        return call(c, "pg_try_advisory_lock_shared", buildKey(schema, table), true);
    }

    public static void releaseBuilding(Connection c, String schema, String table) throws SQLException {
        call(c, "pg_advisory_unlock_shared", buildKey(schema, table), true);
    }

    /** A table to lock, by its raw names. */
    public record Ref(String schema, String table) { }

    /** What a poll reads, in the transaction it is about to try: the tables to lock. */
    @FunctionalInterface
    public interface Tables {
        List<Ref> read(Connection c) throws SQLException;
    }

    /** A build on a table was still running when the wait for it ran out: words for the caller, nothing was changed. */
    public static final class BuildRunning extends IllegalStateException {
        public BuildRunning(String schema, String table) {
            super("an index build on " + schema + "." + table + " is still running; delete the connector again in a moment");
        }
    }

    /**
     * Exclusive on the build key of every table {@code tables} names, until the transaction ends, taken by polling
     * {@code pg_try_advisory_xact_lock}, all or none per attempt: it returns once no build is running on any of them,
     * and none starts until the transaction ends. A failed attempt <em>ends the transaction</em>, then sleeps: a
     * transaction that is idle after a {@code SELECT} still holds a snapshot, and {@code CREATE INDEX CONCURRENTLY}
     * waits for older snapshots, so waiting inside the transaction would hold the build up, and the build the wait
     * (#2337). Call it as the first thing of the transaction: nothing written before it survives a failed attempt.
     *
     * @throws BuildRunning when {@code wait} has passed and a build is still running
     * @throws SQLException when the thread is interrupted while it waits (the interrupt flag stays set)
     */
    public static void pollBuildsOver(Connection c, Tables tables, Duration wait) throws SQLException {
        long giveUp = System.nanoTime() + wait.toNanos();
        long pause = FIRST_PAUSE_MS;
        Ref busy;
        while ((busy = firstBusy(c, tables.read(c))) != null) {
            c.rollback();
            if (System.nanoTime() - giveUp >= 0) throw new BuildRunning(busy.schema(), busy.table());
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("interrupted while waiting for an index build to end", e);
            }
            pause = Math.min(pause * 2, MAX_PAUSE_MS);
        }
    }

    private static final long FIRST_PAUSE_MS = 50;
    private static final long MAX_PAUSE_MS = 1000;

    /** The first table whose build key is not free; none when every one is now held. */
    private static Ref firstBusy(Connection c, List<Ref> refs) throws SQLException {
        for (Ref r : refs) {
            if (!call(c, "pg_try_advisory_xact_lock", buildKey(r.schema(), r.table()), true)) return r;
        }
        return null;
    }

    /** The one statement every operation runs: {@code function(hashtextextended(key, 0))}; {@code answers} reads its boolean. */
    private static boolean call(Connection c, String function, String key, boolean answers) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + function + "(hashtextextended(?, 0))")) {
            ps.setString(1, key);
            if (!answers) {   // a void function
                ps.execute();
                return true;
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private static String tableKey(String schema, String table) {
        return schema + "." + table;
    }

    private static String buildKey(String schema, String table) {
        return "index-build:" + tableKey(schema, table);
    }
}
