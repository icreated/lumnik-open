package io.lumnik.hub.metric;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.COMPLETED;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.metric.MetricManifest.Grain;

import java.sql.Connection;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * How far an entity's sources are known to be complete (#2248, spec 2026-12-01 §6): what an {@code over_time} series is
 * cut at. Unlike {@link MetricWatermark}'s {@code data as of} (the newest landed run, the maximum), the coverage is the
 * minimum: over every stream that writes a source, the oldest of what its {@code Completed} runs attest — one stuck
 * feed holds it. Read on the build's connection, in its snapshot.
 */
public final class MetricCoverage {

    /** {@code asOf} null: some source has no stream, or a stream has no {@code Completed} run that attests. */
    public record Coverage(Instant asOf, String fingerprint) {}

    /**
     * Per source table: each live writer ({@code connector.dynamic_table}) and each of its enabled endpoints — or the
     * writer itself when it has none, its runs then carrying no endpoint — with the newest instant that stream's
     * {@code Completed} runs attest of its source ({@code source_coverage_at}: its type's word, never after the run's
     * start). A run that saw nothing new attests nothing and keeps the previous one. The runs are read once per
     * writer, whatever the number of its tables and endpoints. The tenant bound in every join, as
     * {@link MetricWatermark#SQL} does.
     */
    static final String SQL = "WITH streams AS (SELECT DISTINCT q.t, c.id AS writer, e.id AS endpoint "
        + "FROM unnest(?::text[]) q(t) "
        + "JOIN connector.dynamic_table dt ON dt.tenant_id = ? AND dt.table_schema = split_part(q.t, '.', 1) "
        + "AND dt.table_name = split_part(q.t, '.', 2) "
        + "JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "LEFT JOIN connector.connector_endpoint e ON e.connector_id = c.id AND e.tenant_id = ? AND e.enabled "
        + "AND e.deleted_at IS NULL), "
        + "attested AS (SELECT r.connector_id, r.endpoint_id, max(r.source_coverage_at) AS at "
        + "FROM connector.connector_run r WHERE r.tenant_id = ? AND r.connector_id IN (SELECT writer FROM streams) "
        + "AND r.status = '" + COMPLETED.sqlValue() + "' AND r.source_coverage_at IS NOT NULL "
        + "GROUP BY r.connector_id, r.endpoint_id) "
        + "SELECT s.t, s.writer, s.endpoint, a.at FROM streams s LEFT JOIN attested a ON a.connector_id = s.writer "
        + "AND a.endpoint_id IS NOT DISTINCT FROM s.endpoint";

    private MetricCoverage() {}

    /**
     * The coverage of {@code entity} for {@code tenant}: its {@code sources} followed through another entity's view
     * ({@code v_<name>}, read from the stored manifests as {@link MetricWatermark#reads} reads them), never its
     * {@code joins}, which a series never counts. The fingerprint names every participant by its durable id — each
     * table, writer and endpoint retained — so another topology never inherits this one's coverage.
     */
    public static Coverage walk(Connection c, long tenant, String entity) {
        List<String> tables = MetricWatermark.sourceTables(c, tenant, entity);
        record Stream(String table, UUID writer, UUID endpoint, Instant attested) {}
        List<Stream> streams = tables.isEmpty() ? List.of() : Jdbc.query(c, "MetricCoverage.walk", SQL, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("text", tables.toArray()));
            for (int i = 2; i <= 5; i++) ps.setLong(i, tenant);
        }, rs -> new Stream(rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
            Jdbc.instant(rs, 4)));
        TreeMap<String, Instant> attested = new TreeMap<>();
        Set<String> written = new HashSet<>();
        for (Stream s : streams) {
            attested.put(s.table() + "|" + s.writer() + "|" + (s.endpoint() == null ? "-" : s.endpoint()),
                s.attested());
            written.add(s.table());
        }
        for (String table : tables)
            if (!written.contains(table)) attested.put(table + "|-|-", null);
        Instant asOf = attested.isEmpty() || attested.containsValue(null) ? null : Collections.min(attested.values());
        return new Coverage(asOf, AuditRecorder.sha256(String.join("\n", attested.keySet())));
    }

    /**
     * The instant from which a coverage completes a period that {@code used} did not, for the first of {@code periods}
     * to complete one: the start, in {@code zone}, of the period after the one holding {@code used} (ISO weeks, from
     * Monday). A coverage at or past it owes a build; null when {@code used} is: then any coverage owes one.
     */
    static Instant rebuildAt(Instant used, List<Grain> periods, ZoneId zone) {
        if (used == null) return null;
        LocalDate day = used.atZone(zone).toLocalDate();
        Instant first = null;
        for (Grain p : periods) {
            LocalDate next = switch (p.unit()) {
                case "day" -> day.plusDays(1);
                case "week" -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(1);
                case "month" -> day.withDayOfMonth(1).plusMonths(1);
                case "year" -> day.withDayOfYear(1).plusYears(1);
                default -> throw new IllegalArgumentException("not a period unit: " + p.unit());
            };
            Instant at = next.atStartOfDay(zone).toInstant();
            if (first == null || at.isBefore(first)) first = at;
        }
        return first;
    }

    /**
     * The coverage a build uses: never older than the current generation's when the participants are the same;
     * {@code walked} as is when they are not, or when there is no current generation.
     */
    static Coverage floor(Coverage walked, Coverage current) {
        if (current == null || current.asOf() == null || !walked.fingerprint().equals(current.fingerprint())) {
            return walked;
        }
        return walked.asOf() == null || current.asOf().isAfter(walked.asOf()) ? current : walked;
    }
}
