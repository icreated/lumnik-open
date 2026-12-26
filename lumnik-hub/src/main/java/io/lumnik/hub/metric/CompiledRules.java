package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.view.ViewFilter;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The rules of the compiled SQL that give a manifest other figures than an earlier hub did, its words unchanged. A metric
 * keeps the SQL it was compiled to until it is compiled again, so a compilation records the rules it follows
 * ({@code rules} of its citation), and what compares two generations reads them there, never in the code that runs: a
 * watch that took the code's word would start its new baseline on the old figures, then decide on the shift.
 */
public final class CompiledRules {

    /** #2710: a period whose rows hold no value leaves the over_time statistics empty; it counted 0. */
    private static final String UNKNOWN_PERIODS = "unknown-periods";
    /** #2711: a filter's date with no offset is the entity's zone's, named after it: another zone cuts elsewhere. */
    private static final String WHERE_IN_ZONE = "where-in-zone:";

    private CompiledRules() {}

    /** The rules a compilation of {@code v} follows and an earlier hub's did not. */
    static List<String> of(Validated v) {
        List<String> rules = new ArrayList<>();
        if (v.m().overTime().entries().values().stream().anyMatch(e -> mayBeUnknown(v, e))) rules.add(UNKNOWN_PERIODS);
        if (zoned(v, v.m().where()) || v.m().measures().keySet().stream().anyMatch(name -> zoned(v, name)))
            rules.add(WHERE_IN_ZONE + v.e().zone());
        return rules;
    }

    /**
     * Those of {@code stored} that {@code column}'s own figure follows; what it depends on answers for itself
     * ({@link MetricColumns#closure}).
     */
    public static List<String> of(Validated v, String column, Collection<String> stored) {
        if (stored.isEmpty()) return List.of();
        boolean unknown = v.overTime().stream().anyMatch(c -> c.column().equals(column)
            && mayBeUnknown(v, v.m().overTime().entries().get(c.entry())));
        boolean zoned = zoned(v, column) || zoned(v, v.m().where()) && !MetricColumns.keys(v).contains(column);
        return stored.stream().filter(r -> r.equals(UNKNOWN_PERIODS) ? unknown : r.startsWith(WHERE_IN_ZONE) && zoned)
            .toList();
    }

    /** The rules {@code metric} was compiled by, as its stored version says, for {@code tenant} that reads it. */
    public static List<String> stored(Connection c, long tenant, String metric, int version) {
        return MetricStore.citationAt(c, tenant, metric, version).map(StoredCitation::rules).orElse(List.of());
    }

    /** A sum over rows that hold no value is unknown; a count is always known. */
    private static boolean mayBeUnknown(Validated v, OverTime.Entry e) {
        Measure of = v.m().measures().get(e.of());
        return (of instanceof Measure.Filtered f ? f.measure() : of) instanceof Measure.Aggregate;
    }

    private static boolean zoned(Validated v, String measure) {
        return v.m().measures().get(measure) instanceof Measure.Filtered f && zoned(v, f.where());
    }

    private static boolean zoned(Validated v, List<ViewFilter> filters) {
        return filters.stream().anyMatch(f -> MetricCompiler.inZone(f, v.e()) != f);
    }
}
