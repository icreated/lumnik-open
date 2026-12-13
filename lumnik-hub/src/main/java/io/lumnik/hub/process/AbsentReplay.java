package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.entity.JoinedWindows.WindowRead;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.metric.PointKey;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.view.ViewFilter;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * #2304: the replay a publication asks of a row Process when it changes what a row with no group reads (a join's
 * {@code absent}), pure. A changed column replays only when a line of the condition reading it, closed by the Entity's
 * formulas, can change its verdict. A line that reads window columns of that read alone is judged on the read before
 * and on the read after, by the evaluator a row is decided with, each value as the row carries it: it can change when
 * the two verdicts differ — true, false or unknown. Any other line reading a changed column may change, so it replays:
 * one reading a column of the row beside it, a formula, or a value not rebuilt exactly here (a date, an instant).
 *
 * <p>A window's bounds, days and coverage are the generation's: a row with a group reads them as a row with none does,
 * and no group's change reaches its rows when they alone move ({@link MetricJoinWatch}). A line reading them alone is
 * judged here for every row; one reading such a changed column beside a side, which is a group's own, replays.
 */
final class AbsentReplay {

    private AbsentReplay() {}

    /**
     * The window a replay names: the first of {@code reads} (the Process's order) read by a changed column that a line of
     * {@code condition} can change its verdict on; null when no line can. {@code before} and {@code now} are what a row
     * with no group read of {@code metric}'s join before the publication and reads after it, each null for nothing;
     * {@code at} is the instant a line reading the clock (#2409) is judged at, on both sides, so only the change moves it.
     */
    static WindowRead replayed(EntityManifest entity, List<ViewFilter> condition, String metric, MetricManifest manifest,
                               JsonNode before, JsonNode now, List<WindowRead> reads, Instant at) {
        Set<String> changed = changed(before, now);
        if (changed.isEmpty() || manifest == null) return null;
        Map<String, PeriodColumn> window = window(entity, metric, manifest);
        Set<String> ofGeneration = new HashSet<>();
        window.forEach((column, c) -> {
            if (c.role().ofTheGeneration()) ofGeneration.add(column);
        });
        Read was = read(before, window);
        Read is = read(now, window);
        Set<String> moving = new HashSet<>();
        for (ViewFilter line : condition) {
            List<String> columns = WatchFingerprint.columnsRead(List.of(line));
            Set<String> touched = entity.withFormulaOperands(columns);
            touched.retainAll(changed);
            if (touched.isEmpty()) continue;
            boolean judged = window.keySet().containsAll(columns) && was.exact(columns) && is.exact(columns)
                // judged on a row with no group, a line is judged for a row with one when it reads the generation's
                // columns alone, or none of them changed (a group's change reaches its rows)
                && (ofGeneration.containsAll(columns) || Collections.disjoint(touched, ofGeneration));
            if (!judged || ProcessRuleEvaluator.verdict(was.values(), List.of(line), at)
                != ProcessRuleEvaluator.verdict(is.values(), List.of(line), at)) moving.addAll(touched);
        }
        if (moving.isEmpty()) return null;
        List<WindowRead> windows = JoinedWindows.read(entity, moving, Map.of(metric, manifest));
        return reads.stream().filter(r -> windows.stream()
                .anyMatch(w -> w.metric().equals(r.metric()) && w.entry().equals(r.entry())))
            .findFirst().orElse(null);
    }

    /** The columns whose read differs between two of a join's {@code absent}, a column missing from one read as null. */
    private static Set<String> changed(JsonNode before, JsonNode now) {
        Set<String> columns = new HashSet<>();
        if (before != null) before.fieldNames().forEachRemaining(columns::add);
        if (now != null) now.fieldNames().forEachRemaining(columns::add);
        columns.removeIf(c -> Objects.equals(before == null ? null : before.get(c), now == null ? null : now.get(c)));
        return columns;
    }

    /** The window columns {@code metric}'s join maps, by their Entity name — the columns of its {@code absent}. */
    private static Map<String, PeriodColumn> window(EntityManifest entity, String metric, MetricManifest manifest) {
        return entity.metricJoins().stream().filter(j -> j.metric().equals(metric)).findFirst()
            .map(join -> MetricJoiners.windowColumns(join, manifest)).orElse(Map.of());
    }

    /** A row with no group's content, rebuilt from one {@code absent}, and the columns it could not rebuild exactly. */
    private record Read(Map<String, Object> values, Set<String> inexact) {

        boolean exact(Collection<String> columns) {
            return columns.stream().noneMatch(inexact::contains);
        }
    }

    /**
     * {@code absent} as a row carries it, each of {@code window}'s columns in the type family the view reads it as
     * ({@link PointKey#family}, as the view casts a joined value): null as null, a whole number of a {@code numeric}
     * column as the BigDecimal pgjdbc gives a {@code numeric} (a side's 0, the days). Nothing else is rebuilt: a date or
     * an instant is read through the session's zone, a fraction is parsed as a double.
     */
    private static Read read(JsonNode absent, Map<String, PeriodColumn> window) {
        Map<String, Object> values = new HashMap<>();
        Set<String> inexact = new HashSet<>();
        window.forEach((column, c) -> {
            JsonNode value = absent == null ? null : absent.get(column);
            if (value == null || value.isNull()) values.put(column, null);
            else if (PointKey.NUMERIC.equals(PointKey.family(c.sqlType())) && value.isIntegralNumber())
                values.put(column, value.decimalValue());
            else inexact.add(column);
        });
        return new Read(values, inexact);
    }
}
