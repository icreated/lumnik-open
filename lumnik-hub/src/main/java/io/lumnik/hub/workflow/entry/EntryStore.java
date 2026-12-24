package io.lumnik.hub.workflow.entry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.EventOutboxRow.Position;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.process.watch.WatchTransition.Watch.State;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The JDBC of a Workflow entry's memory (V110, #2232): its watch (the epoch), its documents (where each stands, and the
 * position of the last event read for it), and its counter, which nothing deletes. Every method runs on the caller's
 * connection, so a watch and what it decides commit together; {@link #lockWatch} is what serialises an evaluation with
 * an apply, an enable and a baseline. A watch's state is Decision Watch's ({@link State}).
 */
public final class EntryStore {

    private static final ObjectMapper JSON = Mappers.reading().build();
    private static final String KEY = " WHERE tenant_id = ? AND workflow_name = ? AND entry_name = ?";

    private EntryStore() {}

    /**
     * An entry's epoch. {@code awaitedRuns}: the runs its baseline waits for, null until the sweep has asked;
     * {@code snapshot}: the baseline's {@code pg_snapshot}, null until it is taken.
     */
    public record Watch(State state, String reason, JsonNode fingerprint, List<UUID> awaitedRuns, String snapshot) {}

    /** One document of an entry; a null {@code position}: nothing read for it since its baseline. */
    public record Doc(String key, Row.State state, String lastState, Instant enteredAt, Position position) {}

    /** Where one entry's epoch stands, for a door's answer. */
    public record EntryState(String workflow, String entry, String state, String reason) {}

    public static Optional<Watch> lockWatch(Connection c, long tenant, String workflow, String entry) {
        return Jdbc.queryOne(c, "EntryStore.lockWatch", "SELECT state, reason, fingerprint::text, awaited_runs, "
                + "baseline_snapshot::text FROM core.workflow_entry_watch" + KEY + " FOR UPDATE",
            ps -> bindKey(ps, tenant, workflow, entry, 1),
            rs -> new Watch(State.valueOf(rs.getString(1)), rs.getString(2), json(rs.getString(3)),
                uuids(rs.getArray(4)), rs.getString(5)));
    }

    /** An entry's state, read without a lock: what an evaluation looks at before it waits for one. */
    public static Optional<State> stateOf(Connection c, long tenant, String workflow, String entry) {
        return Jdbc.queryOne(c, "EntryStore.stateOf", "SELECT state FROM core.workflow_entry_watch" + KEY,
            ps -> bindKey(ps, tenant, workflow, entry, 1), rs -> State.valueOf(rs.getString(1)));
    }

    /** Where every entry of the tenant stands, by workflow then entry; the sweep reads it before locking any. */
    public static List<EntryState> statesOf(DataSource ds, long tenant) {
        return Jdbc.query(ds, "EntryStore.statesOf", "SELECT workflow_name, entry_name, state, reason "
                + "FROM core.workflow_entry_watch WHERE tenant_id = ? ORDER BY workflow_name, entry_name",
            ps -> ps.setLong(1, tenant), rs -> new EntryState(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4)));
    }

    /** The entries of a Workflow that have a watch. */
    public static List<String> entriesOf(Connection c, long tenant, String workflow) {
        return Jdbc.query(c, "EntryStore.entriesOf", "SELECT entry_name FROM core.workflow_entry_watch "
                + "WHERE tenant_id = ? AND workflow_name = ? ORDER BY entry_name", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, workflow);
            }, rs -> rs.getString(1));
    }

    /**
     * An epoch starts, for a new entry or an existing one: unknown, the runs to wait for not asked yet — the sweep asks,
     * after this commit, so a run that read the gate before it is awaited; the documents of the previous epoch wait.
     */
    public static void start(Connection c, long tenant, String workflow, String entry, JsonNode fingerprint,
                             String cause) {
        Jdbc.update(c, "EntryStore.start", "INSERT INTO core.workflow_entry_watch (tenant_id, workflow_name, "
                + "entry_name, state, fingerprint, baseline_cause) VALUES (?, ?, ?, ?, ?::jsonb, ?) "
                + "ON CONFLICT (tenant_id, workflow_name, entry_name) DO UPDATE SET state = EXCLUDED.state, "
                + "reason = NULL, fingerprint = EXCLUDED.fingerprint, baseline_cause = EXCLUDED.baseline_cause, "
                + "awaited_runs = NULL, baseline_snapshot = NULL, updated_at = now()", ps -> {
                bindKey(ps, tenant, workflow, entry, 1);
                ps.setString(4, State.UNKNOWN.name());
                ps.setString(5, fingerprint.toString());
                ps.setString(6, cause);
            });
    }

    /** The runs the baseline waits for, asked once the epoch's start is committed. */
    public static void await(Connection c, long tenant, String workflow, String entry, List<UUID> runs) {
        Jdbc.update(c, "EntryStore.await", "UPDATE core.workflow_entry_watch SET awaited_runs = ?, updated_at = now()"
            + KEY, ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("uuid", runs.toArray()));
                bindKey(ps, tenant, workflow, entry, 2);
            });
    }

    /** Nothing is read while it is suspended; {@code reason} names the structure, never a value. */
    public static void suspend(Connection c, long tenant, String workflow, String entry, String reason) {
        Jdbc.update(c, "EntryStore.suspend", "UPDATE core.workflow_entry_watch SET state = ?, reason = ?, "
                + "baseline_snapshot = NULL, updated_at = now()" + KEY, ps -> {
                ps.setString(1, State.SUSPENDED.name());
                ps.setString(2, reason);
                bindKey(ps, tenant, workflow, entry, 3);
            });
    }

    /**
     * Every entry of a Workflow stops observing, with the reason, without its manifest being read: a disable closes them
     * in its own transaction, so no evaluation — this hub's or another's, whatever graph it holds — publishes after it.
     * Documents and counters stay; the next enable starts an epoch.
     */
    public static void suspendWorkflow(Connection c, long tenant, String workflow, String reason) {
        Jdbc.update(c, "EntryStore.suspendWorkflow", "UPDATE core.workflow_entry_watch SET state = ?, reason = ?, "
                + "baseline_snapshot = NULL, awaited_runs = NULL, updated_at = now() "
                + "WHERE tenant_id = ? AND workflow_name = ?", ps -> {
                ps.setString(1, State.SUSPENDED.name());
                ps.setString(2, reason);
                ps.setLong(3, tenant);
                ps.setString(4, workflow);
            });
    }

    /** The baseline was read in {@code snapshot}; the catch-up comes next. */
    public static void baselined(Connection c, long tenant, String workflow, String entry, String snapshot) {
        Jdbc.update(c, "EntryStore.baselined", "UPDATE core.workflow_entry_watch SET baseline_snapshot = "
                + "?::pg_snapshot, updated_at = now()" + KEY, ps -> {
                ps.setString(1, snapshot);
                bindKey(ps, tenant, workflow, entry, 2);
            });
    }

    /** Caught up: every later event is read live. */
    public static void observe(Connection c, long tenant, String workflow, String entry) {
        Jdbc.update(c, "EntryStore.observe", "UPDATE core.workflow_entry_watch SET state = ?, updated_at = now()"
            + KEY, ps -> {
                ps.setString(1, State.OBSERVING.name());
                bindKey(ps, tenant, workflow, entry, 2);
            });
    }

    public static Optional<Doc> lockDoc(Connection c, long tenant, String workflow, String entry, String digest) {
        return Jdbc.queryOne(c, "EntryStore.lockDoc", "SELECT doc_key, state, last_state, entered_at, last_xact_id, "
                + "last_event_id FROM core.workflow_entry_doc" + KEY + " AND doc_digest = ? FOR UPDATE", ps -> {
                bindKey(ps, tenant, workflow, entry, 1);
                ps.setString(4, digest);
            }, rs -> new Doc(rs.getString(1), Row.State.valueOf(rs.getString(2)), rs.getString(3),
                Jdbc.instant(rs, 4), rs.getObject(5) == null ? null : new Position(rs.getLong(5), rs.getLong(6))));
    }

    public static void putDoc(Connection c, long tenant, String workflow, String entry, String digest, Doc d) {
        Jdbc.update(c, "EntryStore.putDoc", "INSERT INTO core.workflow_entry_doc (tenant_id, workflow_name, "
                + "entry_name, doc_digest, doc_key, state, last_state, entered_at, last_xact_id, last_event_id) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (tenant_id, workflow_name, entry_name, doc_digest) "
                + "DO UPDATE SET state = EXCLUDED.state, last_state = EXCLUDED.last_state, "
                + "entered_at = EXCLUDED.entered_at, last_xact_id = EXCLUDED.last_xact_id, "
                + "last_event_id = EXCLUDED.last_event_id", ps -> {
                bindKey(ps, tenant, workflow, entry, 1);
                ps.setString(4, digest);
                ps.setString(5, d.key());
                ps.setString(6, d.state().name());
                ps.setString(7, d.lastState());
                if (d.enteredAt() == null) ps.setNull(8, Types.TIMESTAMP_WITH_TIMEZONE);
                else ps.setTimestamp(8, Timestamp.from(d.enteredAt()));
                ps.setObject(9, d.position() == null ? null : d.position().xact());
                ps.setObject(10, d.position() == null ? null : d.position().id());
            });
    }

    /** The entry's documents go: a baseline rewrites them. Never the counter. */
    public static void deleteDocs(Connection c, long tenant, String workflow, String entry) {
        Jdbc.update(c, "EntryStore.deleteDocs", "DELETE FROM core.workflow_entry_doc" + KEY,
            ps -> bindKey(ps, tenant, workflow, entry, 1));
    }

    /** The next entry's number for a document: one more than the last, forever (spec §7). */
    public static long nextSeq(Connection c, long tenant, String workflow, String entry, String digest) {
        return Jdbc.queryOne(c, "EntryStore.nextSeq", "INSERT INTO core.workflow_entry_counter (tenant_id, "
                + "workflow_name, entry_name, doc_digest, last_seq) VALUES (?, ?, ?, ?, 1) "
                + "ON CONFLICT (tenant_id, workflow_name, entry_name, doc_digest) "
                + "DO UPDATE SET last_seq = core.workflow_entry_counter.last_seq + 1 RETURNING last_seq", ps -> {
                bindKey(ps, tenant, workflow, entry, 1);
                ps.setString(4, digest);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    /** An entry no longer declared: its watch and documents go; its counter stays. */
    public static void deleteEntry(Connection c, long tenant, String workflow, String entry) {
        Jdbc.update(c, "EntryStore.deleteEntry", "DELETE FROM core.workflow_entry_watch" + KEY,
            ps -> bindKey(ps, tenant, workflow, entry, 1));
    }

    /** A Workflow removed: its watches and documents go; its counters stay (spec §7). */
    public static void deleteWorkflow(Connection c, long tenant, String workflow) {
        Jdbc.update(c, "EntryStore.deleteWorkflow", "DELETE FROM core.workflow_entry_watch "
            + "WHERE tenant_id = ? AND workflow_name = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, workflow);
            });
    }

    /**
     * Whether a transaction is one {@code snapshot} sees, from its text form {@code xmin:xmax:xip,…}: before
     * {@code xmin}, or before {@code xmax} and not in progress — {@code pg_visible_in_snapshot}'s rule, without a round
     * trip. A write {@code snapshot} sees is in the baseline.
     */
    static boolean sees(String snapshot, long xact) {
        String[] parts = snapshot.split(":", 3);
        if (xact < Long.parseLong(parts[0])) return true;
        if (xact >= Long.parseLong(parts[1])) return false;
        return parts[2].isEmpty()
            || Arrays.stream(parts[2].split(",")).mapToLong(Long::parseLong).noneMatch(x -> x == xact);
    }

    private static void bindKey(PreparedStatement ps, long tenant, String workflow, String entry, int first)
            throws SQLException {
        ps.setLong(first, tenant);
        ps.setString(first + 1, workflow);
        ps.setString(first + 2, entry);
    }

    private static List<UUID> uuids(Array a) throws SQLException {
        return a == null ? null : Arrays.stream((UUID[]) a.getArray()).toList();
    }

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException("EntryStore: a stored fingerprint does not parse", e);
        }
    }
}
