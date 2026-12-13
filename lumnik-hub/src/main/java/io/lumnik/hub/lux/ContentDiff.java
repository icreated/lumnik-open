package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.metric.MetricWatermark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Which entries of a result's mutation digest ({@code MetricMutations.Digest}, #2168) the live one no longer has
 * (#2336): a table whose count of ended mutating runs moved, a joined metric whose result read moved (#2349). The
 * comparison {@code MetricFreshness.judge} makes as {@code jsonb}, entry by entry: the materialiser asks whether
 * something moved, Lux names what did. Pure.
 */
public final class ContentDiff {

    /**
     * What moved: each table as its key ({@code connector.t_x}), then each joined metric by its name, each in name
     * order; {@code joinedWhole} when the {@code joined} entry itself ({@link MetricWatermark#JOINED}) differs and no
     * metric of it says how — on one side only and empty, or not an object, which the hub never writes. Nothing moved
     * exactly when the two digests are equal as {@code jsonb}.
     */
    public record Moved(List<String> tables, List<String> joinedMetrics, boolean joinedWhole) {}

    private static final String NOT_A_DIGEST = "a mutation digest is not a JSON object";

    private ContentDiff() {}

    /**
     * {@code json}, a stored mutation digest, read once for {@link #moved} and {@link #joined}. A text that is no JSON
     * object is refused ({@link IllegalStateException}): never compared as an empty digest.
     */
    static JsonNode digest(String json) {
        JsonNode d = JsonNodes.readStored(json, NOT_A_DIGEST);
        if (d == null || !d.isObject()) throw new IllegalStateException(NOT_A_DIGEST);
        return d;
    }

    /** The entries of the digests {@code recorded} and {@code live} whose values differ, or that one of them lacks. */
    public static Moved moved(JsonNode recorded, JsonNode live) {
        List<String> tables = new ArrayList<>();
        for (String table : keys(recorded, live)) {
            if (table.equals(MetricWatermark.JOINED)) continue;
            if (!same(recorded.path(table), live.path(table))) tables.add(table);
        }
        JsonNode rj = recorded.path(MetricWatermark.JOINED);
        JsonNode lj = live.path(MetricWatermark.JOINED);
        List<String> metrics = new ArrayList<>();
        for (String metric : keys(rj, lj)) {
            if (!same(rj.path(metric), lj.path(metric))) metrics.add(metric);
        }
        // two objects are equal once no metric of them moved; anything else is compared whole
        boolean whole = metrics.isEmpty() && !(rj.isObject() && lj.isObject()) && !same(rj, lj);
        return new Moved(List.copyOf(tables), List.copyOf(metrics), whole);
    }

    /** Each metric {@code digest} names as joined, in name order, to the id of the result read; null for none. */
    static SortedMap<String, Long> joined(JsonNode digest) {
        SortedMap<String, Long> joined = new TreeMap<>();
        digest.path(MetricWatermark.JOINED).properties().forEach(e ->
            joined.put(e.getKey(), e.getValue().isIntegralNumber() ? e.getValue().longValue() : null));
        return Collections.unmodifiableSortedMap(joined);
    }

    private static SortedSet<String> keys(JsonNode a, JsonNode b) {
        SortedSet<String> keys = new TreeSet<>();
        a.fieldNames().forEachRemaining(keys::add);
        b.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    /** {@code jsonb}'s equality of two entries: numbers by value; an entry one side lacks equals nothing it has. */
    private static boolean same(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue()) == 0;
        return a.equals(b);
    }
}
