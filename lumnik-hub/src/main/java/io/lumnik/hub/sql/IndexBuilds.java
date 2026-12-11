package io.lumnik.hub.sql;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;

/**
 * What the hub's background {@code CREATE INDEX CONCURRENTLY} builders share ({@code IngestedAtIndex}, #945;
 * {@link ManagedIndex}, #1838): a session advisory lock that serialises the nodes on one index name, and a
 * digest to keep a name inside PostgreSQL's limit without two names colliding.
 */
public final class IndexBuilds {

    private IndexBuilds() { }

    /** True when this session now holds the lock on {@code name}; false when another node is on it. */
    public static boolean tryLock(Connection c, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_try_advisory_lock(hashtextextended(?, 0))")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    public static void unlock(Connection c, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_unlock(hashtextextended(?, 0))")) {
            ps.setString(1, name);
            ps.execute();
        }
    }

    /**
     * One guarded build pass: {@code body} runs with the table's <em>build key</em> held shared ({@link TableLock}, so a
     * drop of the table waits for the pass, #2337) and the build lock of {@code buildKey} held ({@link #tryLock}); both
     * are released whatever happens, the first even if the other's release fails. A release that fails after a failed
     * body rides on the body's exception as suppressed; it is thrown only when the body succeeded. Returns quietly,
     * without running {@code body}, when a drop holds the table or another node is on the build. A new builder calls this
     * and gets the drop-safety for free. A builder never takes the table key: a writer waiting for it would wait for the
     * build, and the build for the writer's snapshot. The connection must be in autocommit: the locks are the session's.
     */
    public static void guarded(Connection c, String schema, String table, String buildKey, Runnable body) throws SQLException {
        if (!TableLock.tryBuilding(c, schema, table)) return;   // a drop holds the table
        Throwable failure = null;
        try {
            named(c, buildKey, body);
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            release(failure, () -> TableLock.releaseBuilding(c, schema, table));
        }
    }

    private static void named(Connection c, String buildKey, Runnable body) throws SQLException {
        if (!tryLock(c, buildKey)) return;   // another node is on it
        Throwable failure = null;
        try {
            body.run();
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            release(failure, () -> unlock(c, buildKey));
        }
    }

    @FunctionalInterface
    private interface Release {
        void run() throws SQLException;
    }

    /** Runs {@code release}; its failure rides on {@code failure} when there is one, else it is thrown. */
    private static void release(Throwable failure, Release release) throws SQLException {
        try {
            release.run();
        } catch (SQLException e) {
            if (failure == null) throw e;
            failure.addSuppressed(e);
        }
    }

    /** The first 8 bytes of SHA-256, hex-encoded (as {@code Identifiers.digest} does with 5). */
    public static String digest(String raw) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required but unavailable", e);
        }
    }
}
