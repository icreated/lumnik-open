package io.lumnik.hub.testsupport;

import io.lumnik.common.sql.Jdbc;

import java.sql.Connection;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/** Waiting, in a test, for a session to wait on another's locks: the proof that a lock serialises two steps. */
public final class LockWaits {

  private LockWaits() {
  }

  /** The session waiting on {@code holder}'s locks, once there is one; 30 seconds at most. */
  public static int awaitBlockedBy(DataSource ds, Connection holder) throws InterruptedException {
    return awaitBlockedBy(ds, Jdbc.queryOne(holder, "pid", "SELECT pg_backend_pid()", ps -> {}, rs -> rs.getInt(1)).orElseThrow());
  }

  /** {@link #awaitBlockedBy(DataSource, Connection)} for a session known by its {@code pid} only. */
  public static int awaitBlockedBy(DataSource ds, int pid) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (true) {
      Optional<Integer> waiting = Jdbc.queryOne(ds, "blocked", "SELECT pid FROM pg_locks "
          + "WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid)) LIMIT 1", ps -> ps.setInt(1, pid), rs -> rs.getInt(1));
      if (waiting.isPresent()) return waiting.get();
      if (System.nanoTime() > deadline) throw new AssertionError("no session waited on the holder");
      Thread.sleep(50);
    }
  }

  /**
   * Until a session waits on a lock, its statement naming {@code table} — that name whole, not a longer one it begins;
   * 30 seconds at most. For a holder the test does not have the connection of: a request of the hub's own.
   */
  public static void awaitWaiterOn(DataSource ds, String table) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    String named = table.replace(".", "\\.") + "\\M";
    while (Jdbc.queryOne(ds, "LockWaits.waiterOn", "SELECT count(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() "
        + "AND datname = current_database() AND wait_event_type = 'Lock' AND query ~ ?",
        ps -> ps.setString(1, named), rs -> rs.getLong(1)).orElseThrow() == 0) {
      if (System.nanoTime() > deadline)
        throw new AssertionError("no session waited on a lock of " + table + " within 30 s: " + describeWaits(ds, table));
      Thread.sleep(50);
    }
  }

  /** An advisory lock taken as {@code hashtextextended(key, 0)}: its bigint splits into {@code classid} (high half) and {@code objid} (low half). Two binds, both the key. */
  private static final String ON_KEY = "locktype = 'advisory' AND objsubid = 1 "
      + "AND classid::bigint = (hashtextextended(?, 0) >> 32) & 4294967295 "
      + "AND objid::bigint = hashtextextended(?, 0) & 4294967295";

  private static long advisoryCount(DataSource ds, String key, String granted) {
    return Jdbc.queryOne(ds, "LockWaits.advisoryCount", "SELECT count(*) FROM pg_catalog.pg_locks WHERE " + granted
        + " AND " + ON_KEY, ps -> {
          ps.setString(1, key);
          ps.setString(2, key);
        }, rs -> rs.getLong(1)).orElseThrow();
  }

  /** Until {@code n} sessions wait for the advisory lock of {@code key}; 30 seconds at most. A session that never asks for it never appears, and fails here. */
  public static void awaitAdvisoryWaiters(DataSource ds, String key, int n) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (advisoryCount(ds, key, "NOT granted") < n) {
      if (System.nanoTime() > deadline)
        throw new AssertionError(n + " session(s) never waited on the advisory lock " + key + " within 30 s");
      Thread.sleep(20);
    }
  }

  /**
   * Until a session waits on one that is itself waiting for the advisory lock of {@code key}: a request of the hub's own
   * queued behind a transaction the test holds. Read from {@code pg_locks}, which every role sees whole, where
   * {@code pg_stat_activity} hides another role's statements. 30 seconds at most.
   */
  public static void awaitWaiterOnAdvisoryWaiter(DataSource ds, String key) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (Jdbc.queryOne(ds, "LockWaits.waiterOnAdvisoryWaiter", "SELECT count(*) FROM pg_catalog.pg_locks w WHERE NOT w.granted "
        + "AND EXISTS (SELECT 1 FROM pg_catalog.pg_locks pg_locks WHERE NOT granted AND " + ON_KEY
        + " AND pg_locks.pid = ANY(pg_blocking_pids(w.pid)))", ps -> {
          ps.setString(1, key);
          ps.setString(2, key);
        }, rs -> rs.getLong(1)).orElseThrow() == 0) {
      if (System.nanoTime() > deadline)
        throw new AssertionError("no session waited on the one waiting for the advisory lock " + key + " within 30 s");
      Thread.sleep(20);
    }
  }

  /** How many sessions hold the advisory lock of {@code key} in {@code mode} ({@code ShareLock}, {@code ExclusiveLock}): zero once a pooled connection is back. */
  public static long advisoryHeld(DataSource ds, String key, String mode) {
    return advisoryCount(ds, key, "granted AND mode = '" + mode + "'");
  }

  /** The backends of this database that touch {@code table} or an advisory lock; bind {@code table} once. */
  private static final String BACKENDS_OF = "pid <> pg_backend_pid() AND datname = current_database() "
      + "AND (query LIKE '%' || ? || '%' OR query LIKE '%advisory%')";

  /** What every backend of {@code table} is doing: for the message of a call that did not return. */
  public static String describeWaits(DataSource ds, String table) {
    return Jdbc.query(ds, "LockWaits.describe", "SELECT pid || ' ' || state || ' ' || coalesce(wait_event_type || '/' "
        + "|| wait_event, '-') || ' ' || left(query, 90) FROM pg_stat_activity WHERE " + BACKENDS_OF,
        ps -> ps.setString(1, table), rs -> rs.getString(1)).toString();
  }

  /** Cancels the statements of {@link #describeWaits} that are running, so nothing outlives a failed test. */
  public static void cancelStuck(DataSource ds, String table) {
    Jdbc.query(ds, "LockWaits.cancel", "SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE " + BACKENDS_OF
        + " AND state = 'active'", ps -> ps.setString(1, table), rs -> rs.getBoolean(1));
  }
}
