package io.lumnik.hub.metric;

import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.view.ViewFilter;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;

/**
 * A parsed kind:Metric manifest. The record's checks are a backstop that applies the parser's rules, so no malformed
 * record can exist. A parsed manifest is refused earlier, by the parser, with its indexed path ({@code spec.by[1]});
 * a hand-built one gets the record's path ({@code spec.by}). The entity's columns are checked at apply.
 * {@code materialize} (#2156): the metric reads its published points instead of recomputing over its entity.
 */
public record MetricManifest(String name, String scope, String title, String description, String entity,
                             List<ViewFilter> where, List<String> by, Grain grain,
                             SequencedMap<String, Measure> measures, boolean materialize,
                             Across across, OverTime overTime, Periods periods,
                             Durations durations) {

    /** A metric that is not materialised, the default. */
    public MetricManifest(String name, String scope, String title, String description, String entity,
                          List<ViewFilter> where, List<String> by, Grain grain, SequencedMap<String, Measure> measures) {
        this(name, scope, title, description, entity, where, by, grain, measures, false, Across.NONE, OverTime.NONE);
    }

    /** A metric with no {@code durations} (#2330). */
    public MetricManifest(String name, String scope, String title, String description, String entity,
                          List<ViewFilter> where, List<String> by, Grain grain, SequencedMap<String, Measure> measures,
                          boolean materialize, Across across, OverTime overTime, Periods periods) {
        this(name, scope, title, description, entity, where, by, grain, measures, materialize, across, overTime,
            periods, Durations.NONE);
    }

    /** A metric with no {@code periods} (#2304). */
    public MetricManifest(String name, String scope, String title, String description, String entity,
                          List<ViewFilter> where, List<String> by, Grain grain, SequencedMap<String, Measure> measures,
                          boolean materialize, Across across, OverTime overTime) {
        this(name, scope, title, description, entity, where, by, grain, measures, materialize, across, overTime,
            Periods.NONE);
    }

    /** A metric with no {@code over_time} (#2248). */
    public MetricManifest(String name, String scope, String title, String description, String entity,
                          List<ViewFilter> where, List<String> by, Grain grain, SequencedMap<String, Measure> measures,
                          boolean materialize, Across across) {
        this(name, scope, title, description, entity, where, by, grain, measures, materialize, across, OverTime.NONE);
    }

    /**
     * The parser's rules: the name, the scope (an identifier and a scope tag), the entity identifier, a title (stored
     * stripped, as the parser stores it), each {@code by} column, the grain, and each measure's name and presence. No {@code where}, no {@code by} and no
     * {@code measures} are empty, never null; no {@code across} is {@link Across#NONE}; each is an unmodifiable copy, the measures in their declared order, and a
     * null element of {@code where} or {@code by} is refused. Empty measures are refused where measures are checked,
     * the parser and the validator.
     */
    public MetricManifest {
        MetricManifestParser.metricName(name);
        MetricManifestParser.identifier(scope, "spec.scope");
        scope = ManifestKeys.scopeTag(scope);
        title = MetricManifestParser.title(title == null ? null : title.strip());
        MetricManifestParser.identifier(entity, "spec.source.entity");
        by = copy(by, "spec.by");
        for (int i = 0; i < by.size(); i++) MetricManifestParser.column(by.get(i), "spec.by[" + i + "]");
        if (grain != null) {
            MetricManifestParser.grainUnit(grain.unit(), "spec.by");
            MetricManifestParser.column(grain.column(), "spec.by." + grain.unit());
        }
        where = copy(where, "spec.where");
        LinkedHashMap<String, Measure> declared =
            measures == null ? new LinkedHashMap<>() : new LinkedHashMap<>(measures);
        declared.forEach((measure, m) -> {
            MetricManifestParser.measureName(measure);
            if (m == null) throw new IllegalArgumentException("spec.measures." + measure + " is required");
        });
        measures = Collections.unmodifiableSequencedMap(declared);
        across = across == null ? Across.NONE : across;
        overTime = overTime == null ? OverTime.NONE : overTime;
        periods = periods == null ? Periods.NONE : periods;
        durations = durations == null ? Durations.NONE : durations;
    }

    private static <T> List<T> copy(List<T> list, String path) {
        if (list == null) return List.of();
        for (int i = 0; i < list.size(); i++)
            if (list.get(i) == null) throw new IllegalArgumentException(path + "[" + i + "] is required");
        return List.copyOf(list);
    }

    /**
     * {@code spec.across} (#2161): the groups' positions among their peers. {@code within} are keys of the metric
     * (the population is one such partition; empty = the whole view), {@code entries} the declared columns in order.
     * Whether those keys and measures exist is the validator's to check.
     */
    public record Across(List<String> within, SequencedMap<String, AcrossMeasure> entries) {

        /** No {@code spec.across}. */
        public static final Across NONE = new Across(List.of(), new LinkedHashMap<>());

        public Across {
            within = copy(within, "spec.across.within");
            for (int i = 0; i < within.size(); i++)
                MetricManifestParser.column(within.get(i), "spec.across.within[" + i + "]");
            MetricManifestParser.distinct(within, "spec.across.within");
            LinkedHashMap<String, AcrossMeasure> declared =
                entries == null ? new LinkedHashMap<>() : new LinkedHashMap<>(entries);
            MetricManifestParser.acrossCount(declared.size());
            declared.forEach((entry, m) -> {
                MetricManifestParser.acrossName(entry);
                if (m == null) throw new IllegalArgumentException("spec.across." + entry + " is required");
            });
            entries = Collections.unmodifiableSequencedMap(declared);
        }

        /** Whether the metric declares any {@code across} entry. */
        public boolean declared() {
            return !entries.isEmpty();
        }
    }

    /** The time grain of {@code by}: {@code unit} is day, week, month or year. */
    public record Grain(String unit, String column) {}
}
