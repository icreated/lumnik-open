package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricWatermark.Dated;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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
 *       {@code over_time} series is cut at, from {@code Completed} runs only; a source of one file is held back by a
 *       {@code Partial} run that put an older export in place since (#2840);</li>
 *   <li>the data's date over tables ({@link #asOf}, #2343), over every table a reader reads; a {@code Partial} run
 *       counts too, with what it attests when it read its source to the end (#2351), its start otherwise. What every
 *       « data as of » shows — a metric's, its decisions', a chat answer's, a view's — is that and each joined
 *       metric's result: read it through {@link MetricWatermark#dateOf} (#2349).</li>
 * </ul>
 * Read on the caller's connection, in its snapshot.
 */
public final class MetricCoverage {

    /**
     * {@code asOf} null: some source has no stream, or a stream has no {@code Completed} run that attests.
     * {@code stepsBack} (#2840): a source of one file is among them, whose older export put back takes the coverage back.
     */
    public record Coverage(Instant asOf, String fingerprint, boolean stepsBack) {}

    /**
     * One stream of a source table, as the coverage counts it: its writer, its endpoint (null: the writer's own runs,
     * which carry none), {@code coveredAt}, the newest coverage its {@code Completed} runs attest (null: none), and
     * {@code wholeFile} (#2840): its source is one file, so that coverage is the last export accepted's, and an older one
     * a {@code Partial} run put back since holds it.
     */
    public record Covered(String table, UUID writer, UUID endpoint, Instant coveredAt, boolean wholeFile) {}

    /**
     * The tables of the text array bound first ({@code schema.name}), {@code q}, and the streams that write them,
     * {@code streams}, as SQL reads them ({@code connector.table_streams}, V147, #2455): each live writer and each
     * endpoint of it that wrote the table (#2350), the writer itself when no endpoint counts. Each with its connector's
     * and its endpoint's names, which order a tie, its connector's tags, which judge who may be told it, and two
     * instants: {@code covered_at}, the newest coverage its {@code Completed} runs attest ({@link #walk}), and
     * {@code attested_at}, what dates it ({@link #AS_OF}). The tables bound again, then the tenant ({@link #bindStreams}).
     * The function is inlined: each stream is probed from the head of its own index, once whatever the number of its
     * tables. A query that reads {@code streams} once ({@link #SQL}) probes for the instant it reads only; one that
     * reads it twice ({@link #AS_OF}, Lux) has it materialised whole, so its {@code Completed} coverage is probed once
     * more per stream: four probes instead of three, for nothing in {@link #AS_OF}, read by Lux (#2643).
     */
    private static final String STREAMS = "q AS (SELECT DISTINCT u.t FROM unnest(?::text[]) u(t)), "
        + "streams AS (SELECT * FROM connector.table_streams(?::text[], ?::bigint))";

    /** Per source table, each stream ({@link #STREAMS}) with the newest coverage its {@code Completed} runs attest. */
    static final String SQL = "WITH " + STREAMS + " SELECT s.t, s.writer, s.endpoint, s.covered_at, s.whole_file "
        + "FROM streams s";

    /**
     * The data's date over the streams that write the tables (#2343): per stream, the newest instant its runs attest
     * ({@code attested_at}: a {@code Completed} run's coverage, a {@code Partial} run's when it read its source to the
     * end, #2351, the start of one that attests nothing), then the oldest stream's (#2400): its instant, its writer
     * and endpoint, and what the caller is judged on ({@link HeldBy.Seen}: their names, the writer's tags), read here
     * so the door reads nothing more. On a tie, the first by connector name, then by endpoint name, a writer with no
     * endpoint first, compared byte by byte. No row when a table has no stream (no live connector writes it) or a
     * stream attests nothing yet: never a fake date. An Entity view reads the same instant, and nothing else, through
     * {@code connector.table_as_of} (#2455).
     */
    static final String AS_OF = "WITH " + STREAMS + ", dated AS (SELECT DISTINCT s.writer, s.endpoint, s.writer_name, "
        + "s.writer_tags, s.endpoint_name, s.attested_at AS at FROM streams s) "
        + "SELECT d.at, d.writer, d.endpoint, d.writer_name, d.endpoint_name, d.writer_tags FROM dated d "
        + "WHERE (SELECT bool_and(at IS NOT NULL) FROM dated) "
        + "AND (SELECT count(*) FROM q) = (SELECT count(DISTINCT t) FROM streams) "
        + "ORDER BY d.at, d.writer_name COLLATE \"C\", d.endpoint_name COLLATE \"C\" NULLS FIRST LIMIT 1";

    private MetricCoverage() {}

    /**
     * #2336: the CTEs {@code q} and {@code streams} of {@link #STREAMS}, for a reader that judges the very streams « data
     * as of » counts (Lux's trust). Bound with the tables ({@code schema.name}, a text array) twice, then the tenant
     * ({@link #bindStreams}). {@code streams} has {@code t}, {@code tenant}, {@code writer}, {@code endpoint} (null: the
     * writer's own runs, which carry none), {@code writer_name}, {@code writer_tags}, {@code endpoint_name},
     * {@code covered_at} and {@code attested_at}; and, for a source of one file (#2840), {@code whole_file} and
     * {@code stepped_back_from}, the newest coverage it had attested when the last export accepted is older.
     */
    public static String streams() {
        return STREAMS;
    }

    /**
     * Binds {@link #streams}'s placeholders from {@code first}: {@code tables} ({@code schema.name}) twice, then
     * {@code tenant}. The index of the next placeholder.
     */
    public static int bindStreams(PreparedStatement ps, int first, Collection<String> tables, long tenant)
            throws SQLException {
        Array array = ps.getConnection().createArrayOf("text", tables.toArray());
        ps.setArray(first, array);
        ps.setArray(first + 1, array);
        ps.setLong(first + 2, tenant);
        return first + 3;
    }

    /**
     * #2336: whether a stream {@code s} of {@link #streams} has a run that dates it, by the rule {@link #AS_OF} dates
     * it by.
     */
    public static String attestingRun() {
        return "s.attested_at IS NOT NULL";
    }

    /**
     * Whether a source of one file that writes {@code tables} holds an export older than one it held before (#2840):
     * the only way the date of data moves back.
     */
    static boolean steppedBack(Connection c, long tenant, Collection<String> tables) {
        return !tables.isEmpty() && Jdbc.exists(c, "MetricCoverage.steppedBack", "WITH " + STREAMS
            + " SELECT 1 FROM streams s WHERE s.stepped_back_from IS NOT NULL", ps -> bindStreams(ps, 1, tables, tenant));
    }

    /**
     * The date of the data in {@code tables} ({@code schema.name}, in the case the hub created them) for
     * {@code tenant} ({@link #AS_OF}), and the stream that holds it, in {@code c}'s snapshot; empty when it has none. A
     * table no live connector writes has no stream: nothing attests it, so the tables read with it have no date either.
     * Package-private: a reader dates through {@link MetricWatermark#dateOf}, which adds the joined metrics' results
     * (#2349).
     */
    static Optional<Dated> asOf(Connection c, long tenant, Collection<String> tables) {
        if (tables.isEmpty()) return Optional.empty();
        return Jdbc.queryOne(c, "MetricCoverage.asOf", AS_OF, ps -> bindStreams(ps, 1, tables, tenant),
            rs -> new Dated(Jdbc.instant(rs, 1), new HeldBy.Stream(rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), new HeldBy.Seen(rs.getString(4), rs.getString(5),
                    HeldByNames.tags(rs.getArray(6))))));
    }

    /**
     * The coverage of {@code entity} for {@code tenant}: its {@code sources} followed through another entity's view
     * ({@code v_<name>}, read from the stored manifests as {@link MetricWatermark#reads} reads them), never its
     * {@code joins}, which a series never counts. The fingerprint names every participant by its durable id — each
     * table, writer and endpoint retained — so another topology never inherits this one's coverage.
     */
    public static Coverage walk(Connection c, long tenant, String entity) {
        List<String> tables = MetricWatermark.sourceTables(c, tenant, entity);
        List<Covered> streams = tables.isEmpty() ? List.of() : Jdbc.query(c, "MetricCoverage.walk", SQL,
            ps -> bindStreams(ps, 1, tables, tenant), rs -> new Covered(rs.getString(1), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), Jdbc.instant(rs, 4), rs.getBoolean(5)));
        return of(tables, streams);
    }

    /**
     * The coverage of {@code tables} over the streams that write them ({@link #streams}): the oldest {@code coveredAt},
     * null when a stream has none or a table no stream; the fingerprint names each participant, a table no stream
     * writes too.
     */
    public static Coverage of(Collection<String> tables, Collection<Covered> streams) {
        TreeMap<String, Instant> attested = new TreeMap<>();
        Set<String> written = new HashSet<>();
        for (Covered s : streams) {
            attested.put(s.table() + "|" + s.writer() + "|" + (s.endpoint() == null ? "-" : s.endpoint()),
                s.coveredAt());
            written.add(s.table());
        }
        for (String table : tables)
            if (!written.contains(table)) attested.put(table + "|-|-", null);
        Instant asOf = attested.isEmpty() || attested.containsValue(null) ? null : Collections.min(attested.values());
        return new Coverage(asOf, AuditRecorder.sha256(String.join("\n", attested.keySet())),
            streams.stream().anyMatch(Covered::wholeFile));
    }

    /**
     * Whether a generation cut at the coverage {@code fingerprint} names, owed a build from {@code rebuildAt} on
     * ({@link #rebuildAt}; null: from any coverage), is owed one now that its sources' coverage is {@code now}: other
     * participants, or a coverage at or past that instant; or one that stepped back before {@code used}, the coverage
     * the generation is cut at (#2840).
     */
    public static boolean owes(Coverage now, String fingerprint, Instant rebuildAt, Instant used) {
        if (!now.fingerprint().equals(fingerprint)) return true;
        if (now.stepsBack() && now.asOf() != null && used != null && now.asOf().isBefore(used)) return true;
        return now.asOf() != null && (rebuildAt == null || !now.asOf().isBefore(rebuildAt));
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
     * {@code walked} as is when they are not, when there is no current generation, or when a source of one file is among
     * them: its older export put back is what the table holds (#2840).
     */
    static Coverage floor(Coverage walked, Coverage current) {
        if (current == null || current.asOf() == null || !walked.fingerprint().equals(current.fingerprint())) {
            return walked;
        }
        if (walked.stepsBack() && walked.asOf() != null) return walked;
        return walked.asOf() == null || current.asOf().isAfter(walked.asOf()) ? current : walked;
    }
}
