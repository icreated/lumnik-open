package io.lumnik.hub.entity;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.PeriodWindow;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * #2304: the windows an Entity's columns read. A column of a metric join is a window's when it maps a column of one of
 * the metric's periods entries ({@link MetricJoiners#windowColumns}); its entry and role are read from there, never
 * from its name.
 */
public final class JoinedWindows {

    private JoinedWindows() {
    }

    /** One window an Entity reads: the metric, the entry of its {@code periods}, and the Entity's column that reads it. */
    public record WindowRead(String metric, String entry, String column) {}

    /** The window a joined value was cut at: the entry of its metric's {@code periods}, and the window itself. */
    public record Cited(String entry, PeriodWindow window) {}

    /**
     * The window the row {@code content} was read with for {@code measure}, a column of {@code citation}'s periods
     * entry ({@code metric}'s own, of the definition version the row read): the generation's window of that entry,
     * from the row's hidden {@code windows} column, as {@code memo} reads it. Empty when {@code measure} is no
     * window's, the citation is not known, or the row holds none (no result, no key, no coverage, a generation before
     * windows): cited by its rule alone.
     */
    public static Optional<Cited> of(Map<String, Object> content, String metric, StoredCitation citation,
                                     String measure, Memo memo) {
        if (citation == null) return Optional.empty();
        return citation.periodsEntryOf(measure).flatMap(entry -> memo.cited(content, metric, entry.entry()));
    }

    /**
     * The windows one batch of rows holds (#2304) — a decide batch, a period's close — each text parsed once and each
     * entry's window of it cut once: the rows of one generation hold the same text. Keyed by the text itself, never by
     * an id, so a row of another generation reads its own; made for one batch, and let go with it.
     */
    public static final class Memo {

        private record Key(String windows, String entry) {}

        private final Map<String, Optional<JsonNode>> trees = new HashMap<>();
        private final Map<Key, Optional<Cited>> cited = new HashMap<>();

        /**
         * The row's hidden windows column of {@code metric} as its text, which keys the memo; null when the row holds
         * none, or a cell with no text. A stored tree has none: {@link #cited} cuts it directly.
         */
        private static String textOf(Object stored) {
            return stored == null ? null : stored.toString();
        }

        /** A windows text read as an object; empty for text that is no JSON, a row's own: it reads as none. */
        private static Optional<JsonNode> parse(String text) {
            try {
                return Optional.ofNullable(JsonNodes.read(text)).filter(JsonNode::isObject);
            } catch (JsonProcessingException e) {
                return Optional.empty();
            }
        }

        /** The window of {@code entry} in the row's windows of {@code metric}; empty when it holds none. */
        public Optional<Cited> cited(Map<String, Object> content, String metric, String entry) {
            Object stored = content.get(EntityManifest.MetricJoin.windowsColumn(metric));
            // a stored tree is cut as it is: keying the memo would serialize it on every call
            if (stored instanceof JsonNode node) return cut(Optional.of(node).filter(JsonNode::isObject), entry);
            String text = textOf(stored);
            if (text == null) return Optional.empty();
            return cited.computeIfAbsent(new Key(text, entry),
                k -> cut(trees.computeIfAbsent(text, JoinedWindows.Memo::parse), entry));
        }

        private static Optional<Cited> cut(Optional<JsonNode> windows, String entry) {
            return windows.map(w -> w.path(entry)).flatMap(PeriodWindow::of).map(window -> new Cited(entry, window));
        }
    }

    /**
     * The windows {@code columns} read, closed by the formulas among them ({@link EntityManifest#withFormulaOperands}),
     * in the order they are first read, each (metric, entry) once, with the first column that read it.
     */
    public static List<WindowRead> read(EntityManifest m, Collection<String> columns,
                                        Map<String, MetricManifest> metrics) {
        return read(m, m.withFormulaOperands(columns), windowColumns(m, metrics));
    }

    /** {@link #read} over {@code closed}, the columns closed by the formulas, {@code windows} the window columns. */
    private static List<WindowRead> read(EntityManifest m, Set<String> closed, Map<String, PeriodColumn> windows) {
        Map<String, WindowRead> read = new LinkedHashMap<>();
        for (String column : closed) {
            PeriodColumn window = windows.get(column);
            if (window == null) continue;
            String metric = m.metricOf(column).orElseThrow();
            read.putIfAbsent(metric + "/" + window.entry(), new WindowRead(metric, window.entry(), column));
        }
        return List.copyOf(read.values());
    }

    /**
     * Why {@code formula} of {@code m} reads more than one window, empty when it reads at most one: two entries, or a
     * window beside a figure of a metric that is no window. A mapped column that is no metric's is no reason: the
     * strict units refuse what must be refused. The text names both, in structure.
     */
    public static Optional<String> mixed(EntityManifest m, String formula, Map<String, MetricManifest> metrics) {
        Set<String> closed = m.withFormulaOperands(List.of(formula));
        Map<String, PeriodColumn> windowColumns = windowColumns(m, metrics);
        List<WindowRead> windows = read(m, closed, windowColumns);
        String head = "formulas." + formula + ".formula: ";
        if (windows.size() > 1)
            return Optional.of(head + "it reads two windows, " + name(windows.get(0)) + " and " + name(windows.get(1))
                + "; a formula reads one window at most");
        if (windows.isEmpty()) return Optional.empty();
        List<String> figures = new ArrayList<>();
        for (String column : closed)
            if (m.metricOf(column).isPresent() && !windowColumns.containsKey(column)) figures.add(column);
        if (figures.isEmpty()) return Optional.empty();
        return Optional.of(head + "it reads the window " + name(windows.get(0)) + " and '" + figures.get(0)
            + "', a figure of a metric that is no window; a formula reads one window, or none");
    }

    private static String name(WindowRead window) {
        return window.entry() + " of " + window.metric();
    }

    /**
     * The window columns of {@code m}'s metric joins, by Entity name, each with the periods column it reads
     * ({@link MetricJoiners#windowColumns}); a join whose metric {@code metrics} does not hold maps none.
     */
    private static Map<String, PeriodColumn> windowColumns(EntityManifest m, Map<String, MetricManifest> metrics) {
        Map<String, PeriodColumn> windows = new HashMap<>();
        for (EntityManifest.MetricJoin j : m.metricJoins()) {
            MetricManifest metric = metrics.get(j.metric());
            if (metric != null) windows.putAll(MetricJoiners.windowColumns(j, metric));
        }
        return windows;
    }
}
