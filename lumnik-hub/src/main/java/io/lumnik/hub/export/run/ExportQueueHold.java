package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.run.Backoff;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * An Export's queue of entry deliveries held by its destination (#2234, spec 2026-11-30 §10): paused while the
 * destination cannot be reached — its head is tried again at {@code next_attempt_at}, the metric's backoff — or
 * suspended while it refuses the configuration, until a re-apply or {@code lm export resume}. A row exists only while
 * the queue is held. Statements on the caller's connection and transaction, as {@link ExportObligations}'.
 */
public final class ExportQueueHold {

    private ExportQueueHold() {}

    /**
     * A held queue as every screen shows it: {@code paused} or {@code suspended}, the cause (the failure reason of the
     * attempt that held it, {@code runId}), the destination failures in a row, the next attempt (paused only), since
     * when, and how many deliveries wait.
     */
    public record Hold(String state, UUID runId, String cause, int failures, Instant nextAttemptAt, Instant since,
                       int waiting) {}

    /** What a release left: the state ({@code paused}, {@code suspended}) and the deliveries then waiting. */
    public record Released(String state, int waiting) {}

    /**
     * Holds the queue after the attempt {@code runId} failed: paused with the backoff ({@link Backoff}, counting the
     * failures in a row), or suspended with no next attempt. {@code since} stays the first hold's.
     */
    public static void hold(Connection c, long tenant, String export, UUID runId, QueueReaction reaction) {
        boolean paused = switch (reaction) {
            case PAUSE -> true;
            case SUSPEND -> false;
            case GO_ON -> throw new IllegalArgumentException("a queue that goes on is not held");
        };
        String state = paused ? "'Paused'" : "'Suspended'";
        Jdbc.update(c, "ExportQueueHold.hold", "INSERT INTO connector.export_queue_hold (tenant_id, export_name, state, "
                + "run_id, failures, next_attempt_at) VALUES (?, ?, " + state + ", ?, 1, "
                + (paused ? Backoff.nextAttemptAt("0") : "NULL") + ") ON CONFLICT (tenant_id, export_name) DO UPDATE "
                + "SET state = " + state + ", run_id = excluded.run_id, next_attempt_at = "
                + (paused ? Backoff.nextAttemptAt("connector.export_queue_hold.failures") : "NULL")
                + ", failures = connector.export_queue_hold.failures + 1", ps -> {
            ps.setLong(1, tenant);
            ps.setString(2, export);
            ps.setObject(3, runId);
        });
    }

    /**
     * Releases the queue; what it left, empty when it was not held. One statement: the count and the delete read one
     * snapshot of the caller's transaction.
     */
    public static Optional<Released> release(Connection c, long tenant, String export) {
        return Jdbc.queryOne(c, "ExportQueueHold.release", "WITH gone AS (DELETE FROM connector.export_queue_hold "
                + "WHERE tenant_id = ? AND export_name = ? RETURNING state) SELECT lower(state), (SELECT count(*) "
                + "FROM " + ExportObligations.OWED_BY_STORED + " WHERE o.tenant_id = ? AND o.export_name = ? AND o."
                + ExportObligations.IS_PENDING + ") FROM gone",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, export);
                ps.setLong(3, tenant);
                ps.setString(4, export);
            },
            rs -> new Released(rs.getString(1), rs.getInt(2)));
    }

    private static final String SELECT = "SELECT h.export_name, lower(h.state), h.run_id, r.failure_reason, "
        + "h.failures, h.next_attempt_at, h.since, (SELECT count(*) FROM connector.export_obligation o "
        + "WHERE o.tenant_id = h.tenant_id AND o.export_name = h.export_name AND o.export_id = m.id AND o."
        + ExportObligations.IS_PENDING + ") "
        + "FROM connector.export_queue_hold h LEFT JOIN connector.export_run r "
        + "ON r.tenant_id = h.tenant_id AND r.id = h.run_id "
        // the Export held now: its deliveries are the ones counted (#2394)
        + "LEFT JOIN connector.export_manifest m ON m.tenant_id = h.tenant_id AND m.name = h.export_name "
        + "WHERE h.tenant_id = ?";

    public static Optional<Hold> find(Connection c, long tenant, String export) {
        return Jdbc.queryOne(c, "ExportQueueHold.find", SELECT + " AND h.export_name = ?", ps -> {
            ps.setLong(1, tenant);
            ps.setString(2, export);
        }, ExportQueueHold::hold);
    }

    /** Every held queue of the tenant, by Export name. */
    public static Map<String, Hold> all(Connection c, long tenant) {
        Map<String, Hold> held = new LinkedHashMap<>();
        Jdbc.query(c, "ExportQueueHold.all", SELECT, ps -> ps.setLong(1, tenant), rs -> Map.entry(rs.getString(1), hold(rs)))
            .forEach(e -> held.put(e.getKey(), e.getValue()));
        return held;
    }

    private static Hold hold(ResultSet rs) throws SQLException {
        return new Hold(rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4), rs.getInt(5),
            Jdbc.instant(rs, 6), Jdbc.instant(rs, 7), rs.getInt(8));
    }
}
