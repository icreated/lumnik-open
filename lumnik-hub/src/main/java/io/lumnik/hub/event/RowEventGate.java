package io.lumnik.hub.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.process.EntityProcessTargets;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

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
    public record Emission(boolean emits, List<String> carried, List<String> leaving) {
        static final Emission NONE = new Emission(false, List.of(), List.of());
    }

    public boolean enabled(Long tenantId, String table) {
        return emission(tenantId, table).emits();
    }

    public Emission emission(Long tenantId, String table) {
        try {
            List<String> carried;
            boolean subscribed;
            try (Connection c = adminDs.getConnection()) {
                carried = carried(c, tenantId, table);
                subscribed = !carried.isEmpty() || subscribed(c, tenantId, table);
            }
            // a process on an Entity wants the changes of the tables the Entity fuses (#1833)
            List<String> leaving = entityTargets.keyColumns(tenantId, table);
            return subscribed || !leaving.isEmpty() ? new Emission(true, carried, leaving) : Emission.NONE;
        } catch (Exception e) {
            // Could not tell is not "no" (#2627): that answer landed the rows without their events, which no later run
            // sends.
            throw unread(table, e);
        }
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
