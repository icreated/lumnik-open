package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.metric.PeriodWindow;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A window a row Process reads, at its anchor (#2304): the metric, the entry of its {@code periods}, and the first day of
 * the entry's current window in the generation read ({@code current_start}). {@code start} is null when that
 * generation has none: no result, no coverage, a generation built before V128.
 */
public record RowAnchor(String metric, String entry, LocalDate start) {

    /** Whether {@code other} is the same window, whatever its start. */
    boolean sameWindow(RowAnchor other) {
        return metric.equals(other.metric) && entry.equals(other.entry);
    }

    /** The start of {@code entry} in a generation's {@code windows}; null when they hold no window of it. */
    static LocalDate startIn(JsonNode windows, String entry) {
        return windows == null ? null : PeriodWindow.of(windows.get(entry)).map(PeriodWindow::currentStart).orElse(null);
    }

    /**
     * The anchors a row read, one for each of {@code held}'s windows, in their order: the start of its entry in the row's
     * hidden {@code _<metric>_windows}, as {@code windows} reads them — each text parsed once in a batch; null where
     * the row holds none (no result, no key, no coverage).
     */
    static List<RowAnchor> inRow(Map<String, Object> row, List<RowAnchor> held, JoinedWindows.Memo windows) {
        List<RowAnchor> anchors = new ArrayList<>();
        for (RowAnchor a : held)
            anchors.add(new RowAnchor(a.metric, a.entry, windows.cited(row, a.metric, a.entry)
                .map(cited -> cited.window().currentStart()).orElse(null)));
        return anchors;
    }

    /**
     * The anchors as a watch keeps them, in order, as a {@code jsonb} array — {@code jsonb} keeps an array's order,
     * never an object's keys' — of {@code {"metric", "entry", "start": YYYY-MM-DD}}; null for none.
     */
    static String json(List<RowAnchor> anchors) {
        if (anchors.isEmpty()) return null;
        ArrayNode json = JsonNodeFactory.instance.arrayNode();
        for (RowAnchor a : anchors)
            json.addObject().put("metric", a.metric).put("entry", a.entry).put("start", a.start.toString());
        return json.toString();
    }

    /** {@link #json} read back; empty for null. */
    static List<RowAnchor> parse(String stored) {
        if (stored == null) return List.of();
        List<RowAnchor> anchors = new ArrayList<>();
        for (JsonNode a : JsonNodes.readStored(stored, "a row watch's anchors are not JSON"))   // written by json as jsonb
            anchors.add(new RowAnchor(a.path("metric").asText(), a.path("entry").asText(),
                LocalDate.parse(a.path("start").asText())));
        return List.copyOf(anchors);
    }
}
