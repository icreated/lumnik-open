package io.lumnik.hub.process.watch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.HeldBy;
import io.lumnik.hub.metric.HeldByNames;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.process.watch.WatchTransition.Generation;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.SequencedMap;

/**
 * The available generation of one tenant's metric (current, at the manifest's version, spec §3) and its points, read
 * by ONE statement and streamed through a cursor (#2212). Under {@code READ COMMITTED} a statement keeps its snapshot for
 * its whole life: a publish that promotes another generation and deletes this one meanwhile takes none of its points
 * away, so no group is ever read as absent half-way. The caller's connection must be in a transaction, or the driver
 * reads every row at once.
 *
 * <p>A point is a row of the metric: each key as the text {@code core.metric_point.group_key} holds, each measure and
 * across column as a {@code BigDecimal}, a {@code String} or {@code null}, and {@code _disputed} as a {@code Long}.
 */
public final class PublishedPoints implements Iterator<Map<String, Object>>, AutoCloseable {

    /** Rows the driver fetches at a time. */
    public static final int FETCH = 1000;

    /** A numeric keeps every digit the build wrote, its scale too (8.00 stays 8.00): never read through a double. */
    private static final ObjectMapper JSON = Mappers.reading()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build();

    private static final String SQL = "SELECT g.id, g.request_seq, p.group_key::text, p.measures::text, p.disputed, "
        + "g.as_of, g.computed_at, g.coverage_as_of, g.as_of_held_by::text "
        + "FROM core.metric_generation g "
        + "LEFT JOIN core.metric_point p ON p.generation_id = g.id AND p.tenant_id = g.tenant_id "
        + "WHERE g.tenant_id = ? AND g.metric = ? AND g.current AND g.definition_version = ?";

    private final PreparedStatement ps;
    private final ResultSet rs;
    private final Generation generation;
    private final Instant asOf;
    private final Instant computedAt;
    private final Instant coverageAsOf;
    private final HeldBy heldBy;
    private final String firstMeasures;   // the first point's, as this statement read it: null when there is none
    private boolean onPoint;   // the cursor stands on a point not read yet
    private boolean streaming;   // the points are being read: the driver fetches FETCH rows at a time

    private PublishedPoints(PreparedStatement ps, ResultSet rs) throws SQLException {
        this.ps = ps;
        this.rs = rs;
        boolean row = rs.next();
        generation = row ? new Generation(rs.getLong(1), rs.getLong(2)) : null;
        asOf = row ? Jdbc.instant(rs, 6) : null;
        computedAt = row ? Jdbc.instant(rs, 7) : null;
        coverageAsOf = row ? Jdbc.instant(rs, 8) : null;
        heldBy = row ? HeldByNames.parse(rs.getString(9)) : null;
        onPoint = row && rs.getString(3) != null;   // a generation with no point is one row, its point null
        firstMeasures = onPoint ? rs.getString(4) : null;
    }

    public static PublishedPoints open(Connection c, long tenant, String metric, int version) {
        PreparedStatement ps = null;
        try {
            ps = c.prepareStatement(SQL);
            // one row first: the generation, all a step that ends in nothing needs; next() fetches the rest by FETCH
            ps.setFetchSize(1);
            ps.setLong(1, tenant);
            ps.setString(2, metric);
            ps.setInt(3, version);
            return new PublishedPoints(ps, ps.executeQuery());
        } catch (SQLException e) {
            closeQuietly(ps);
            throw new IllegalStateException(Jdbc.failureText("PublishedPoints.open", e), e);
        }
    }

    /** The generation available, or null when none is: none yet, a rebuild pending, withdrawn or forgotten. */
    public Generation generation() {
        return generation;
    }

    /**
     * How recent the data the generation was computed from is: what its oldest source attests (#2343); null when a
     * source attests nothing, or no generation is available.
     */
    public Instant asOf() {
        return asOf;
    }

    /**
     * The source holding {@link #asOf} as the generation stored it (#2400), by its ids; null for a generation from
     * before, with no date, or none available.
     */
    public HeldBy heldBy() {
        return heldBy;
    }

    /** When the generation was computed; null when no generation is available. */
    public Instant computedAt() {
        return computedAt;
    }

    /**
     * The coverage the generation was cut at (#2330): the instant its open lines were counted to; null when the
     * sources have none, or no generation is available.
     */
    public Instant coverageAsOf() {
        return coverageAsOf;
    }

    /**
     * Each of {@code entries} (periods entries, #2304), in order, to its anchor in the generation — its
     * {@code <entry>_current_start}, the current window's first day — or null when unknown: no point, or no coverage.
     * Every point of a generation is cut at one coverage, so the first point says it for all, and it was read by this
     * statement, in the snapshot of the points the watch evaluates. Read by another statement, a publish deleting the
     * generation in between would leave the anchors unknown while its points are compared: a new period compared as
     * the old one (under {@code rearm}, a subject that entered decides again at the next generation), a coverage reset
     * compared instead of baselined (a decision on a period that went back).
     */
    public SequencedMap<String, LocalDate> anchors(List<String> entries) {
        SequencedMap<String, LocalDate> anchors = new LinkedHashMap<>();
        JsonNode measures;
        try {
            measures = firstMeasures == null || entries.isEmpty() ? null : JSON.readTree(firstMeasures);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a published point is not JSON", e);   // the build writes jsonb
        }
        for (String entry : entries) {
            JsonNode start = measures == null ? null : measures.get(entry + "_current_start");
            anchors.put(entry, start == null || start.isNull() ? null : LocalDate.parse(start.asText()));
        }
        return anchors;
    }

    @Override
    public boolean hasNext() {
        return onPoint;
    }

    @Override
    public Map<String, Object> next() {
        if (!onPoint) throw new NoSuchElementException();
        try {
            if (!streaming) {
                rs.setFetchSize(FETCH);   // the driver's later fetches, in the same statement and snapshot
                streaming = true;
            }
            Map<String, Object> point = new HashMap<>();
            JSON.readTree(rs.getString(3)).fields().forEachRemaining(k -> point.put(k.getKey(), text(k.getValue())));
            JSON.readTree(rs.getString(4)).fields().forEachRemaining(m -> point.put(m.getKey(), value(m.getValue())));
            point.put(MetricCompiler.DISPUTED_COLUMN, rs.getLong(5));
            onPoint = rs.next();
            return point;
        } catch (SQLException e) {
            throw new IllegalStateException(Jdbc.failureText("PublishedPoints.next", e), e);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a published point is not JSON", e);   // the build writes jsonb
        }
    }

    /** A key: its published text, or null. */
    private static String text(JsonNode n) {
        return n.isNull() ? null : n.asText();
    }

    /** A measure or an across column: a number by its exact value, a class label as text, or null. */
    private static Object value(JsonNode n) {
        if (n.isNull()) return null;
        if (n.isNumber()) return n.decimalValue();
        return n.asText();
    }

    /** Closing the statement closes its result set. */
    @Override
    public void close() {
        closeQuietly(ps);
    }

    private static void closeQuietly(PreparedStatement ps) {
        if (ps == null) return;
        try {
            ps.close();
        } catch (SQLException _) {
            // nothing to release that the transaction's end does not
        }
    }
}
