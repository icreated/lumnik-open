package io.lumnik.hub.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.process.EntityProcessTargets;
import io.lumnik.hub.process.ProcessManifestStore;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;

/**
 * Emission gate for per-row data events: does ANY active subscription on this tenant
 * want data.row.changed for this table? Three subscription sources are consulted — webhook
 * endpoints, notification rules, and kind:Process manifests (on the table, or on a match: Entity
 * fusing it) — per write() batch (cheap: indexed selects per chunk). entity_filter narrows both webhook endpoints and notification rules
 * (shared {@link EntityFilters} contract). Admin DS: the writer runs outside a tenant session.
 */
@ApplicationScoped
public class RowEventGate {

    public static final String DATA_ROW_CHANGED = "data.row.changed";

    /**
     * Rows of a key left a table, and the run brought none (#2837): what the other sources hold of the fused row now shows,
     * and may enter a condition no write tells of. Written for the Processes on an Entity over the table, and theirs alone
     * ({@link EventPatterns#INTERNAL}). It carries the key, {@link Emission#leaving}: the row is gone.
     */
    public static final String ROW_LEFT = EventPatterns.INTERNAL;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Inject EntityProcessTargets entityTargets;

    /**
     * What a write to {@code table} stages: whether it emits {@code data.row.changed} at all, and which of its columns
     * each event carries beside its payload — the key and status of every enabled Workflow with entries on it (#2232).
     * Columns carried make it emit.
     *
     * @param leaving the columns a {@link #ROW_LEFT} carries, empty when no process listens on an Entity over the table
     */
    public record Emission(boolean emits, List<String> carried, List<String> leaving) {}

    /** How often a write asks again when who listens keeps changing under it. */
    private static final int ASKS = 5;

    /**
     * {@code write} with what a write to {@code table} stages, done again when who listens changed before its transaction
     * ({@link #hold}): the rows of a write that answered « nobody » would land with no event, and a Process applied
     * meanwhile would never see them (#2876).
     */
    public <T> T told(Long tenantId, String table, Function<Emission, T> write) {
        for (int ask = 1; ; ask++) {
            try {
                return write.apply(emission(tenantId, table));
            } catch (RuntimeException e) {
                if (ask == ASKS || Throwables.causeChain(e).stream().noneMatch(ListenersChanged.class::isInstance)) throw e;
            }
        }
    }

    /**
     * Called by the write {@link #told} runs, first thing in its transaction {@code tx}: who listens cannot change unseen
     * any more until it ends. A Process takes its starting point under the same lock taken whole ({@link #writesOver}), so
     * it waits for this write, whose rows it then reads; one that began before is seen here, and the write asks again.
     */
    public void hold(Connection tx, long tenantId, String table, Emission told) {
        Jdbc.advisoryXactLockShared(tx, "RowEventGate.hold", listenersKey(tenantId, table));
        // The Entities this node knows, never a reload: that takes a second connection while this one is held (#2576). Behind
        // the table, another hub instance having applied one, they answer for what is no more: the write asks again.
        Read now = read(tx, tenantId, table);
        if (now.entities() != null && !entityTargets.follows(now.entities())
            || !answer(now, entityTargets.knownKeyColumns(tenantId, table, now.views())).equals(told)) throw new ListenersChanged();
    }

    /**
     * Whether every write to {@code table} that asked who listens before now has ended, waiting for them {@code patience} at
     * most. Those that begin meanwhile wait too, as long.
     */
    public static boolean writesOver(AgroalDataSource admin, long tenantId, String table, Duration patience) {
        try {
            Jdbc.transaction(admin, "RowEventGate.writesOver", c -> {
                Jdbc.lockTimeout(c, "RowEventGate.writesOver", patience);
                Jdbc.advisoryXactLock(c, "RowEventGate.writesOver", listenersKey(tenantId, table));
            });
            return true;
        } catch (RuntimeException e) {
            if (Jdbc.LOCK_NOT_AVAILABLE.equals(Jdbc.sqlStateOf(e))) return false;
            throw e;
        }
    }

    private static String listenersKey(long tenantId, String table) {
        return "row-listeners:" + table + ":" + tenantId;
    }

    /** Who listens to a table changed between the ask and the write (#2876): the write is undone, and asks again. */
    static final class ListenersChanged extends TransientFailureException implements AuthoredRunFailure {
        ListenersChanged() {
            super("who listens to the table kept changing while the batch was written: no row of it was kept", null);
        }
    }

    public boolean enabled(Long tenantId, String table) {
        return emission(tenantId, table).emits();
    }

    public Emission emission(Long tenantId, String table) {
        try {
            Read read;
            try (Connection c = adminDs.getConnection()) {
                read = read(c, tenantId, table);
            }
            if (read.entities() != null) entityTargets.follow(read.entities());
            return answer(read, entityTargets.keyColumns(tenantId, table, read.views()));
        } catch (Exception e) {
            // Could not tell is not "no" (#2627): that answer landed the rows without their events, which no later run
            // sends.
            throw unread(table, e);
        }
    }

    /**
     * What the database says of who listens to a table; {@code views}, the Entity views the tenant's processes watch;
     * {@code entities}, which definitions are stored ({@link EntityRegistry#fingerprint}), null when no process watches one.
     */
    private record Read(List<String> carried, boolean subscribed, List<String> views, String entities) {}

    private static Read read(Connection c, long tenantId, String table) {
        List<String> carried = carried(c, tenantId, table);
        List<String> views = ProcessManifestStore.enabledEntityViews(c, tenantId);
        return new Read(carried, !carried.isEmpty() || subscribed(c, tenantId, table), views,
            views.isEmpty() ? null : EntityRegistry.fingerprint(c));
    }

    /** {@code leaving}: a process on an Entity wants the changes of the tables the Entity fuses (#1833). */
    private static Emission answer(Read read, List<String> leaving) {
        return new Emission(read.subscribed() || !leaving.isEmpty(), read.carried(), leaving);
    }

    /**
     * Why the subscriptions of {@code table} could not be read, in words. A bare {@link SQLException} is the pool's: every
     * statement here goes through {@link Jdbc}, which wraps its own.
     */
    static SubscriptionsUnread unread(String table, Exception e) {
        return new SubscriptionsUnread(table, e instanceof SQLException ? "no database connection was available"
            : Jdbc.forReader(Jdbc.failureText("RowEventGate.emission", e)), e);
    }

    /**
     * The subscriptions of a table could not be read (#2627) — a pool run dry, a statement refused: the write that asked
     * fails before writing its rows to the table. Transient: the next run writes them with their events.
     */
    public static final class SubscriptionsUnread extends TransientFailureException implements AuthoredRunFailure {
        SubscriptionsUnread(String table, String why, Exception cause) {
            super("the event subscriptions of " + table + " could not be read (" + why
                + "): no row of this batch was written to it, so none lands without its event", cause);
        }
    }

    /** The key and status columns of the tenant's enabled Workflows with entries on {@code table}, each once. */
    private static List<String> carried(Connection c, Long tenantId, String table) {
        return Jdbc.query(c, "RowEventGate workflow entries",
            "SELECT entries_key, on_column FROM core.workflow_manifest "
                + "WHERE tenant_id = ? AND on_table = ? AND enabled AND entries_key IS NOT NULL ORDER BY name",
            ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, table);
            },
            rs -> List.of(rs.getString(1), rs.getString(2)))
            .stream().flatMap(List::stream).distinct().toList();
    }

    private static boolean subscribed(Connection c, Long tenantId, String table) {
        if (Jdbc.query(c, "RowEventGate webhook endpoints",
            "SELECT event_types, entity_filter FROM core.webhook_endpoint "
            + "WHERE tenant_id = ? AND enabled = TRUE AND archived_at IS NULL AND deleted_at IS NULL",
            ps -> ps.setLong(1, tenantId), rs -> {
                Array arr = rs.getArray(1);
                if (arr == null) return false; // event_types is NOT NULL, but never NPE on drift
                return EntityFilters.passes(rs.getString(2), table) && matchesAny((String[]) arr.getArray());
            }).contains(true)) return true;
        if (Jdbc.query(c, "RowEventGate notification rules",
            "SELECT event_pattern, entity_filter FROM core.notification_rule "
            + "WHERE tenant_id = ? AND enabled = TRUE",
            ps -> ps.setLong(1, tenantId),
            rs -> matchesRowChanged(rs.getString(1)) && EntityFilters.passes(rs.getString(2), table)).contains(true)) return true;
        return Jdbc.exists(c, "RowEventGate process manifests",
            "SELECT 1 FROM core.process_manifest "
            + "WHERE tenant_id = ? AND enabled AND on_table = ? LIMIT 1", ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, table);
            });
    }

    private static boolean matchesAny(String[] patterns) {
        for (String p : patterns) if (matchesRowChanged(p)) return true;
        return false;
    }

    /**
     * Does this subscription pattern reach {@code data.row.changed}? Same contract as
     * {@link EventPatterns}: exact, or "prefix.*".
     *
     * <p>Public because it is also the question a write door must ask before judging an
     * {@code entity_filter}: only for THIS event family is the entity a table a connector's row
     * writer fills. A {@code decision.dormant.*} rule's entity is the workflow's watched table,
     * which may be a fused view — refusing that on the row-event rule would be a false refusal.
     */
    public static boolean matchesRowChanged(String p) {
        return EventPatterns.matches(p, DATA_ROW_CHANGED);
    }
}
