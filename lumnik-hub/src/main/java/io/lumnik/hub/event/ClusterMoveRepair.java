package io.lumnik.hub.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Keeps the outbox's order when the database was restored (#2277). The outbox orders events by {@code (xact_id, id)}
 * (V85), and a transaction id is its PostgreSQL cluster's: a dump restored elsewhere keeps its rows' ids while the new
 * database counts on from another point, so events written after it could sit below the consumers' cursors for good.
 *
 * <p>Run at start, before any consumer. The hub records the cluster and the database it runs on (V118); when either is
 * another one, every stored transaction id, in every column that keeps one, is shifted by the same amount below zero: the order
 * of everything stored is kept — each consumer stays exactly where it was, what it had not read it still reads — and
 * every id the new database gives comes after it. The numbers a partner keeps go on from the time of the restore
 * ({@link #SENT}), past those given after the backup when they were given before that time. A shift on a database that did
 * not move breaks nothing, so the check is the identity, never a guess from the ids. A Workflow entry watch takes its
 * baseline again: a snapshot cannot be shifted.
 */
@ApplicationScoped
public class ClusterMoveRepair {

    private static final Logger LOG = Logger.getLogger(ClusterMoveRepair.class);
    private static final String LABEL = "ClusterMoveRepair.repair";

    /** A column that keeps a transaction id: a position in the outbox's order. */
    record Column(String table, String name) {}

    /** Every one of them; {@code ClusterMoveRepairIT} holds the schema to this list. */
    static final List<Column> COLUMNS = List.of(
        new Column("core.event_outbox", "xact_id"),
        new Column("core.event_consumer", "last_xact_id"),
        new Column("core.workflow_entry_doc", "last_xact_id"),
        new Column("connector.connector_run", "outbox_high_water_xact"),
        new Column("connector.export_manifest", "on_xact"),
        new Column("connector.export_obligation", "event_xact"));

    /** The one snapshot stored: a Workflow entry's baseline. */
    static final Column SNAPSHOT = new Column("core.workflow_entry_watch", "baseline_snapshot");

    /**
     * The numbers a partner keeps (#2845): an event's, in {@code X-Lumnik-Event-Id}, and a metric result's, in a file's
     * {@code ${generation}}. Those given after the backup are known outside and not here.
     */
    static final List<Column> SENT = List.of(
        new Column("core.event_outbox", "id"),
        new Column("core.metric_generation", "id"));

    /**
     * Where {@link #SENT} goes on from: the microseconds since 2026 on the server's clock. Nothing in a dump tells its second
     * restore from its first, so a fixed step would give twice what was given after the first; the clock has moved on, and
     * faster than a hub gives numbers. A clock set back between two restores of one dump breaks it: only what the receivers
     * hold would tell, and restore.sh hands it over ({@link #goOnPastTheBound}). Fourteen digits: a spreadsheet and JavaScript
     * read them exactly.
     */
    static final String RESTORED_AT =
        "(extract(epoch FROM clock_timestamp() - timestamptz '2026-01-01 00:00:00+00') * 1000000)::bigint";

    private static final Pattern BOUND = Pattern.compile("[0-9]{1,18},[0-9]{1,18}");

    /**
     * What one start did: the ids shifted and by how much, the watches sent back to their baseline, and the number each of
     * {@link #SENT} goes on after.
     */
    public record Repair(long shifted, long by, long watches, List<Long> sentAfter) {
        static final Repair NONE = new Repair(0, 0, 0, List.of());
    }

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** Records the database the hub runs on, and shifts what it stored elsewhere when it is another one. */
    public Repair repair() {
        Long cluster = clusterId();
        Repair done = Jdbc.transaction(adminDs, LABEL, c -> {
            long oid = Jdbc.queryOne(c, LABEL, "SELECT oid::bigint FROM pg_database WHERE datname = current_database()",
                ps -> { }, rs -> rs.getLong(1)).orElseThrow();
            Optional<Identity> recorded = Jdbc.queryOne(c, LABEL, "SELECT cluster_id, database_oid FROM "
                + "core.database_identity", ps -> { }, rs -> new Identity((Long) rs.getObject(1), rs.getLong(2)));
            Identity now = new Identity(cluster, oid);
            // first start with the record: a database moved before it is known by its ids alone, above the next one
            boolean moved = recorded.isPresent() ? !recorded.get().equals(now) : storedAboveNext(c);
            Jdbc.update(c, LABEL, "INSERT INTO core.database_identity (cluster_id, database_oid) VALUES (?, ?) "
                + "ON CONFLICT (one) DO UPDATE SET cluster_id = EXCLUDED.cluster_id, database_oid = EXCLUDED.database_oid, "
                + "recorded_at = now()", ps -> {
                    ps.setObject(1, cluster);
                    ps.setLong(2, oid);
                });
            List<Long> bounded = goOnPastTheBound(c);
            if (!moved) return bounded.isEmpty() ? Repair.NONE : new Repair(0, 0, 0, bounded);
            List<Long> sentAfter = new ArrayList<>();
            for (Column sent : SENT) {
                sentAfter.add(Jdbc.queryOne(c, LABEL, "SELECT setval(s, greatest(nextval(s), " + RESTORED_AT + ")) FROM "
                    + "(SELECT pg_get_serial_sequence(?, ?)::regclass) q(s)", ps -> {
                        ps.setString(1, sent.table());
                        ps.setString(2, sent.name());
                    }, rs -> rs.getLong(1)).orElseThrow());
            }
            long top = 0;
            for (Column column : COLUMNS) {
                top = Math.max(top, Jdbc.queryOne(c, LABEL, "SELECT coalesce(max(" + column.name() + "), 0) FROM "
                    + column.table(), ps -> { }, rs -> rs.getLong(1)).orElseThrow());
            }
            long by = top + 1;   // every stored id lands at -1 or below; 0 when nothing stored is positive
            long shifted = 0;
            if (top > 0) {
                for (Column column : COLUMNS) {
                    shifted += Jdbc.update(c, LABEL, "UPDATE " + column.table() + " SET " + column.name() + " = "
                        + column.name() + " - ? WHERE " + column.name() + " IS NOT NULL", ps -> ps.setLong(1, by));
                }
            }
            long watches = Jdbc.update(c, LABEL, "UPDATE " + SNAPSHOT.table() + " SET state = 'UNKNOWN', reason = NULL, "
                + "awaited_runs = NULL, " + SNAPSHOT.name() + " = NULL, updated_at = now() WHERE " + SNAPSHOT.name()
                + " IS NOT NULL", ps -> { });
            return new Repair(shifted, top > 0 ? by : 0, watches, List.copyOf(sentAfter));
        });
        said(done).ifPresent(LOG::warn);
        return done;
    }

    /**
     * Moves {@link #SENT} past the highest numbers known outside the dump, which restore.sh writes on the database it restored
     * ({@code ALTER DATABASE … SET lumnik.sent_up_to = '<event>,<generation>'}): whether the hub sees a move or not, and never
     * back. The last number of each when one moved; empty when none did.
     */
    private static List<Long> goOnPastTheBound(Connection c) {
        Optional<String> bound = Jdbc.queryOne(c, LABEL, "SELECT split_part(v, '=', 2) FROM pg_db_role_setting s "
            + "JOIN pg_database d ON d.oid = s.setdatabase, unnest(s.setconfig) v WHERE d.datname = current_database() "
            + "AND s.setrole = 0 AND v LIKE 'lumnik.sent\\_up\\_to=%'", ps -> { }, rs -> rs.getString(1));
        if (bound.isEmpty()) return List.of();
        if (!BOUND.matcher(bound.get()).matches())
            throw new IllegalStateException("lumnik.sent_up_to, set on this database, is not <event>,<generation>: two whole "
                + "numbers, the highest already sent (docs/operations/backup-restore.md#restore)");
        String[] highest = bound.get().split(",");
        boolean moved = false;
        List<Long> last = new ArrayList<>();
        for (int i = 0; i < SENT.size(); i++) {
            Column sent = SENT.get(i);
            long to = Long.parseLong(highest[i]);
            moved |= to > 0 && Jdbc.exists(c, LABEL, "SELECT setval(q.s, ?) FROM (SELECT pg_get_serial_sequence(?, ?)::regclass) "
                + "q(s) WHERE coalesce(pg_sequence_last_value(q.s), 0) < ?", ps -> {
                    ps.setLong(1, to);
                    ps.setString(2, sent.table());
                    ps.setString(3, sent.name());
                    ps.setLong(4, to);
                });
            last.add(Jdbc.queryOne(c, LABEL, "SELECT coalesce(pg_sequence_last_value(pg_get_serial_sequence(?, ?)::regclass), 0)",
                ps -> {
                    ps.setString(1, sent.table());
                    ps.setString(2, sent.name());
                }, rs -> rs.getLong(1)).orElseThrow());
        }
        return moved ? List.copyOf(last) : List.of();
    }

    /** What the log says of a repair: whenever the numbers moved, whatever there was to shift; empty when they did not. */
    static Optional<String> said(Repair done) {
        if (done.sentAfter().isEmpty()) return Optional.empty();
        return Optional.of(("This database was restored: %d stored transaction id(s) were shifted by -%d so the order of every "
            + "event is kept and the events written from now on come after them; %d Workflow entry watch(es) take "
            + "their baseline again (#2277). What was still to be sent when it was backed up is sent now, a second time "
            + "if it left after the backup: see what to check after a restore, docs/operations/backup-restore.md. The "
            + "numbers of events go on after %d and those of metric results after %d: one already sent is given again "
            + "only if it is higher (#2845).").formatted(done.shifted(), done.by(), done.watches(),
            done.sentAfter().getFirst(), done.sentAfter().getLast()));
    }

    /** Where the ids were given: the cluster (null when unreadable) and the database's OID inside it. */
    record Identity(Long cluster, long database) {}

    /**
     * The cluster's own identity, which a new cluster never shares, even when it gives the database the same OID. A
     * server that does not let the hub read it (a managed service may restrict pg_control_system) leaves the database's
     * OID alone to decide, and the log says so once.
     */
    Long clusterId() {
        try {
            return Jdbc.queryOne(adminDs, LABEL, "SELECT system_identifier FROM pg_control_system()", ps -> { },
                rs -> rs.getLong(1)).orElse(null);
        } catch (RuntimeException e) {
            LOG.warnf("The hub cannot read this PostgreSQL server's identity (pg_control_system): a restore is told "
                + "from the database's OID alone, which a new server may give again (#2277).");
            return null;
        }
    }

    /** Whether a stored id, or a baseline snapshot, reaches the ids this database has not given yet. */
    private static boolean storedAboveNext(Connection c) {
        StringBuilder sql = new StringBuilder("SELECT ");
        for (Column column : COLUMNS) {
            sql.append("EXISTS (SELECT 1 FROM ").append(column.table()).append(" WHERE ").append(column.name())
                .append(" >= ").append(EventOutboxRow.NEXT_XACT).append(") OR ");
        }
        sql.append("EXISTS (SELECT 1 FROM ").append(SNAPSHOT.table()).append(" WHERE pg_snapshot_xmax(")
            .append(SNAPSHOT.name()).append(")::text::bigint > ").append(EventOutboxRow.NEXT_XACT).append(")");
        return Jdbc.queryOne(c, LABEL, sql.toString(), ps -> { }, rs -> rs.getBoolean(1)).orElseThrow();
    }
}
