package io.lumnik.hub.process.watch;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.process.watch.WatchTransition.Watch;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A metric watch and its subject rows (V108, #2211), on the caller's connection and in its transaction: the evaluation
 * writes its decisions and its observation together, or neither. Every statement names the tenant, whatever pool the
 * caller runs on; on {@code default} the policy enforces it too.
 */
public final class ProcessWatchStore {

    private static final String WATCH = "state, reason, fingerprint, baseline_generation, baseline_cause, "
        + "last_generation, last_request_seq";

    private static final String UPSERT_ROW = "INSERT INTO core.process_watch_subject "
        + "(process_id, tenant_id, subject_digest, subject, state, last_outside_generation) "
        + "VALUES (?, ?, ?, ?::jsonb, ?, ?) "
        + "ON CONFLICT (process_id, subject_digest) DO UPDATE SET state = EXCLUDED.state, "
        + "last_outside_generation = EXCLUDED.last_outside_generation";

    private static final String DELETE_ROW =
        "DELETE FROM core.process_watch_subject WHERE tenant_id = ? AND process_id = ? AND subject_digest = ?";

    private ProcessWatchStore() {}

    /**
     * The watch, locked for this transaction: evaluations, baselines and re-applies of one watch take turns. Empty, and
     * nothing locked, when the Process has no watch yet: its first one is written by the Process apply, which holds the
     * Process's own row for that transaction.
     */
    public static Optional<Watch> lock(Connection c, long tenant, UUID process) {
        return Jdbc.queryOne(c, "ProcessWatchStore.lock", "SELECT " + WATCH + " FROM core.process_watch "
                + "WHERE tenant_id = ? AND process_id = ? FOR UPDATE", watch(tenant, process),
            rs -> watchAt(rs, 1));
    }

    /** Every watch of the tenant by its Process, read without a lock: what {@code lm process list} shows (#2212). */
    public static Map<UUID, Watch> states(Connection c, long tenant) {
        Map<UUID, Watch> states = new HashMap<>();
        Jdbc.query(c, "ProcessWatchStore.states", "SELECT process_id, " + WATCH + " FROM core.process_watch "
            + "WHERE tenant_id = ?", ps -> ps.setLong(1, tenant),
            rs -> states.put(rs.getObject(1, UUID.class), watchAt(rs, 2)));
        return states;
    }

    /** The watch whose columns, in {@link #WATCH}'s order, start at {@code first}. */
    private static Watch watchAt(ResultSet rs, int first) throws SQLException {
        return new Watch(Watch.State.valueOf(rs.getString(first)), rs.getString(first + 1),
            WatchFingerprint.parse(rs.getString(first + 2)), rs.getObject(first + 3, Long.class),
            rs.getString(first + 4), rs.getObject(first + 5, Long.class), rs.getObject(first + 6, Long.class));
    }

    /** Writes the watch; the recheck obligation is left as it is ({@link #requireRecheck}, {@link #rechecked}). */
    public static void save(Connection c, long tenant, UUID process, Watch w) {
        Jdbc.update(c, "ProcessWatchStore.save", "INSERT INTO core.process_watch (process_id, tenant_id, " + WATCH
                + ") VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?) ON CONFLICT (process_id, tenant_id) DO UPDATE SET "
                + "state = EXCLUDED.state, reason = EXCLUDED.reason, fingerprint = EXCLUDED.fingerprint, "
                + "baseline_generation = EXCLUDED.baseline_generation, baseline_cause = EXCLUDED.baseline_cause, "
                + "last_generation = EXCLUDED.last_generation, last_request_seq = EXCLUDED.last_request_seq, "
                + "updated_at = now()",
            ps -> {
                ps.setObject(1, process);
                ps.setLong(2, tenant);
                ps.setString(3, w.state().name());
                ps.setString(4, w.reason());
                ps.setString(5, w.fingerprint().text());
                ps.setObject(6, w.baselineGeneration(), Types.BIGINT);
                ps.setString(7, w.baselineCause());
                ps.setObject(8, w.lastGeneration(), Types.BIGINT);
                ps.setObject(9, w.lastRequestSeq(), Types.BIGINT);
            });
    }

    /** The watch's rows by subject digest: the subjects inside, unknown since the baseline, or bridged. */
    public static Map<String, Row> rows(Connection c, long tenant, UUID process) {
        Map<String, Row> rows = new HashMap<>();
        // filled as the rows are read: a watch can hold as many rows as its metric has groups
        Jdbc.query(c, "ProcessWatchStore.rows", "SELECT subject_digest, state, last_outside_generation "
                + "FROM core.process_watch_subject WHERE tenant_id = ? AND process_id = ?", watch(tenant, process),
            rs -> rows.put(rs.getString(1), new Row(Row.State.valueOf(rs.getString(2)), rs.getObject(3, Long.class))));
        return rows;
    }

    /**
     * One batch per statement: an upsert for every {@code Put} and {@code Enter} (its row becomes
     * {@code INSIDE(enteredSince)}), a delete for every {@code Delete}. The order between the two kinds does not
     * matter: a generation changes each subject once. The changes are held until the batch runs: a caller folding a
     * large generation hands them over a few thousand at a time, in its one transaction.
     */
    public static void apply(Connection c, long tenant, UUID process, List<Change> changes) {
        try (PreparedStatement upsert = c.prepareStatement(UPSERT_ROW);
             PreparedStatement delete = c.prepareStatement(DELETE_ROW)) {
            for (Change change : changes) {
                switch (change) {
                    case Change.Put p -> upsert(upsert, tenant, process, p.subject(), p.row());
                    case Change.Enter e ->
                        upsert(upsert, tenant, process, e.subject(), new Row(Row.State.INSIDE, e.enteredSince()));
                    case Change.Delete d -> {
                        delete.setLong(1, tenant);
                        delete.setObject(2, process);
                        delete.setString(3, d.digest());
                        delete.addBatch();
                    }
                }
            }
            upsert.executeBatch();
            delete.executeBatch();
        } catch (SQLException e) {
            throw new IllegalStateException(Jdbc.failureText("ProcessWatchStore.apply", e), e);
        }
    }

    private static void upsert(PreparedStatement ps, long tenant, UUID process, WatchSubject s, Row row)
            throws SQLException {
        ps.setObject(1, process);
        ps.setLong(2, tenant);
        ps.setString(3, s.digest());
        ps.setString(4, s.canonical());
        ps.setString(5, row.state().name());
        ps.setObject(6, row.lastOutsideGeneration(), Types.BIGINT);
        ps.addBatch();
    }

    /**
     * The watch and its rows, gone: a Process applied again on a table watches no metric any more, and its rows would be
     * a stale baseline if it came back to one (#2212 review).
     */
    public static void drop(Connection c, long tenant, UUID process) {
        Jdbc.update(c, "ProcessWatchStore.drop", "DELETE FROM core.process_watch WHERE tenant_id = ? AND process_id = ?",
            watch(tenant, process));   // its subject rows cascade
    }

    /** Every subject row of the watch: a new baseline's first write. */
    public static void clear(Connection c, long tenant, UUID process) {
        Jdbc.update(c, "ProcessWatchStore.clear",
            "DELETE FROM core.process_watch_subject WHERE tenant_id = ? AND process_id = ?", watch(tenant, process));
    }

    /** The durable recheck obligation (spec §8), written with the baseline it follows; a sweep takes it if needed. */
    public static void requireRecheck(Connection c, long tenant, UUID process) {
        // an obligation with no watch to carry it would be lost without a word
        if (recheckDue(c, tenant, process, "now()") == 0)
            throw new IllegalStateException("a recheck needs its watch, written first in the same transaction");
    }

    /** Ends the obligation, in the transaction of the evaluation that completed it. */
    public static void rechecked(Connection c, long tenant, UUID process) {
        // most evaluations answer no obligation: no write for them
        Jdbc.update(c, "ProcessWatchStore.rechecked", "UPDATE core.process_watch SET recheck_due_at = NULL, "
            + "updated_at = now() WHERE tenant_id = ? AND process_id = ? AND recheck_due_at IS NOT NULL",
            watch(tenant, process));
    }

    /** A recheck that failed: due again in five minutes, so a broken Process does not spin the sweep (#2212). */
    public static void deferRecheck(Connection c, long tenant, UUID process) {
        recheckDue(c, tenant, process, "now() + interval '5 minutes'");
    }

    /**
     * A change to {@code metric} that published nothing — an invalidation, {@code materialize: false}, a tenant leaving
     * its universe, a delete — leaves its watchers with no event to be evaluated on: each enabled one is due for a
     * recheck now, and its next evaluation suspends it if it no longer fits (#2212, spec §6). Cross-tenant by design: a
     * metric's name is the hub's, whichever tenant reads it. Never a refusal: the metric's door only marks. A watch an
     * evaluation holds at that moment is marked once that evaluation commits: the door waits for it, never longer.
     */
    public static void recheckWatchersOf(Connection c, String metric) {
        Jdbc.update(c, "ProcessWatchStore.recheckWatchersOf", "UPDATE core.process_watch w SET recheck_due_at = now(), "
            + "updated_at = now() FROM core.process_manifest m WHERE m.id = w.process_id AND m.tenant_id = w.tenant_id "
            + "AND m.enabled AND m.on_metric = ?", ps -> ps.setString(1, metric));
    }

    private static int recheckDue(Connection c, long tenant, UUID process, String due) {
        return Jdbc.update(c, "ProcessWatchStore.recheckDue", "UPDATE core.process_watch SET recheck_due_at = " + due
            + ", updated_at = now() WHERE tenant_id = ? AND process_id = ?", watch(tenant, process));
    }

    /** The binder of every {@code WHERE tenant_id = ? AND process_id = ?}. */
    private static Jdbc.Binder watch(long tenant, UUID process) {
        return ps -> {
            ps.setLong(1, tenant);
            ps.setObject(2, process);
        };
    }
}
