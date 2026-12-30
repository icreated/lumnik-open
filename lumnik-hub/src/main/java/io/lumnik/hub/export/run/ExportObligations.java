package io.lumnik.hub.export.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.ExportManifest;
import io.lumnik.hub.export.ExportManifestStore;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The deliveries owed by Exports on a Workflow entry (#2233, {@code connector.export_obligation}, V111), on a
 * connection the caller holds — the consumer's and the drainer's, on the admin datasource, every statement binding
 * its tenant. A delivery holds the fact and the subscription it was reserved under, never the Export's definition:
 * a run freezes that when it takes the delivery. {@code Pending} waits; {@code Taken} names the run that took it last,
 * whose status says the rest.
 */
public final class ExportObligations {

    static final String PENDING = "Pending";
    /**
     * The waiting deliveries, as a literal: a count over a tenant's Export must match the partial index
     * ({@code WHERE status = 'Pending'}), which a bound value would not once the plan turns generic (#2234).
     */
    static final String IS_PENDING = "status = '" + PENDING + "'";
    static final String TAKEN = "Taken";
    /**
     * The deliveries {@code o} the Export stored under their name owes, joined once to it as {@code m} (#2394): a count
     * shown with an Export never counts what an Export removed before it left behind. Its statement qualifies every
     * column, since both tables carry {@code tenant_id}.
     */
    static final String OWED_BY_STORED = "connector.export_obligation o JOIN connector.export_manifest m "
        + "ON m.tenant_id = o.tenant_id AND m.name = o.export_name AND m.id = o.export_id";
    /** A metric delivery with nothing to send: its result was already handled at this address (#2242). */
    static final String CLOSED = "Closed";

    private ExportObligations() {}

    /** A delivery the drainer takes: an entry's document, or a metric's newest result (#2242). */
    public sealed interface Delivery permits Obligation, MetricDelivery {
        UUID id();

        long tenantId();

        String exportName();

        /** The Export that owes it (#2394): one removed, then applied again under its name, owes nothing of it. */
        UUID exportId();
    }

    /**
     * A metric's newest result owed to an Export (#2242): which result is read when its run reads it, so it names the
     * metric only. While it waits, {@code runId} is the run its next attempt retries (null for a hand run), and
     * {@code attempts} how many came before. {@code eventId} is the publication that reserved it (#2243), null when a
     * person did ({@code lm export run}, {@code lm export retry}).
     */
    public record MetricDelivery(UUID id, long tenantId, String exportName, String metric, String scope, int attempts,
                                 UUID runId, Long eventId, UUID exportId) implements Delivery {

        /** Reserved by a publication, so it holds only while the Export subscribes; else a person reserved it. */
        public boolean bySubscription() {
            return eventId != null;
        }
    }

    /**
     * One delivery: the fact ({@code event*}, the document, {@code observedAt}), the subscription it was reserved
     * under, and {@code runId}, the run that took it last (kept when a retry puts it back to waiting: the next
     * attempt's {@code retry_of}).
     */
    public record Obligation(UUID id, long tenantId, String exportName, long eventId, long eventXact, String docKey,
                             long entrySeq, Instant observedAt, String workflow, String entry, String entityName,
                             String scope, int attempts, UUID runId, UUID exportId) implements Delivery {

        /** The cause of the run that delivers it. */
        public RunCause.Entered cause() {
            return new RunCause.Entered(eventId, docKey, entrySeq, observedAt);
        }

        /**
         * The Export still subscribes as it did when this delivery was reserved: the same entry, entity and scope. One
         * rule for the drainer (else the delivery fails {@code definition}) and the retry door (else it is refused).
         */
        public boolean reservedUnder(ExportManifestStore.Row row) {
            return new ExportManifest.On(workflow, entry).equals(row.on()) && row.entityName().equals(entityName)
                && row.scope().equals(scope);
        }
    }

    /**
     * An Export subscribed to one entry, as the consumer reserves for it: {@code onXact} is the apply's transaction
     * id — a fact is owed when its event comes after it.
     */
    public record Subscriber(UUID exportId, String name, String scope, String entityName, String destinationKind,
                             String yaml, long onXact) {}

    /**
     * An Export subscribed to a metric's publication (#2243), as {@code export-metrics} reserves for it: {@code onXact}
     * is the apply's transaction id — a publication is owed when its event comes after it.
     */
    public record MetricSubscriber(UUID exportId, String name, String scope, String metric, String destinationKind,
                                   String yaml, long onXact) {}

    /** A row of {@code ExportEntryDrainer.NEXT}: a metric's delivery when it names a metric, else an entry's. */
    static Delivery delivery(ResultSet rs) throws SQLException {
        String metric = rs.getString(15);
        if (metric == null) return obligation(rs);
        return new MetricDelivery(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3), metric, rs.getString(12),
            rs.getInt(13), rs.getObject(14, UUID.class), rs.getObject(4, Long.class), rs.getObject(16, UUID.class));
    }

    /** An entry's delivery, as {@link #COLUMNS} reads it. */
    static Obligation obligation(ResultSet rs) throws SQLException {
        return new Obligation(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3), rs.getLong(4),
            rs.getLong(5), rs.getString(6), rs.getLong(7), Jdbc.instant(rs, 8), rs.getString(9), rs.getString(10),
            rs.getString(11), rs.getString(12), rs.getInt(13), rs.getObject(14, UUID.class), rs.getObject(16, UUID.class));
    }

    /** The tenant's Exports subscribed to {@code workflow}'s {@code entry}. */
    public static List<Subscriber> subscribers(Connection c, long tenant, String workflow, String entry) {
        return Jdbc.query(c, "ExportObligations.subscribers", "SELECT id, name, scope, entity_name, destination_kind, "
                + "yaml_text, on_xact FROM connector.export_manifest WHERE tenant_id = ? AND on_workflow = ? "
                + "AND on_entry = ? ORDER BY name",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, workflow);
                ps.setString(3, entry);
            },
            rs -> new Subscriber(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getLong(7)));
    }

    /** Reserves the delivery; its id when this call wrote it, empty when it was already reserved (a replay). */
    public static Optional<UUID> reserve(Connection c, Obligation o) {
        return Jdbc.queryOne(c, "ExportObligations.reserve", "INSERT INTO connector.export_obligation (tenant_id, "
                + "export_name, event_id, event_xact, doc_key, entry_seq, observed_at, workflow, entry, entity_name, "
                + "scope, status, export_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (tenant_id, export_name, event_id) DO NOTHING RETURNING id",
            ps -> {
                ps.setLong(1, o.tenantId());
                ps.setString(2, o.exportName());
                ps.setLong(3, o.eventId());
                ps.setLong(4, o.eventXact());
                ps.setString(5, o.docKey());
                ps.setLong(6, o.entrySeq());
                ps.setObject(7, o.observedAt().atOffset(ZoneOffset.UTC));
                ps.setString(8, o.workflow());
                ps.setString(9, o.entry());
                ps.setString(10, o.entityName());
                ps.setString(11, o.scope());
                ps.setString(12, PENDING);
                ps.setObject(13, o.exportId());
            },
            rs -> rs.getObject(1, UUID.class));
    }

    /**
     * A delivery still waiting, as {@code lm export runs} shows it: the document and when it entered, or the metric
     * whose newest result it sends (#2242), with no document.
     */
    public record Pending(long eventId, String docKey, long entrySeq, Instant observedAt,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String metric) {}

    /** The columns {@link #obligation} reads, in its order. */
    static final String COLUMNS = "id, tenant_id, export_name, event_id, event_xact, doc_key, entry_seq, "
        + "observed_at, workflow, entry, entity_name, scope, attempts, run_id, metric, export_id";

    /** The delivery of {@code eventId} the Export {@code exportId} owes: what a retry of one of its runs acts on. */
    public static Optional<Obligation> ofEvent(Connection c, long tenant, String export, UUID exportId, long eventId) {
        return Jdbc.queryOne(c, "ExportObligations.ofEvent", "SELECT " + COLUMNS + " "
                + "FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ? AND export_id = ? "
                + "AND event_id = ?",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, export);
                ps.setObject(3, exportId);
                ps.setLong(4, eventId);
            },
            ExportObligations::obligation);
    }

    /**
     * Puts a delivery whose last run failed back to waiting: the oldest of its Export's, by its fact, so the drainer
     * takes it next. Only from {@code takenBy}, the run the caller read: false when the delivery moved meanwhile.
     */
    public static boolean requeue(Connection c, long tenant, String export, long eventId, UUID takenBy) {
        return Jdbc.update(c, "ExportObligations.requeue", "UPDATE connector.export_obligation SET status = ?, "
                + "updated_at = now() WHERE tenant_id = ? AND export_name = ? AND event_id = ? AND status = ? "
                + "AND run_id = ?",
            ps -> {
                ps.setString(1, PENDING);
                ps.setLong(2, tenant);
                ps.setString(3, export);
                ps.setLong(4, eventId);
                ps.setString(5, TAKEN);
                ps.setObject(6, takenBy);
            }) == 1;
    }

    /** The deliveries of an Export that wait: those that take its definition, and those that will fail at their turn. */
    public record Waiting(int taking, int failing) {}

    /**
     * How the deliveries of {@code export} that wait stand against its subscription now ({@code on}, {@code entity},
     * {@code scope}): one reserved under another entry, entity or scope fails {@code definition} when its turn comes.
     */
    public static Waiting waiting(Connection c, long tenant, String export, ExportManifest.On on, String entity,
                                  String scope) {
        return Jdbc.queryOne(c, "ExportObligations.waiting", "SELECT count(*) FILTER (WHERE o.workflow = ? "
                + "AND o.entry = ? AND o.entity_name = ? AND o.scope = ?), count(*) FROM " + OWED_BY_STORED
                + " WHERE o.tenant_id = ? AND o.export_name = ? AND o.status = ?",
            ps -> {
                ps.setString(1, on == null ? null : on.workflow());
                ps.setString(2, on == null ? null : on.entry());
                ps.setString(3, entity);
                ps.setString(4, scope);
                ps.setLong(5, tenant);
                ps.setString(6, export);
                ps.setString(7, PENDING);
            },
            rs -> new Waiting(rs.getInt(1), rs.getInt(2) - rs.getInt(1))).orElse(new Waiting(0, 0));
    }

    /**
     * The deliveries of {@code export} still waiting, in the order they will leave — those reserved under
     * {@code scope}, the Export's now: a key reserved under another scope is never shown to a caller of this one.
     */
    public static List<Pending> pending(Connection c, long tenant, String export, UUID exportId, String scope) {
        return Jdbc.query(c, "ExportObligations.pending", "SELECT event_id, doc_key, entry_seq, observed_at, metric "
                + "FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ? AND export_id = ? "
                + "AND status = ? AND scope = ? ORDER BY event_xact, event_id",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, export);
                ps.setObject(3, exportId);
                ps.setString(4, PENDING);
                ps.setString(5, scope);
            },
            rs -> new Pending(rs.getLong(1), rs.getString(2), rs.getLong(3), Jdbc.instant(rs, 4), rs.getString(5)));
    }

    /** How many deliveries wait, by Export, in the tenant (#2234: {@code lm export list}). */
    public static Map<String, Integer> pendingByExport(Connection c, long tenant) {
        return countByExport(c, "ExportObligations.pendingByExport", "SELECT o.export_name, count(*) FROM " + OWED_BY_STORED
            + " WHERE o.tenant_id = ? AND o." + IS_PENDING + " GROUP BY o.export_name", ps -> ps.setLong(1, tenant));
    }

    /**
     * How many documents failed and were not delivered since, by Export, in the tenant (#2843): the last run alone hides
     * one behind the next document's success. Counted until a run delivers it: while it waits for its next attempt, which
     * keeps the failed run's id, and while that attempt runs. A document whose subscription the Export no longer has is
     * not its own to send ({@link Obligation#reservedUnder}), and a metric's failed result is the next one's to replace:
     * neither counts.
     */
    public static Map<String, Integer> undeliveredByExport(Connection c, long tenant) {
        return countByExport(c, "ExportObligations.undeliveredByExport", "SELECT o.export_name, count(*) FROM "
            + OWED_BY_STORED + " JOIN connector.export_run r ON r.tenant_id = o.tenant_id AND r.id = o.run_id "
            + "WHERE o.tenant_id = ? AND (r.status = ? OR r.status <> ? AND o.attempts > 1) "
            + "AND o.workflow = m.on_workflow AND o.entry = m.on_entry AND o.entity_name = m.entity_name "
            + "AND o.scope = m.scope GROUP BY o.export_name",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, ExportRunStatus.FAILED.sqlValue());
                ps.setString(3, ExportRunStatus.COMPLETED.sqlValue());
            });
    }

    /** {@code sql}'s rows, an Export's name then a count, by name. */
    private static Map<String, Integer> countByExport(Connection c, String label, String sql, Jdbc.Binder binder) {
        Map<String, Integer> counts = new HashMap<>();
        Jdbc.query(c, label, sql, binder, rs -> Map.entry(rs.getString(1), rs.getInt(2)))
            .forEach(e -> counts.put(e.getKey(), e.getValue()));
        return counts;
    }

    /**
     * Reserves a delivery of {@code metric}'s newest result to {@code export} (#2242); its id, empty when one already
     * waits (at most one does, by index). {@code retryOf} and {@code attemptsBefore} are a retry's lineage — the failed
     * run and its attempt — which the drainer reads before it takes the delivery; a hand run passes {@code null, 0}.
     * Its place in the drainer's order is this transaction's id.
     */
    public static Optional<UUID> reserveMetric(Connection c, long tenant, String export, UUID exportId, String metric,
                                               String scope, UUID retryOf, int attemptsBefore) {
        return insertMetric(c, tenant, export, exportId, metric, scope, null, null, retryOf, attemptsBefore);
    }

    /**
     * One metric delivery written, waiting, owed by {@code exportId}: a person's ({@code eventId} null, placed at this
     * transaction's id) or a publication's (placed at its event's). Empty when one already waits, or this event already
     * reserved one. The one place a waiting metric delivery has is its Export's, by id (#2394): one the removed Export
     * left waiting never holds the place of the Export applied again under its name — the drainer drops it.
     */
    private static Optional<UUID> insertMetric(Connection c, long tenant, String export, UUID exportId, String metric,
                                               String scope, Long eventId, Long eventXact, UUID retryOf,
                                               int attemptsBefore) {
        String name = export.toLowerCase(Locale.ROOT);
        return Jdbc.queryOne(c, "ExportObligations.insertMetric", "INSERT INTO connector.export_obligation (tenant_id, "
                + "export_name, event_id, event_xact, metric, scope, status, run_id, attempts, export_id) "
                + "VALUES (?, ?, ?, coalesce(?, pg_current_xact_id()::text::bigint), ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT DO NOTHING RETURNING id",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
                ps.setObject(3, eventId, Types.BIGINT);
                ps.setObject(4, eventXact, Types.BIGINT);
                ps.setString(5, metric);
                ps.setString(6, scope);
                ps.setString(7, PENDING);
                ps.setObject(8, retryOf);
                ps.setInt(9, attemptsBefore);
                ps.setObject(10, exportId);
            },
            rs -> rs.getObject(1, UUID.class));
    }

    /** The tenant's Exports subscribed to {@code metric}'s publication (#2243). */
    public static List<MetricSubscriber> metricSubscribers(Connection c, long tenant, String metric) {
        return Jdbc.query(c, "ExportObligations.metricSubscribers", "SELECT id, name, scope, on_metric, destination_kind, "
                + "yaml_text, on_xact FROM connector.export_manifest WHERE tenant_id = ? AND on_metric = ? ORDER BY name",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            },
            rs -> new MetricSubscriber(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getLong(7)));
    }

    /**
     * Reserves a delivery of {@code metric}'s newest result to {@code export} for the publication {@code eventId}
     * (#2243): its id, empty when one already waits (at most one does) or this event already reserved one (a replay).
     * Its place in the drainer's order is the event's.
     */
    public static Optional<UUID> reservePublished(Connection c, long tenant, String export, UUID exportId, String metric,
                                                  String scope, long eventId, long eventXact) {
        return insertMetric(c, tenant, export, exportId, metric, scope, eventId, eventXact, null, 0);
    }

    /**
     * A waiting metric delivery that has nothing to send (#2242): its result was already handled at this address by
     * {@code handledBy}, which it now names. Never deleted, so a hand run's {@code --wait} still finds it.
     */
    public static void close(Connection c, long tenant, UUID id, UUID handledBy) {
        Jdbc.update(c, "ExportObligations.close", "UPDATE connector.export_obligation SET status = ?, run_id = ?, "
                + "updated_at = now() WHERE tenant_id = ? AND id = ? AND status = ?",
            ps -> {
                ps.setString(1, CLOSED);
                ps.setObject(2, handledBy);
                ps.setLong(3, tenant);
                ps.setObject(4, id);
                ps.setString(5, PENDING);
            });
    }

    /**
     * Write-locks a waiting delivery in the caller's transaction, changing nothing (#2243): a row lock alone does not
     * stop a publication's reservation, which then meets the delivery waiting and adds nothing; an update does — that
     * reservation waits for this transaction, then finds whether the delivery still waits.
     */
    public static void writeLock(Connection c, long tenant, UUID id) {
        Jdbc.update(c, "ExportObligations.writeLock", "UPDATE connector.export_obligation SET updated_at = now() "
                + "WHERE tenant_id = ? AND id = ?",
            ps -> {
                ps.setLong(1, tenant);
                ps.setObject(2, id);
            });
    }

    /**
     * Puts back to waiting the delivery {@code runId} took, while it is still {@code Taken} by it (#2242): a metric
     * delivery's identity at the end of its run, since its cause names no event. A run takes one delivery per attempt,
     * so the match is that delivery. When another delivery of the Export was reserved while the run was in flight, that
     * one already carries the newest result (spec 2026-12-01 §6, at most one waits): it takes the failed attempt's
     * lineage — its next run is the retry of {@code runId} — and the taken one stays as it is, taken by the run that
     * failed. False when nothing was put back.
     */
    public static boolean requeueTakenBy(Connection c, long tenant, String export, UUID runId) {
        String name = export.toLowerCase(Locale.ROOT);
        int inherited = Jdbc.update(c, "ExportObligations.inheritLineage", "UPDATE connector.export_obligation w "
                + "SET run_id = coalesce(w.run_id, t.run_id), attempts = greatest(w.attempts, t.attempts), "
                + "updated_at = now() FROM connector.export_obligation t WHERE t.tenant_id = ? AND t.export_name = ? "
                + "AND t.run_id = ? AND t.status = ? AND w.tenant_id = t.tenant_id AND w.export_name = t.export_name "
                + "AND w.metric IS NOT NULL AND w.status = ?",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
                ps.setObject(3, runId);
                ps.setString(4, TAKEN);
                ps.setString(5, PENDING);
            });
        if (inherited > 0) return false;
        return Jdbc.update(c, "ExportObligations.requeueTakenBy", "UPDATE connector.export_obligation SET status = ?, "
                + "updated_at = now() WHERE tenant_id = ? AND export_name = ? AND run_id = ? AND status = ?",
            ps -> {
                ps.setString(1, PENDING);
                ps.setLong(2, tenant);
                ps.setString(3, name);
                ps.setObject(4, runId);
                ps.setString(5, TAKEN);
            }) == 1;
    }

    /**
     * Drops the deliveries of {@code export} still waiting (#2394: its removal). Those taken stay, with the runs that
     * took them. One a drainer holds is skipped, never waited for: the drainer waits for the removal's lock on the
     * Export, and then drops it itself ({@link #drop}).
     */
    public static void dropWaiting(Connection c, long tenant, String export) {
        Jdbc.update(c, "ExportObligations.dropWaiting", "DELETE FROM connector.export_obligation WHERE id IN "
                + "(SELECT id FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ? AND "
                + IS_PENDING + " FOR UPDATE SKIP LOCKED)",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, export.toLowerCase(Locale.ROOT));
            });
    }

    /** Drops one waiting delivery: no Export stored now owes it (#2394). */
    public static void drop(Connection c, long tenant, UUID id) {
        Jdbc.update(c, "ExportObligations.drop", "DELETE FROM connector.export_obligation WHERE tenant_id = ? AND id = ? "
                + "AND " + IS_PENDING,
            ps -> {
                ps.setLong(1, tenant);
                ps.setObject(2, id);
            });
    }

    /** The delivery was taken by {@code runId}: a run that delivers it, or one that failed before it started. */
    public static void take(Connection c, long tenant, UUID obligationId, UUID runId) {
        Jdbc.update(c, "ExportObligations.take", "UPDATE connector.export_obligation SET status = ?, run_id = ?, "
                + "attempts = attempts + 1, updated_at = now() WHERE tenant_id = ? AND id = ?",
            ps -> {
                ps.setString(1, TAKEN);
                ps.setObject(2, runId);
                ps.setLong(3, tenant);
                ps.setObject(4, obligationId);
            });
    }
}
