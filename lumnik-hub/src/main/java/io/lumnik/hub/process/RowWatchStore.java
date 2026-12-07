package io.lumnik.hub.process;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.process.RowEntry.State;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What a Process on rows keeps (V121, #2287), on the caller's connection and in its transaction: its watch (the phase,
 * the fingerprint the baseline was taken under, the baseline's token), a row per subject inside or unknown, and the
 * subjects parked while a baseline runs. Every statement names the tenant, whatever pool the caller runs on; on
 * {@code default} the policy enforces it too.
 */
public final class RowWatchStore {

    public enum Phase { BASELINING, OBSERVING }

    /** A watch; {@code fingerprint} is null for one V121 seeded, which the next apply replaces. */
    public record Watch(Phase phase, String fingerprint, String cause, UUID token) {}

    /** A watch with the id of its Process and the Process's revision now, found by the Process's name. */
    public record Shared(UUID process, Watch watch, long revision) {}

    /** A row watch's phase, and why its baseline last failed (null: it has not). */
    public record Phased(Phase phase, String reason) {}

    /** A subject parked during a baseline, with the first event that touched it (a replay's dedup key). */
    public record Parked(long id, RowSubject subject, long eventId) {}

    private static final String WATCH = "phase, fingerprint, baseline_cause, baseline_token";
    private static final String MINE = " WHERE tenant_id = ? AND process_id = ?";

    private RowWatchStore() {}

    /** The watch, shared for this transaction: a parker's lock, which a flip or a reset waits for (FOR KEY SHARE). */
    public static Optional<Watch> share(Connection c, long tenant, UUID process) {
        return read(c, "RowWatchStore.share", tenant, process, " FOR KEY SHARE");
    }

    /**
     * {@link #share} by the Process's name: what an evaluation reads, the Process's id with it. Empty when the Process
     * has no watch — never after V121 and an apply, which write one.
     */
    public static Optional<Shared> shareByName(Connection c, long tenant, String name) {
        return Jdbc.queryOne(c, "RowWatchStore.shareByName", "SELECT w.phase, w.fingerprint, w.baseline_cause, "
                + "w.baseline_token, w.process_id, p.revision FROM core.process_row_watch w JOIN core.process_manifest p "
                + "ON p.id = w.process_id AND p.tenant_id = w.tenant_id WHERE w.tenant_id = ? AND p.name = ? FOR KEY SHARE OF w",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            }, rs -> new Shared(rs.getObject(5, UUID.class), watch(rs), rs.getLong(6)));
    }

    /** The Process's stored revision, a probe on its primary key: whether a held rule is still the one stored. */
    public static Optional<Long> revision(Connection c, long tenant, UUID process) {
        return Jdbc.queryOne(c, "RowWatchStore.revision", "SELECT revision FROM core.process_manifest WHERE tenant_id = ? "
            + "AND id = ?", ps -> bind(ps, tenant, process), rs -> rs.getLong(1));
    }

    /**
     * Whether a watch's Process is on: a baseline is claimed and renewed for one that is only (#2291), its next enable
     * taking a new one.
     */
    static final String ENABLED = "EXISTS (SELECT 1 FROM core.process_manifest m WHERE m.id = process_id AND m.enabled)";

    /** The Process as stored now, enabled or not: what an evaluation holding an older revision decides with. */
    public static Optional<ProcessManifestStore.StoredProcess> storedProcess(Connection c, long tenant, UUID process) {
        return Jdbc.queryOne(c, "RowWatchStore.storedProcess", "SELECT yaml_text, enabled, revision FROM core.process_manifest "
                + "WHERE tenant_id = ? AND id = ?", ps -> bind(ps, tenant, process),
            rs -> ProcessManifestStore.stored(rs.getString(1), rs.getBoolean(2), rs.getLong(3)));
    }

    /** The id of the tenant's row Process of that name; empty when there is none (or it watches a metric). */
    public static Optional<UUID> rowProcessId(Connection c, long tenant, String name) {
        return Jdbc.queryOne(c, "RowWatchStore.rowProcessId", "SELECT id FROM core.process_manifest WHERE tenant_id = ? "
                + "AND name = ? AND on_metric IS NULL", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            }, rs -> rs.getObject(1, UUID.class));
    }

    /** The watch, locked for this transaction: a flip's or a reset's. */
    public static Optional<Watch> lock(Connection c, long tenant, UUID process) {
        return read(c, "RowWatchStore.lock", tenant, process, " FOR UPDATE");
    }

    private static Optional<Watch> read(Connection c, String label, long tenant, UUID process, String lock) {
        return Jdbc.queryOne(c, label, "SELECT " + WATCH + " FROM core.process_row_watch" + MINE + lock,
            ps -> bind(ps, tenant, process), RowWatchStore::watch);
    }

    private static Watch watch(ResultSet rs) throws SQLException {
        return new Watch(Phase.valueOf(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getObject(4, UUID.class));
    }

    /**
     * A new baseline for every row Process watching {@code view}, of {@code tenant} or of every tenant when null (#2288):
     * what the view returns changed under them (an Entity's metric join, a joined metric's definition), so what was
     * inside is judged again, silently. Each keeps its fingerprint: its own rule did not change.
     */
    public static void resetAllOn(Connection c, Long tenant, String view, String cause) {
        record Watching(long tenant, UUID process, String fingerprint) {}
        List<Watching> watching = Jdbc.query(c, "RowWatchStore.watchingView", "SELECT w.tenant_id, w.process_id, "
                + "w.fingerprint FROM core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id "
                + "AND m.tenant_id = w.tenant_id WHERE m.on_table = ? AND (?::bigint IS NULL OR w.tenant_id = ?::bigint) "
                // the names' bytes, as a batch shares them (RowEntryWriter.evaluate): a collation would order 'ree-z'
                // after 'reea', Java before
                + "ORDER BY w.tenant_id, m.name COLLATE \"C\" FOR UPDATE OF w", ps -> {
                ps.setString(1, view);
                ps.setObject(2, tenant);
                ps.setObject(3, tenant);
            }, rs -> new Watching(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3)));
        for (Watching w : watching) reset(c, w.tenant(), w.process(), w.fingerprint(), cause);
    }

    /**
     * Starts a new baseline: a new token, {@code BASELINING}, no lease; the subjects and the parked rows forgotten —
     * every write before the reset is in the new baseline's read. Returns the token.
     */
    public static UUID reset(Connection c, long tenant, UUID process, String fingerprint, String cause) {
        UUID token = UUID.randomUUID();
        Jdbc.update(c, "RowWatchStore.reset", "INSERT INTO core.process_row_watch (process_id, tenant_id, " + WATCH
                + ") VALUES (?, ?, 'BASELINING', ?, ?, ?) ON CONFLICT (process_id, tenant_id) DO UPDATE SET "
                + "phase = 'BASELINING', fingerprint = EXCLUDED.fingerprint, baseline_cause = EXCLUDED.baseline_cause, "
                + "baseline_token = EXCLUDED.baseline_token, leased_until = NULL, reason = NULL, baseline_after = NULL, "
                + "baseline_relation = NULL, updated_at = now()",
            ps -> {
                ps.setObject(1, process);
                ps.setLong(2, tenant);
                ps.setString(3, fingerprint);
                ps.setString(4, cause);
                ps.setObject(5, token);
            });
        restart(c, tenant, process);
        return token;
    }

    /** What a baseline read and parked, forgotten: a reset, or a claim that finds another relation (#2292). */
    public static void restart(Connection c, long tenant, UUID process) {
        forgetSubjects(c, tenant, process);
        Jdbc.update(c, "RowWatchStore.forgetParked", "DELETE FROM core.process_row_parked" + MINE,
            ps -> bind(ps, tenant, process));
    }

    /** Every subject of the watch forgotten. */
    private static void forgetSubjects(Connection c, long tenant, UUID process) {
        Jdbc.update(c, "RowWatchStore.forgetSubjects", "DELETE FROM core.process_row_subject" + MINE,
            ps -> bind(ps, tenant, process));
    }

    /** Parks a subject while a baseline runs; a subject already parked keeps its first event. */
    public static void park(Connection c, long tenant, UUID process, RowSubject s, long eventId) {
        Jdbc.update(c, "RowWatchStore.park", "INSERT INTO core.process_row_parked (process_id, tenant_id, subject_digest, "
                + "subject, event_id) VALUES (?, ?, ?, ?::jsonb, ?) ON CONFLICT (process_id, subject_digest) DO NOTHING",
            ps -> {
                bindSubject(ps, tenant, process, s);
                ps.setLong(5, eventId);
            });
    }

    /**
     * The oldest parked subjects, at most {@code limit}, taken off the parking for this transaction to replay (a
     * pre-drain page, a flip's tail). Deleted before their rows are read: an evaluation that parks one of them again
     * meanwhile waits for this transaction, then parks it anew — a change after the read is never lost.
     */
    public static List<Parked> unpark(Connection c, long tenant, UUID process, int limit) {
        return Jdbc.query(c, "RowWatchStore.unpark", "DELETE FROM core.process_row_parked WHERE id IN (SELECT id FROM "
                + "core.process_row_parked" + MINE + " ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED) "
                + "RETURNING id, subject, event_id",
            ps -> {
                bind(ps, tenant, process);
                ps.setInt(3, limit);
            }, rs -> new Parked(rs.getLong(1), RowSubject.parse(rs.getString(2)), rs.getLong(3)))
            .stream().sorted(Comparator.comparingLong(Parked::id)).toList();   // RETURNING keeps no order: park order
    }

    /**
     * The subject held for this transaction: two evaluations of one subject (a consumer's event, a fan-out page, a
     * replay, the sweep) take turns, so each reads the state the other left — an absent row cannot be locked, a
     * transaction advisory lock on the subject can. A holder of several takes them in digest order.
     */
    public static void lockSubject(Connection c, UUID process, RowSubject s) {
        Jdbc.advisoryXactLock(c, "RowWatchStore.lockSubject", "process_row_subject:" + process + ":" + s.digest());
    }

    /** The subject's state, the subject held ({@link #lockSubject}). Empty: no row (outside, or never seen). */
    public static Optional<State> hold(Connection c, long tenant, UUID process, RowSubject s) {
        lockSubject(c, process, s);
        return Jdbc.queryOne(c, "RowWatchStore.state", "SELECT state FROM core.process_row_subject" + MINE
            + " AND subject_digest = ?", ps -> {
                bind(ps, tenant, process);
                ps.setString(3, s.digest());
            }, rs -> State.valueOf(rs.getString(1)));
    }

    /** What {@link RowEntry#step} keeps of a subject held by {@link #hold}: a state, or none (re-armed). */
    public static void keep(Connection c, long tenant, UUID process, RowSubject s, Optional<State> next) {
        if (next.isEmpty()) {
            Jdbc.update(c, "RowWatchStore.leave", "DELETE FROM core.process_row_subject" + MINE + " AND subject_digest = ?",
                ps -> {
                    bind(ps, tenant, process);
                    ps.setString(3, s.digest());
                });
            return;
        }
        Jdbc.update(c, "RowWatchStore.keep", "INSERT INTO core.process_row_subject (process_id, tenant_id, subject_digest, "
                + "subject, state) VALUES (?, ?, ?, ?::jsonb, ?) ON CONFLICT (process_id, subject_digest) "
                + "DO UPDATE SET state = EXCLUDED.state",
            ps -> {
                bindSubject(ps, tenant, process, s);
                ps.setString(5, next.get().name());
            });
    }

    /**
     * A baseline page's writes, in one statement: each subject's state only where nothing is kept, so a baseline never
     * overwrites a later verdict. Returns how many were written.
     */
    public static int baseline(Connection c, long tenant, UUID process, Map<RowSubject, State> judged) {
        if (judged.isEmpty()) return 0;
        List<RowSubject> subjects = List.copyOf(judged.keySet());
        return Jdbc.update(c, "RowWatchStore.baseline", "INSERT INTO core.process_row_subject (process_id, tenant_id, "
                + "subject_digest, subject, state) SELECT ?, ?, d, s::jsonb, st FROM unnest(?::text[], ?::text[], ?::text[]) "
                + "AS u(d, s, st) ON CONFLICT (process_id, subject_digest) DO NOTHING",
            ps -> {
                ps.setObject(1, process);
                ps.setLong(2, tenant);
                ps.setArray(3, c.createArrayOf("text", subjects.stream().map(RowSubject::digest).toArray()));
                ps.setArray(4, c.createArrayOf("text", subjects.stream().map(RowSubject::json).toArray()));
                ps.setArray(5, c.createArrayOf("text", subjects.stream().map(x -> judged.get(x).name()).toArray()));
            });
    }

    /** Subjects forgotten at once: those of a sweep's page whose row is gone, each held first. */
    public static void forget(Connection c, long tenant, UUID process, List<RowSubject> gone) {
        if (gone.isEmpty()) return;
        Jdbc.update(c, "RowWatchStore.forget", "DELETE FROM core.process_row_subject" + MINE + " AND subject_digest = ANY (?)",
            ps -> {
                bind(ps, tenant, process);
                ps.setArray(3, c.createArrayOf("text", gone.stream().map(RowSubject::digest).toArray()));
            });
    }

    /**
     * A batch's lease, renewed — and its token checked in the same statement: true while {@code token} is still the
     * watch's baseline, false once a reset or a resumed claim has minted another (the run is stale: it stops). A page
     * writes where its read stopped, {@code after}, with it (#2292): a claim resumes there; null keeps it (a drain).
     * Touches no key column, so it takes FOR NO KEY UPDATE, which a parker's FOR KEY SHARE never waits for.
     */
    public static boolean renew(Connection c, long tenant, UUID process, UUID token, Duration lease, List<String> after) {
        return Jdbc.queryOne(c, "RowWatchStore.renew", "UPDATE core.process_row_watch SET leased_until = now() + "
                + "make_interval(secs => ?), baseline_after = COALESCE(?::text[], baseline_after), updated_at = now()" + MINE
                + " AND baseline_token = ? AND phase = 'BASELINING' AND " + ENABLED + " RETURNING 1",
            ps -> {
                ps.setLong(1, lease.toSeconds());
                ps.setArray(2, after == null ? null : c.createArrayOf("text", after.toArray()));
                ps.setLong(3, tenant);
                ps.setObject(4, process);
                ps.setObject(5, token);
            }, rs -> true).isPresent();
    }

    /** A claim given back: the worker may claim the watch at once (a door's baseline that did not fit). */
    public static void release(Connection c, long tenant, UUID process, UUID token) {
        Jdbc.update(c, "RowWatchStore.release", "UPDATE core.process_row_watch SET leased_until = NULL" + MINE
            + " AND baseline_token = ?", ps -> {
                bind(ps, tenant, process);
                ps.setObject(3, token);
            });
    }

    /**
     * Why the baseline failed, kept on the watch until a reset or the flip: what {@code lm process list} says. Written
     * only while {@code token} is still the watch's baseline — a worker that outlived its lease says nothing about the
     * baseline that resumed it, nor about a Process that observes since.
     */
    public static boolean failed(Connection c, long tenant, UUID process, UUID token, String reason) {
        // false when it says nothing new: the same reason already stands (#2291), or the token is no longer its baseline's
        return Jdbc.update(c, "RowWatchStore.failed", "UPDATE core.process_row_watch SET reason = ?" + MINE
            + " AND baseline_token = ? AND phase = 'BASELINING' AND reason IS DISTINCT FROM ?", ps -> {
                ps.setString(1, reason);
                ps.setLong(2, tenant);
                ps.setObject(3, process);
                ps.setObject(4, token);
                ps.setString(5, reason);
            }) > 0;
    }

    /** The baseline ends: the watch observes. False when {@code token} is no longer its baseline's. */
    public static boolean observe(Connection c, long tenant, UUID process, UUID token) {
        return Jdbc.queryOne(c, "RowWatchStore.observe", "UPDATE core.process_row_watch SET phase = 'OBSERVING', "
                + "leased_until = NULL, reason = NULL, baseline_after = NULL, baseline_relation = NULL, updated_at = now()"
                + MINE + " AND baseline_token = ? AND phase = 'BASELINING' RETURNING 1",
            ps -> {
                bind(ps, tenant, process);
                ps.setObject(3, token);
            }, rs -> true).isPresent();
    }

    /** A Process that no longer reads rows (it now watches a metric) keeps no row watch. */
    public static void drop(Connection c, long tenant, UUID process) {
        Jdbc.update(c, "RowWatchStore.drop", "DELETE FROM core.process_row_watch" + MINE, ps -> bind(ps, tenant, process));
    }

    /** Every row watch's phase of the tenant, and why its baseline failed, by Process: what {@code lm process list} shows. */
    public static Map<UUID, Phased> phases(Connection c, long tenant) {
        Map<UUID, Phased> out = new HashMap<>();
        Jdbc.query(c, "RowWatchStore.phases", "SELECT process_id, phase, reason FROM core.process_row_watch WHERE tenant_id = ?",
            ps -> ps.setLong(1, tenant),
            rs -> out.put(rs.getObject(1, UUID.class), new Phased(Phase.valueOf(rs.getString(2)), rs.getString(3))));
        return out;
    }

    /** The subjects kept after {@code after} in digest order, at most {@code limit}: a sweep's page. */
    public static List<RowSubject> subjectsAfter(Connection c, long tenant, UUID process, String after, int limit) {
        return Jdbc.query(c, "RowWatchStore.subjectsAfter", "SELECT subject FROM core.process_row_subject" + MINE
                + " AND subject_digest > ? ORDER BY subject_digest LIMIT ?",
            ps -> {
                bind(ps, tenant, process);
                ps.setString(3, after);
                ps.setInt(4, limit);
            }, rs -> RowSubject.parse(rs.getString(1)));
    }

    /** Every subject kept, by digest: what a test or a list reads. */
    public static Map<String, State> subjects(Connection c, long tenant, UUID process) {
        Map<String, State> out = new HashMap<>();
        Jdbc.query(c, "RowWatchStore.subjects", "SELECT subject_digest, state FROM core.process_row_subject" + MINE,
            ps -> bind(ps, tenant, process), rs -> out.put(rs.getString(1), State.valueOf(rs.getString(2))));
        return out;
    }

    private static void bind(PreparedStatement ps, long tenant, UUID process) throws SQLException {
        ps.setLong(1, tenant);
        ps.setObject(2, process);
    }

    private static void bindSubject(PreparedStatement ps, long tenant, UUID process, RowSubject s)
            throws SQLException {
        ps.setObject(1, process);
        ps.setLong(2, tenant);
        ps.setString(3, s.digest());
        ps.setString(4, s.json());
    }
}
