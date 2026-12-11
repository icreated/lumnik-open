package io.lumnik.hub.metric;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.COMPLETED;
import static io.lumnik.hub.connector.domain.ConnectorRunStatus.PARTIAL;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.lumnik.hub.metric.MetricManifest.Grain;

import java.sql.Connection;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * What an entity's sources attest (#2248, spec 2026-12-01 §6), over the streams that write them. Two readings, each the
 * minimum over the streams — one stuck feed holds it:
 * <ul>
 *   <li>the coverage ({@link #walk}): how far an entity's {@code sources} are known to be complete, what an
 *       {@code over_time} series is cut at, from {@code Completed} runs only;</li>
 *   <li>the data's date over tables ({@link #asOf}, #2343), over every table a reader reads; a {@code Partial} run
 *       counts too, with what it attests when it read its source to the end (#2351), its start otherwise. What every
 *       « data as of » shows — a metric's, its decisions', a chat answer's, a view's — is that and each joined
 *       metric's result: read it through {@link MetricWatermark#dateOf} (#2349).</li>
 * </ul>
 * Read on the caller's connection, in its snapshot.
 */
public final class MetricCoverage {

    /** {@code asOf} null: some source has no stream, or a stream has no {@code Completed} run that attests. */
    public record Coverage(Instant asOf, String fingerprint) {}

    /**
     * The tables of the text array bound first ({@code schema.name}), {@code q}, and the streams that write them: each
     * live writer ({@code connector.dynamic_table}) and each endpoint of it that wrote the table
     * ({@code connector.endpoint_table}, #2350), disabled or not: it attests what it wrote. An endpoint whose tables
     * are not known (from before V138) counts for every table of its writer while enabled, as before; one that wrote
     * nothing yet counts for none. The writer itself when no endpoint counts, its runs then carrying none. Then the
     * tenant, three times: bound in every join, as {@link MetricWatermark#SQL} does.
     */
    private static final String STREAMS = "q AS (SELECT DISTINCT u.t FROM unnest(?::text[]) u(t)), "
        + "streams AS (SELECT DISTINCT q.t, c.tenant_id AS tenant, c.id AS writer, e.id AS endpoint FROM q "
        + "JOIN connector.dynamic_table dt ON dt.tenant_id = ? AND dt.table_schema = split_part(q.t, '.', 1) "
        + "AND dt.table_name = split_part(q.t, '.', 2) "
        + "JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "LEFT JOIN connector.connector_endpoint e ON e.connector_id = c.id AND e.tenant_id = ? "
        + "AND e.deleted_at IS NULL AND EXISTS (SELECT 1 FROM connector.endpoint_table w WHERE w.endpoint_id = e.id "
        + "AND w.tenant_id = e.tenant_id AND (w.table_name IS NULL AND e.enabled "
        + "OR w.table_schema = dt.table_schema AND w.table_name = dt.table_name)))";

    /**
     * Per source table: each stream ({@link #STREAMS}) with the newest instant its {@code Completed} runs attest of its
     * source ({@code source_coverage_at}: its type's word, never after the run's start). A run that saw nothing new
     * attests nothing and keeps the previous one. Each stream answers with one probe whatever the number of its tables,
     * from the head of its index (V120, V136), as {@link #AS_OF} reads it: never every run it ever had, on every sweep
     * tick (#2353). As there, the tenant is checked on the run found: a run of another tenant attests nothing.
     */
    static final String SQL = "WITH " + STREAMS + ", attested AS (SELECT s.writer, s.endpoint, "
        + newest("source_coverage_at", COMPLETED, "IS NOT NULL") + " AS at "
        + "FROM (SELECT DISTINCT tenant, writer, endpoint FROM streams) s) "
        + "SELECT s.t, s.writer, s.endpoint, a.at FROM streams s JOIN attested a ON a.writer = s.writer "
        + "AND a.endpoint IS NOT DISTINCT FROM s.endpoint";

    /**
     * The data's date over the streams that write the tables (#2343): per stream, the newest instant its runs attest —
     * a {@code Completed} run's {@code source_coverage_at}, a {@code Partial} run's when it read its source to the end
     * (#2351), the start of one that attests nothing (stopped short, or from before #2351: it landed everything it
     * read) — then the oldest stream's. NULL when a table has no stream (no live connector writes it) or a stream
     * attests nothing yet, as the coverage is: never a fake date. A stream is read once whatever the number of its
     * tables, one probe per kind of run, each from the head of its own index: V120's, V136's and V137's.
     */
    static final String AS_OF = "WITH " + STREAMS + ", dated AS (SELECT greatest("
        + newest("source_coverage_at", COMPLETED, "IS NOT NULL") + ", "
        + newest("source_coverage_at", PARTIAL, "IS NOT NULL") + ", "
        + newest("started_at", PARTIAL, "IS NULL") + ") AS at "
        + "FROM (SELECT DISTINCT tenant, writer, endpoint FROM streams) s) "
        + "SELECT CASE WHEN bool_and(at IS NOT NULL) "
        + "AND (SELECT count(*) FROM q) = (SELECT count(DISTINCT t) FROM streams) THEN min(at) END FROM dated";

    private MetricCoverage() {}

    /**
     * The newest {@code column} of a stream's runs in {@code status} whose coverage {@code coverage} ({@code IS NOT
     * NULL}: those that attest; {@code IS NULL}: those that do not): its endpoint's runs (an endpoint is its writer's
     * only), or, for a writer with no endpoint, its runs carrying none. Each branch is its own probe, newest first and
     * stopped at the first: of an index whose predicate is the status and the coverage, written as literals — by
     * endpoint, or by connector over the runs that carry none (V120, V136, V137).
     * The tenant is checked on the run found, outside the probe: a filter beside it would let the planner combine the
     * endpoint's index with the tenant's and read every run of both. A run of another tenant dates nothing.
     */
    private static String newest(String column, ConnectorRunStatus status, String coverage) {
        String runs = "(SELECT n.at FROM (SELECT r." + column + " AS at, r.tenant_id FROM connector.connector_run r "
            + "WHERE r.status = '" + status.sqlValue() + "' AND r.source_coverage_at " + coverage + " AND ";
        String newest = " ORDER BY r." + column + " DESC LIMIT 1) n WHERE n.tenant_id = s.tenant)";
        return "CASE WHEN s.endpoint IS NULL THEN " + runs + "r.connector_id = s.writer AND r.endpoint_id IS NULL"
            + newest + " ELSE " + runs + "r.endpoint_id = s.endpoint" + newest + " END";
    }

    /**
     * The date of the data in {@code tables} ({@code schema.name}, in the case the hub created them) for
     * {@code tenant} ({@link #AS_OF}), in {@code c}'s snapshot; empty when it has none. A table no live connector
     * writes has no stream: nothing attests it, so the tables read with it have no date either. Package-private: a
     * reader dates through {@link MetricWatermark#dateOf}, which adds the joined metrics' results (#2349).
     */
    static Optional<Instant> asOf(Connection c, long tenant, Collection<String> tables) {
        if (tables.isEmpty()) return Optional.empty();
        return Jdbc.queryOne(c, "MetricCoverage.asOf", AS_OF, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("text", tables.toArray()));
            for (int i = 2; i <= 4; i++) ps.setLong(i, tenant);
        }, rs -> Jdbc.instant(rs, 1));
    }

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
            for (int i = 2; i <= 4; i++) ps.setLong(i, tenant);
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
     * Monday; quarters from January). A coverage at or past it owes a build; null when {@code used} is: then any coverage owes one.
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
                case "quarter" -> day.withDayOfMonth(1).withMonth((day.getMonthValue() - 1) / 3 * 3 + 1).plusMonths(3);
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
