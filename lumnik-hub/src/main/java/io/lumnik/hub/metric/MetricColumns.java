package io.lumnik.hub.metric;

import io.lumnik.hub.metric.AcrossColumns.AcrossColumn;
import io.lumnik.hub.metric.AcrossColumns.Role;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.OverTimeColumns.OverTimeColumn;
import io.lumnik.hub.view.ColumnKind;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.SequencedMap;
import java.util.function.Consumer;

/**
 * What a column of a metric's row means, all the way down (#2211): its kind, the definition rendered from the parsed
 * tree (never from the text it came from), a class column's labels, and every column it depends on. A {@code formula}
 * names its operands by name only, a {@code share} or a cut its input measure: the closure follows those names, so a
 * redefined input is seen from every column that reads it. A watch compares two generations by it (spec §10).
 */
public final class MetricColumns {

    /** What a column holds; never its SQL type, so a widened column keeps its meaning. */
    public enum Kind {
        NUMBER, DATE, TEXT, LABEL;

        /** Its name in a stored document: lower case. */
        public String stored() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * One column. {@code definition} is null for a key and {@code _disputed} (a key is the group itself);
     * {@code labels} are a class column's in their declared order, empty otherwise. {@code unit} is the manifest's (a
     * share is a percentage), null for a key, {@code _disputed}, a count, a date and a class label; {@code meaning} is
     * what an across or an over_time column holds of its entry, null for any other. A watch's fingerprint reads neither.
     */
    public record Column(Kind kind, String definition, List<String> labels, String unit, String meaning) {
        public Column {
            labels = List.copyOf(labels);
        }
    }

    private MetricColumns() {}

    /** The keys of a point, in order: the {@code by} columns, then the grain's, named after its unit. */
    public static List<String> keys(Validated v) {
        return MetricCompiler.groupKeys(v.m());
    }

    /**
     * The columns named, then every column they depend on, breadth first, each once. A name that is no column of the
     * metric's row is refused.
     */
    public static SequencedMap<String, Column> closure(Validated v, List<String> columns) {
        LinkedHashMap<String, Column> out = new LinkedHashMap<>();
        Deque<String> todo = new ArrayDeque<>(columns);
        List<String> keys = keys(v);
        while (!todo.isEmpty()) {
            String name = todo.removeFirst();
            if (!out.containsKey(name)) out.put(name, column(v, keys, name, todo::addLast));
        }
        return Collections.unmodifiableSequencedMap(out);
    }

    /** One column of the metric's row, without what it depends on. A name that is no column of it is refused. */
    public static Column column(Validated v, String name) {
        return column(v, keys(v), name, dependency -> { });
    }

    private static Column column(Validated v, List<String> keys, String name, Consumer<String> dependsOn) {
        MetricManifest m = v.m();
        if (keys.contains(name)) return new Column(Kind.TEXT, null, List.of(), null, null);
        if (name.equals(MetricCompiler.DISPUTED_COLUMN)) return new Column(Kind.NUMBER, null, List.of(), null, null);
        Measure measure = m.measures().get(name);
        if (measure != null) {
            if (measure instanceof Measure.Formula f)
                for (MetricExpr leaf : MetricValidator.leaves(f.expr()))
                    if (leaf instanceof MeasureRef r) dependsOn.accept(r.name());
            Kind kind = v.kindByMeasure().get(name) == MeasureKind.DATE ? Kind.DATE : Kind.NUMBER;
            return new Column(kind, MetricCompiler.measureDefinition(v, measure), List.of(), v.unitByMeasure().get(name),
                null);
        }
        for (AcrossColumn c : v.across()) {
            if (!c.column().equals(name)) continue;
            AcrossMeasure entry = m.across().entries().get(c.entry());
            dependsOn.accept(entry.of());
            boolean label = c.role() == Role.LABEL;
            return new Column(label ? Kind.LABEL : Kind.NUMBER, MetricCompiler.acrossDefinition(m.across(), entry),
                label && entry instanceof Cut cut ? cut.labels() : List.of(), c.unit(), c.meaning());
        }
        for (OverTimeColumn c : v.overTime()) {
            if (!c.column().equals(name)) continue;
            OverTime.Entry entry = m.overTime().entries().get(c.entry());
            dependsOn.accept(entry.of());
            boolean isClass = c.role() == OverTimeColumns.Role.CLASS;
            Kind kind = isClass ? Kind.LABEL : ColumnKind.ofType(c.sqlType()).temporal() ? Kind.DATE : Kind.NUMBER;
            return new Column(kind, MetricCompiler.overTimeDefinition(entry, v.e().zone()),
                isClass ? entry.preset().labels() : List.of(),
                c.inMeasureUnit() ? v.unitByMeasure().get(entry.of()) : null, c.meaning());
        }
        throw new IllegalArgumentException(name + " is not a column of " + m.name());
    }
}
