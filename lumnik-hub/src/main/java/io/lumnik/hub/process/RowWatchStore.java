package io.lumnik.hub.process;

import io.lumnik.hub.tenant.PausedTenants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.State;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import java.util.function.Function;

/**
 * What a Process on rows keeps (V121, #2287), on the caller's connection and in its transaction: its watch (the phase,
 * the fingerprint the baseline was taken under, the baseline's token), a row per subject inside or unknown, and the
 * subjects parked while a baseline runs. Every statement names the tenant, whatever pool the caller runs on; on
 * {@code default} the policy enforces it too.
 */
public final class RowWatchStore {

    public enum Phase { BASELINING, OBSERVING }

    /**
     * A watch; {@code fingerprint} is null for one V121 seeded, which the next apply replaces. {@code anchors} are the
     * windows its Process reads at their last known anchors, in its order (#2304); {@code runEvent} is the event whose
     * publication started a deciding run (null: a silent baseline), {@code replayEvent} the first one that asked for a
     * replay while a run was in progress (null: none owed).
     */
    public record Watch(Phase phase, String fingerprint, String cause, UUID token, List<RowAnchor> anchors,
                        Long runEvent, Long replayEvent) {}

    /** A watch with the id of its Process and the Process's revision now, found by the Process's name. */
    public record Shared(UUID process, Watch watch, long revision) {}

    /**
     * A row watch's phase, and its reason: why its baseline last failed, or why an Entity's apply disabled its Process
     * (#2304); null: neither.
     */
    public record Phased(Phase phase, String reason) {}

    /** A subject parked during a baseline, with the first event that touched it (a replay's dedup key). */
    public record Parked(long id, RowSubject subject, long eventId) {}

    private static final String WATCH = "phase, fingerprint, baseline_cause, baseline_token";
    /** What {@link #watch} reads: the columns a reset writes, then the period's (#2304). */
    private static final String READ = WATCH + ", anchors::text, run_event, replay_event";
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
                + "w.baseline_token, w.anchors::text, w.run_event, w.replay_event, w.process_id, p.revision "
                + "FROM core.process_row_watch w JOIN core.process_manifest p "
                + "ON p.id = w.process_id AND p.tenant_id = w.tenant_id WHERE w.tenant_id = ? AND p.name = ? FOR KEY SHARE OF w",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            }, rs -> new Shared(rs.getObject(8, UUID.class), watch(rs), rs.getLong(9)));
    }

    /** The Process's stored revision, a probe on its primary key: whether a held rule is still the one stored. */
    public static Optional<Long> revision(Connection c, long tenant, UUID process) {
        return Jdbc.queryOne(c, "RowWatchStore.revision", "SELECT revision FROM core.process_manifest WHERE tenant_id = ? "
            + "AND id = ?", ps -> bind(ps, tenant, process), rs -> rs.getLong(1));
    }

    /**
     * Whether a watch's Process is on: a baseline is claimed and renewed for one that is only (#2291), its next enable
     * taking a new one. The Process is the watch's own, by id and by tenant (#2323): both columns are named with the
     * watch's table, for an unqualified {@code tenant_id} here is the manifest's, which would make the test always true.
     * One whose table left its scope (#2729) is on for nobody: its baseline waits for the table to be back. So is a paused
     * tenant's (#2869), until the tenant is.
     * For a statement on {@code core.process_row_watch} without an alias.
     */
    static final String ENABLED = "EXISTS (SELECT 1 FROM core.process_manifest m WHERE m.id = core.process_row_watch.process_id "
        + "AND m.tenant_id = core.process_row_watch.tenant_id AND m.enabled AND " + PausedTenants.active("m.tenant_id") + " AND "
        + TableScope.carries("m.scope", "m.on_table", "m.tenant_id") + ")";

    /**
     * Whether a watch's Process reads a table (#2323): a metric's has no table name. For the same statements as
     * {@link #ENABLED}, which it is kept apart from: a watch of a metric Process is still a watch.
     */
    static final String ON_A_TABLE = "EXISTS (SELECT 1 FROM core.process_manifest t WHERE t.id = core.process_row_watch.process_id "
        + "AND t.tenant_id = core.process_row_watch.tenant_id AND t.on_table IS NOT NULL)";

    /** The cause of a watch started again because its table's rows were deleted with their connector (#2858). */
    private static final String EMPTIED = "its rows were deleted with their connector";
    private static final String FILLED_AGAIN = EMPTIED + ", then filled again";
    /** What a claim makes of the cause ({@link #FILLED} asked once): another claim of the same baseline waits for no other run. */
    static final String CLAIMED_CAUSE = "CASE WHEN w.baseline_cause = '" + EMPTIED + "' THEN '" + FILLED_AGAIN + "' "
        + "ELSE w.baseline_cause END";

    /**
     * Whether a watch whose table was emptied has rows to start from again: each endpoint that wrote the table since (the
     * mutation ledger's word) has read its source to the end for it, in the run of its first rows there or a later one.
     * Before that the starting point would be an empty table, or part of one, and every row landed next would decide.
     *
     * <p>The run says which table it was for: {@code process_readers}, taken as it starts, holds the table it writes. What
     * the endpoint wrote once, or its config names now, does not: it may have been given another table in between. A run
     * that ended Partial short of its source's end attests nothing ({@code source_coverage_at}), nor does one that ended
     * before the endpoint's first rows. For the same statements as {@link #ENABLED}.
     */
    static final String FILLED = "(baseline_cause IS DISTINCT FROM '" + EMPTIED + "' OR (SELECT bool_and(EXISTS (SELECT 1 "
        + "FROM connector.connector_run r WHERE r.endpoint_id = first.endpoint_id AND r.started_at >= first.at "
        + "AND first.on_table = ANY (r.process_readers) "
        + "AND (r.status = 'Completed' OR r.status = 'Partial' AND r.source_coverage_at IS NOT NULL))) "
        + "FROM (SELECT w.endpoint_id, f.on_table, min(w.started_at) AS at FROM core.process_manifest f "
        + "JOIN connector.run_table_mutation m ON m.tenant_id = f.tenant_id AND m.table_schema || '.' || m.table_name = f.on_table "
        + "JOIN connector.connector_run w ON w.id = m.run_id AND w.tenant_id = m.tenant_id "
        + "WHERE f.id = core.process_row_watch.process_id AND f.tenant_id = core.process_row_watch.tenant_id "
        + "AND (w.ended_at IS NULL OR w.ended_at > core.process_row_watch.updated_at) "
        + "GROUP BY w.endpoint_id, f.on_table) first))";

    /**
     * A one-shot load wrote {@code table} whole: it has no run for {@link #FILLED} to find, so it says so itself, while it
     * holds its connector: a delete, which takes the connector then the watches, comes wholly before or wholly after.
     */
    public static void loadedWhole(DataSource admin, long tenant, String table) {
        Jdbc.update(admin, "RowWatchStore.loadedWhole", "UPDATE core.process_row_watch SET baseline_cause = '" + FILLED_AGAIN
            + "' WHERE tenant_id = ? AND baseline_cause = '" + EMPTIED
            + "' AND process_id IN (SELECT id FROM core.process_manifest WHERE tenant_id = ? AND on_table = ?)", ps -> {
                ps.setLong(1, tenant);
                ps.setLong(2, tenant);
                ps.setString(3, table);
            });
    }

    /** Starts the watches on {@code table} again, silently, once it is filled ({@link #FILLED}), and says so meanwhile. */
    public static void emptied(Connection c, long tenant, String table) {
        resetAllOn(c, tenant, table, EMPTIED);
        Jdbc.update(c, "RowWatchStore.emptied", "UPDATE core.process_row_watch SET reason = 'the connector that filled its table was "
                + "deleted: it starts again after the first run that fills it to the end' WHERE tenant_id = ? AND baseline_cause = '" + EMPTIED
                + "' AND process_id IN (SELECT id FROM core.process_manifest WHERE tenant_id = ? AND on_table = ?)", ps -> {
                ps.setLong(1, tenant);
                ps.setLong(2, tenant);
                ps.setString(3, table);
            });
    }

    /** The Process as stored now, enabled or not: what an evaluation holding an older revision decides with. */
    public static Optional<ProcessManifestStore.StoredProcess> storedProcess(Connection c, long tenant, UUID process) {
        return Jdbc.queryOne(c, "RowWatchStore.storedProcess", "SELECT yaml_text, enabled, revision FROM core.process_manifest "
                + "WHERE tenant_id = ? AND id = ?", ps -> bind(ps, tenant, process),
            rs -> ProcessManifestStore.stored(rs.getString(1), rs.getBoolean(2), rs.getLong(3)));
    }

    /** The id of the tenant's row Process of that name; empty when there is none (or it watches a metric). */
    public static Optional<UUID> rowProcessId(Connection c, long tenant, String name) {
        return rowProcessId(c, tenant, name, "");
    }

    /**
     * {@link #rowProcessId}, the Process's row held key share for this transaction (#2304): a caller that then locks its
     * watch holds them in the order every door takes them, the row before the watch — a delete holds the row, then its
     * cascade the watch. Empty when there is none.
     */
    public static Optional<UUID> keySharedRowProcessId(Connection c, long tenant, String name) {
        return rowProcessId(c, tenant, name, " FOR KEY SHARE");
    }

    private static Optional<UUID> rowProcessId(Connection c, long tenant, String name, String lock) {
        return Jdbc.queryOne(c, "RowWatchStore.rowProcessId", "SELECT id FROM core.process_manifest WHERE tenant_id = ? "
                + "AND name = ? AND on_metric IS NULL" + lock, ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            }, rs -> rs.getObject(1, UUID.class));
    }

    /** The watch, locked for this transaction: a flip's or a reset's. */
    public static Optional<Watch> lock(Connection c, long tenant, UUID process) {
        return read(c, "RowWatchStore.lock", tenant, process, " FOR UPDATE");
    }

    private static Optional<Watch> read(Connection c, String label, long tenant, UUID process, String lock) {
        return Jdbc.queryOne(c, label, "SELECT " + READ + " FROM core.process_row_watch" + MINE + lock,
            ps -> bind(ps, tenant, process), RowWatchStore::watch);
    }

    private static Watch watch(ResultSet rs) throws SQLException {
        return new Watch(Phase.valueOf(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getObject(4, UUID.class),
            RowAnchor.parse(rs.getString(5)), rs.getObject(6, Long.class), rs.getObject(7, Long.class));
    }

    /**
     * A new baseline for every row Process watching {@code view}, of {@code tenant} or of every tenant when null (#2288):
     * what the view returns changed under them (an Entity's metric join, a joined metric's definition), so what was
     * inside is judged again, silently. Each keeps its fingerprint: its own rule did not change.
     *
     * <p>A disabled Process's watch is left as it is (#2304): nothing reads it, its enable starts it again, and its
     * reason — why an Entity's apply disabled it — stands until then. Which Processes are enabled on the view is read once every
     * watch is held, in a statement of its own: read with the locking statement, from its snapshot, an enable whose
     * transaction held the watch meanwhile — its row written first, as the enable door writes it — would be taken for
     * disabled, waited on for nothing, and its watch left un-reset.
     *
     * <p>The view's Processes' rows are key-shared first, in a statement of their own and in the order the watches are
     * locked, before any watch (ruling 29): the doors' order, a row before its watch — a delete holds the row, then its
     * cascade the watch. A second write of a watch in this transaction, whose foreign key reads the row, then never
     * takes the row after the watch. Key share: an apply or an enable writing the row (no key) never waits for it.
     */
    public static void resetAllOn(Connection c, Long tenant, String view, String cause) {
        resetAllOn(c, tenant, view, cause, held -> null);
    }

    /** A watch a reset of the view's watches holds: its tenant, its Process and the Process's name, its anchors. */
    public record HeldWatch(long tenant, UUID process, String name, List<RowAnchor> anchors) {}

    /**
     * {@link #resetAllOn(Connection, Long, String, String)}, each watch reset given the anchors {@code anchorsOf} works
     * out from it, held (null: its anchors kept), in the reset's own statement: each watch is written once in this
     * transaction. A second write of a row the transaction wrote fires its foreign key's check, which takes the
     * Process's row after the watch — the order opposite to a delete's, which holds the row and waits for the watch
     * (ruling 28).
     */
    public static void resetAllOn(Connection c, Long tenant, String view, String cause,
                                  Function<HeldWatch, List<RowAnchor>> anchorsOf) {
        for (Watching w : held(c, tenant, view)) {
            start(c, w.tenant(), w.process(), w.fingerprint(), cause, null,
                anchorsOf.apply(new HeldWatch(w.tenant(), w.process(), w.name(), w.anchors())));
            restart(c, w.tenant(), w.process());
        }
    }

    /**
     * Has {@code tenant}'s (null: every tenant's) enabled Processes on {@code view} read every row again and decide, nothing forgotten: the
     * rows read otherwise with no write to say so (#2719), each under {@code event}'s key. Held as {@link #resetAllOn}
     * holds them.
     */
    public static void replayAllOn(Connection c, Long tenant, String view, String cause, long event) {
        for (Watching w : held(c, tenant, view)) replayOrOwe(c, w.tenant(), w.process(), w.phase(), w.fingerprint(), cause, event);
    }

    /** Holds the watches on {@code view} of every tenant's enabled Processes until the transaction ends (#2728). */
    public static void holdAllOn(Connection c, String view) {
        held(c, null, view);
    }

    private record Watching(long tenant, UUID process, String fingerprint, List<RowAnchor> anchors, String name,
                            Phase phase) {}

    /** The watches of the enabled Processes on {@code view}, held, their Processes' rows before them. */
    private static List<Watching> held(Connection c, Long tenant, String view) {
        // the rows first, alone: within one statement, the order its locks are taken in is not guaranteed
        Jdbc.query(c, "RowWatchStore.rowsOfView", "SELECT id FROM core.process_manifest WHERE on_table = ? "
                + "AND (?::bigint IS NULL OR tenant_id = ?::bigint) ORDER BY tenant_id, name COLLATE \"C\" FOR KEY SHARE",
            ps -> {
                ps.setString(1, view);
                ps.setObject(2, tenant);
                ps.setObject(3, tenant);
            }, rs -> rs.getObject(1, UUID.class));
        List<Watching> watching = Jdbc.query(c, "RowWatchStore.watchingView", "SELECT w.tenant_id, w.process_id, "
                + "w.fingerprint, w.anchors::text, m.name, w.phase FROM core.process_row_watch w JOIN core.process_manifest m ON m.id = "
                + "w.process_id AND m.tenant_id = w.tenant_id WHERE m.on_table = ? "
                + "AND (?::bigint IS NULL OR w.tenant_id = ?::bigint) "
                // the names' bytes, as a batch shares them (RowEntryWriter.evaluate): a collation would order 'ree-z'
                // after 'reea', Java before
                + "ORDER BY w.tenant_id, m.name COLLATE \"C\" FOR UPDATE OF w", ps -> {
                ps.setString(1, view);
                ps.setObject(2, tenant);
                ps.setObject(3, tenant);
            }, rs -> new Watching(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3),
                RowAnchor.parse(rs.getString(4)), rs.getString(5), Phase.valueOf(rs.getString(6))));
        if (watching.isEmpty()) return watching;
        // still on the view too: one an apply moved off it meanwhile is left alone
        Set<UUID> enabled = new HashSet<>(Jdbc.query(c, "RowWatchStore.enabledOfView", "SELECT id FROM "
                + "core.process_manifest WHERE id = ANY (?) AND on_table = ? AND enabled", ps -> {
                ps.setArray(1, c.createArrayOf("uuid", watching.stream().map(Watching::process).toArray()));
                ps.setString(2, view);
            }, rs -> rs.getObject(1, UUID.class)));
        return watching.stream().filter(w -> enabled.contains(w.process())).toList();
    }

    /**
     * Starts a new baseline: a new token, {@code BASELINING}, no lease, silent (no run event, no replay owed); the
     * subjects and the parked rows forgotten — every write before the reset is in the new baseline's read. Returns the
     * token.
     */
    public static UUID reset(Connection c, long tenant, UUID process, String fingerprint, String cause) {
        UUID token = start(c, tenant, process, fingerprint, cause, null, null);
        restart(c, tenant, process);
        return token;
    }

    /**
     * A new period under {@code roll: rearm} (#2304): a run from the first row that decides, keyed on {@code event}, the
     * subjects and the parked rows forgotten as a reset forgets them — whatever ran before, a baseline or a run.
     */
    public static void rearm(Connection c, long tenant, UUID process, String fingerprint, String cause, long event) {
        start(c, tenant, process, fingerprint, cause, event, null);
        restart(c, tenant, process);
    }

    /** {@link #replay} when the watch observes, {@link #oweReplay} during a run: whether a run starts here. */
    public static boolean replayOrOwe(Connection c, long tenant, UUID process, Phase phase, String fingerprint, String cause,
                                      long event) {
        if (phase == Phase.OBSERVING) replay(c, tenant, process, fingerprint, cause, event);
        else oweReplay(c, tenant, process, event);
        return phase == Phase.OBSERVING;
    }

    /**
     * What the rows read changed for the condition with no write to say so, the watch observing (#2304): a run from the first row
     * that decides, keyed on {@code event}; nothing forgotten.
     */
    public static void replay(Connection c, long tenant, UUID process, String fingerprint, String cause, long event) {
        start(c, tenant, process, fingerprint, cause, event, null);
    }

    /**
     * {@link #replay} asked for while a run is in progress (#2304): owed to its end, the first event that asked for it
     * kept, as a parked subject keeps its first.
     */
    public static void oweReplay(Connection c, long tenant, UUID process, long event) {
        Jdbc.update(c, "RowWatchStore.oweReplay", "UPDATE core.process_row_watch SET replay_event = "
                + "COALESCE(replay_event, ?)" + MINE, ps -> {
                ps.setLong(1, event);
                ps.setLong(2, tenant);
                ps.setObject(3, process);
            });
    }

    /** The anchors of the windows the watch's Process reads, in its order (#2304). */
    public static void anchor(Connection c, long tenant, UUID process, List<RowAnchor> anchors) {
        Jdbc.update(c, "RowWatchStore.anchor", "UPDATE core.process_row_watch SET anchors = ?::jsonb" + MINE, ps -> {
            ps.setString(1, RowAnchor.json(anchors));
            ps.setLong(2, tenant);
            ps.setObject(3, process);
        });
    }

    /**
     * A run from the first row under a new token, {@code BASELINING}, no lease nor failure nor read position: silent
     * when {@code runEvent} is null, deciding under that event's key otherwise; no replay owed; the anchors
     * {@code anchors} when not null (an empty list clears them), kept otherwise. Returns the token.
     */
    private static UUID start(Connection c, long tenant, UUID process, String fingerprint, String cause, Long runEvent,
                              List<RowAnchor> anchors) {
        UUID token = UUID.randomUUID();
        Jdbc.update(c, "RowWatchStore.start", "INSERT INTO core.process_row_watch (process_id, tenant_id, " + WATCH
                + ", run_event, anchors) VALUES (?, ?, 'BASELINING', ?, ?, ?, ?, ?::jsonb) ON CONFLICT (process_id, "
                + "tenant_id) DO UPDATE SET phase = 'BASELINING', fingerprint = EXCLUDED.fingerprint, "
                + "baseline_cause = EXCLUDED.baseline_cause, baseline_token = EXCLUDED.baseline_token, leased_until = NULL, "
                + "reason = NULL, baseline_after = NULL, baseline_relation = NULL, run_event = EXCLUDED.run_event, "
                // set (none included: an empty list is no anchor, written NULL) or kept: never read from the value
                + "replay_event = NULL, anchors = CASE WHEN ? THEN EXCLUDED.anchors ELSE process_row_watch.anchors END, "
                + "updated_at = now()",
            ps -> {
                ps.setObject(1, process);
                ps.setLong(2, tenant);
                ps.setString(3, fingerprint);
                ps.setString(4, cause);
                ps.setObject(5, token);
                ps.setObject(6, runEvent);
                ps.setString(7, anchors == null ? null : RowAnchor.json(anchors));
                ps.setBoolean(8, anchors != null);
            });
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
        // the page is picked once, as a CTE: an IN (subquery) the planner reads again for each row, on the statistics of a
        // near-empty table, takes more than the limit (#2323, as the claim's pick did, #2304)
        return Jdbc.query(c, "RowWatchStore.unpark", "WITH pick AS MATERIALIZED (SELECT id FROM "
                + "core.process_row_parked" + MINE + " ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED) "
                + "DELETE FROM core.process_row_parked WHERE id IN (SELECT id FROM pick) RETURNING id, subject, event_id",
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

    /**
     * What the subject keeps, its state and band, the subject held ({@link #lockSubject}). Empty: no row (outside, or
     * never seen).
     */
    public static Optional<Kept> hold(Connection c, long tenant, UUID process, RowSubject s) {
        lockSubject(c, process, s);
        return Jdbc.queryOne(c, "RowWatchStore.state", "SELECT state, band, since FROM core.process_row_subject" + MINE
            + " AND subject_digest = ?", ps -> {
                bind(ps, tenant, process);
                ps.setString(3, s.digest());
            }, rs -> kept(rs.getString(1), rs.getString(2), rs.getTimestamp(3)));
    }

    /**
     * What {@code subjects} keep, by digest, in one read, none held: what a deciding page judges which of its subjects
     * can move by (#2304). A subject with nothing kept is absent (outside, or never seen).
     */
    public static Map<String, Kept> states(Connection c, long tenant, UUID process, List<RowSubject> subjects) {
        Map<String, Kept> out = new HashMap<>();
        if (subjects.isEmpty()) return out;
        Jdbc.query(c, "RowWatchStore.states", "SELECT subject_digest, state, band, since FROM core.process_row_subject" + MINE
                + " AND subject_digest = ANY (?)", ps -> {
                bind(ps, tenant, process);
                ps.setArray(3, c.createArrayOf("text", subjects.stream().map(RowSubject::digest).toArray()));
            }, rs -> out.put(rs.getString(1), kept(rs.getString(2), rs.getString(3), rs.getTimestamp(4))));
        return out;
    }

    /**
     * What {@link RowEntry#step} keeps of a subject held by {@link #hold}: a state, its band and, holding (#2435), since
     * when — or none (re-armed).
     */
    public static void keep(Connection c, long tenant, UUID process, RowSubject s, Optional<Kept> next) {
        if (next.isEmpty()) {
            Jdbc.update(c, "RowWatchStore.leave", "DELETE FROM core.process_row_subject" + MINE + " AND subject_digest = ?",
                ps -> {
                    bind(ps, tenant, process);
                    ps.setString(3, s.digest());
                });
            return;
        }
        Jdbc.update(c, "RowWatchStore.keep", "INSERT INTO core.process_row_subject (process_id, tenant_id, subject_digest, "
                + "subject, state, band, since) VALUES (?, ?, ?, ?::jsonb, ?, ?, ?) ON CONFLICT (process_id, subject_digest) "
                + "DO UPDATE SET state = EXCLUDED.state, band = EXCLUDED.band, since = EXCLUDED.since",
            ps -> {
                bindSubject(ps, tenant, process, s);
                ps.setString(5, next.get().state().name());
                ps.setString(6, next.get().band());
                ps.setTimestamp(7, next.get().since() == null ? null : Timestamp.from(next.get().since()));
            });
    }

    /**
     * A baseline page's writes, in one statement: each subject's state and band only where nothing is kept, so a
     * baseline never overwrites a later verdict. Returns how many were written.
     */
    public static int baseline(Connection c, long tenant, UUID process, Map<RowSubject, Kept> judged) {
        if (judged.isEmpty()) return 0;
        List<RowSubject> subjects = List.copyOf(judged.keySet());
        return Jdbc.update(c, "RowWatchStore.baseline", "INSERT INTO core.process_row_subject (process_id, tenant_id, "
                + "subject_digest, subject, state, band) SELECT ?, ?, d, s::jsonb, st, b FROM unnest(?::text[], ?::text[], "
                + "?::text[], ?::text[]) AS u(d, s, st, b) ON CONFLICT (process_id, subject_digest) DO NOTHING",
            ps -> {
                ps.setObject(1, process);
                ps.setLong(2, tenant);
                ps.setArray(3, c.createArrayOf("text", subjects.stream().map(RowSubject::digest).toArray()));
                ps.setArray(4, c.createArrayOf("text", subjects.stream().map(RowSubject::json).toArray()));
                ps.setArray(5, c.createArrayOf("text", subjects.stream().map(x -> judged.get(x).state().name()).toArray()));
                ps.setArray(6, c.createArrayOf("text", subjects.stream().map(x -> judged.get(x).band()).toArray()));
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
     * {@code anchors}, when not null, are set by the same statement — an empty list clears them; null keeps them: a
     * silent run's first page records there the anchors
     * it begins from (#2304), so the watch is written once in the page's transaction — a second write's foreign key would
     * take the Process's row after its watch, against a delete that holds the row and waits for the watch (ruling 28).
     * Touches no key column, so it takes FOR NO KEY UPDATE, which a parker's FOR KEY SHARE never waits for. Returns the
     * watch's anchors, read in the same statement (#2304): what the batch judges its rows' windows against, which no step
     * moves before it commits — a step locks the watch FOR UPDATE. Empty when the run is stale.
     */
    public static Optional<List<RowAnchor>> renew(Connection c, long tenant, UUID process, UUID token, Duration lease,
                                          List<String> after, List<RowAnchor> anchors) {
        return Jdbc.queryOne(c, "RowWatchStore.renew", "UPDATE core.process_row_watch SET leased_until = now() + "
                + "make_interval(secs => ?), baseline_after = COALESCE(?::text[], baseline_after), "
                // set (none included: an empty list is no anchor, written NULL) or kept: never read from the value
                + "anchors = CASE WHEN ? THEN ?::jsonb ELSE anchors END, updated_at = now()" + MINE
                + " AND baseline_token = ? AND phase = 'BASELINING' AND " + ENABLED + " RETURNING anchors::text",
            ps -> {
                ps.setLong(1, lease.toSeconds());
                ps.setArray(2, after == null ? null : c.createArrayOf("text", after.toArray()));
                ps.setBoolean(3, anchors != null);
                ps.setString(4, anchors == null ? null : RowAnchor.json(anchors));
                ps.setLong(5, tenant);
                ps.setObject(6, process);
                ps.setObject(7, token);
            }, rs -> RowAnchor.parse(rs.getString(1)));
    }

    /**
     * The Process's row, key-shared for this transaction (ruling 29): taken before its watch, the doors' order, by a
     * page that holds the watch and writes it.
     */
    public static void keyShareProcess(Connection c, long tenant, UUID process) {
        Jdbc.query(c, "RowWatchStore.keyShareProcess", "SELECT id FROM core.process_manifest WHERE tenant_id = ? AND id = ? "
            + "FOR KEY SHARE", ps -> bind(ps, tenant, process), rs -> rs.getObject(1, UUID.class));
    }

    /**
     * The watch's anchors when the page about to renew it is the first of a read from the first row — its baseline
     * {@code token}'s, no read position kept yet — the watch held FOR NO KEY UPDATE (as the renewal holds it, so no
     * parker waits) until the page commits: what the anchors it begins from are worked out from is what it writes over,
     * no step (FOR UPDATE) in between. Empty for any other page, a stale run, or a disabled Process (as the renewal
     * finds it: nothing is worked out for one, nor can a failure there be said on its watch). Writes nothing.
     */
    public static Optional<List<RowAnchor>> firstPageAnchors(Connection c, long tenant, UUID process, UUID token) {
        return Jdbc.queryOne(c, "RowWatchStore.firstPageAnchors", "SELECT anchors::text FROM core.process_row_watch" + MINE
                + " AND baseline_token = ? AND phase = 'BASELINING' AND baseline_after IS NULL AND " + ENABLED
                + " FOR NO KEY UPDATE",
            ps -> {
                bind(ps, tenant, process);
                ps.setObject(3, token);
            }, rs -> RowAnchor.parse(rs.getString(1)));
    }

    /** A claim given back: the worker may claim the watch at once (a door's baseline that did not fit). */
    public static void release(Connection c, long tenant, UUID process, UUID token) {
        Jdbc.update(c, "RowWatchStore.release", "UPDATE core.process_row_watch SET leased_until = NULL" + MINE
            + " AND baseline_token = ?", ps -> {
                bind(ps, tenant, process);
                ps.setObject(3, token);
            });
    }

    /** A claim given back for {@code wait}: what the baseline reads is still being written (#2876). */
    public static void postpone(Connection c, long tenant, UUID process, UUID token, Duration wait) {
        Jdbc.update(c, "RowWatchStore.postpone", "UPDATE core.process_row_watch SET leased_until = now() + make_interval(secs => ?)"
            + MINE + " AND baseline_token = ?", ps -> {
                ps.setLong(1, wait.toSeconds());
                ps.setLong(2, tenant);
                ps.setObject(3, process);
                ps.setObject(4, token);
            });
    }

    /**
     * Why the baseline failed — or why an Entity's apply disabled its Process, written on the baseline the apply
     * started ({@code RowRollFit#disable}, #2304) — kept on the watch until a reset or the flip: what
     * {@code lm process list} says. Written only while {@code token} is still the watch's baseline — a worker that outlived its lease says nothing about the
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

    /**
     * The baseline ends: the watch observes, its run's event cleared (#2304). False when {@code token} is no longer its
     * baseline's.
     */
    public static boolean observe(Connection c, long tenant, UUID process, UUID token) {
        return Jdbc.queryOne(c, "RowWatchStore.observe", "UPDATE core.process_row_watch SET phase = 'OBSERVING', "
                + "leased_until = NULL, reason = NULL, baseline_after = NULL, baseline_relation = NULL, run_event = NULL, "
                + "updated_at = now()" + MINE + " AND baseline_token = ? AND phase = 'BASELINING' RETURNING 1",
            ps -> {
                bind(ps, tenant, process);
                ps.setObject(3, token);
            }, rs -> true).isPresent();
    }

    /**
     * A run's end with a replay owed (#2304): it reads again from the first row, deciding under the event that asked
     * for the replay, nothing forgotten — under a new token, its claim given back, no replay owed any more. False when
     * {@code token} is no longer its baseline's, or no replay is owed. The cause the watch says stays the first run's:
     * an owed replay keeps its event only, the key its decisions need, not why it was asked for.
     */
    public static boolean reread(Connection c, long tenant, UUID process, UUID token) {
        return Jdbc.queryOne(c, "RowWatchStore.reread", "UPDATE core.process_row_watch SET run_event = replay_event, "
                + "replay_event = NULL, baseline_token = gen_random_uuid(), leased_until = NULL, reason = NULL, "
                + "baseline_after = NULL, baseline_relation = NULL, updated_at = now()" + MINE
                + " AND baseline_token = ? AND phase = 'BASELINING' AND replay_event IS NOT NULL RETURNING 1",
            ps -> {
                bind(ps, tenant, process);
                ps.setObject(3, token);
            }, rs -> true).isPresent();
    }

    /** A Process that no longer reads rows (it now watches a metric) keeps no row watch. */
    public static void drop(Connection c, long tenant, UUID process) {
        Jdbc.update(c, "RowWatchStore.drop", "DELETE FROM core.process_row_watch" + MINE, ps -> bind(ps, tenant, process));
    }

    /**
     * Every row watch's phase of the tenant, and its reason (why its baseline failed, or why an Entity's apply disabled
     * its Process), by Process: what {@code lm process list} shows.
     */
    public static Map<UUID, Phased> phases(Connection c, long tenant) {
        Map<UUID, Phased> out = new HashMap<>();
        // a run of the clock (#2409, a negative event) decides as time passes: the Process observes, takes no new start;
        // one that failed is shown as it is, with its reason
        Jdbc.query(c, "RowWatchStore.phases", "SELECT process_id, CASE WHEN run_event < 0 AND reason IS NULL THEN "
                + "'OBSERVING' ELSE phase END, "
                + "reason FROM core.process_row_watch WHERE tenant_id = ?",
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

    /** Whether a subject of the Process holds its condition, not long enough yet (#2435): what the clock can move. */
    public static boolean anyHolding(Connection c, long tenant, UUID process) {
        return Jdbc.queryOne(c, "RowWatchStore.anyHolding", "SELECT 1 FROM core.process_row_subject" + MINE
            + " AND state = 'HOLDING' LIMIT 1", ps -> bind(ps, tenant, process), rs -> true).isPresent();
    }

    /** Every subject kept, by digest: what a test or a list reads. */
    public static Map<String, Kept> subjects(Connection c, long tenant, UUID process) {
        Map<String, Kept> out = new HashMap<>();
        Jdbc.query(c, "RowWatchStore.subjects", "SELECT subject_digest, state, band, since FROM core.process_row_subject" + MINE,
            ps -> bind(ps, tenant, process),
            rs -> out.put(rs.getString(1), kept(rs.getString(2), rs.getString(3), rs.getTimestamp(4))));
        return out;
    }

    private static Kept kept(String state, String band, Timestamp since) {
        return new Kept(State.valueOf(state), band, since == null ? null : since.toInstant());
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
