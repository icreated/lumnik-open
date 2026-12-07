package io.lumnik.hub.metric;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.metric.AcrossColumns.AcrossColumn;
import io.lumnik.hub.metric.Measure.Aggregate;
import io.lumnik.hub.metric.Measure.CountColumn;
import io.lumnik.hub.metric.Measure.CountDistinct;
import io.lumnik.hub.metric.Measure.CountRows;
import io.lumnik.hub.metric.Measure.Filtered;
import io.lumnik.hub.metric.Measure.Formula;
import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.OverTimeColumns.OverTimeColumn;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.ResolvedView;
import io.lumnik.hub.view.ViewFilter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Checks a parsed {@link MetricManifest} against what its entity really has: scope, columns and their types,
 * {@code where}, output names, formulas and units. Pure: the caller reads the entity into {@link EntityColumns}.
 * Every refusal is an {@link IllegalArgumentException} naming the field path; none quotes a value read from data.
 */
public final class MetricValidator {

    private MetricValidator() {}

    /**
     * The manifest with what validation learned: each measure's unit (counts and date min/max have none) and kind, and
     * the columns of its {@code across} entries in view order (empty when it declares none).
     */
    public record Validated(MetricManifest m, EntityColumns e, Map<String, String> unitByMeasure,
                            Map<String, MeasureKind> kindByMeasure, List<AcrossColumn> across,
                            List<OverTimeColumn> overTime) {}

    public static Validated validate(MetricManifest m, EntityColumns e) {
        checkEntityAndScope(m, e);
        MetricManifestParser.measureCount(m.measures().size());
        Map<String, String> seen = new HashMap<>();
        checkOutputNames(m, seen);
        checkBy(m, e);
        checkFilters(m.where(), "spec.where", e);
        Measures measures = new Measures(m, e);
        measures.resolveAll();
        Map<String, String> units = measures.units();
        Map<String, MeasureKind> kinds = measures.kinds();
        List<AcrossColumn> across = checkAcross(m, kinds, units, seen);
        return new Validated(m, e, units, kinds, across, checkOverTime(m, e, seen));
    }

    private static void checkEntityAndScope(MetricManifest m, EntityColumns e) {
        // entity names are case-insensitive on the hub, as its stored names, lock keys and view names are
        if (!m.entity().equalsIgnoreCase(e.entity()))
            throw new IllegalArgumentException("spec.source.entity must be " + e.entity());
        if (!e.scopes().contains(m.scope()))
            throw new IllegalArgumentException("spec.scope '" + m.scope() + "' is not a scope of " + e.entity());
    }

    /**
     * Output names are unique case-insensitively; the {@code _} prefix is the hub's. The record holds their shape: a
     * measure's name is lower-case and starts with a letter, so only a {@code by} column can start with {@code _}.
     */
    private static void checkOutputNames(MetricManifest m, Map<String, String> seen) {
        List<String> by = m.by();
        for (int i = 0; i < by.size(); i++) claim(seen, by.get(i), "spec.by[" + i + "]");
        Grain grain = m.grain();
        if (grain != null) {
            String path = "spec.by." + grain.unit();
            claim(seen, grain.unit(), path);
            for (String dimension : by)
                if (dimension.equalsIgnoreCase(grain.column()))
                    throw new IllegalArgumentException(path + ": '" + dimension
                        + "' is both a dimension and the grain column; keep one of them");
        }
        for (String name : m.measures().keySet()) claim(seen, name, "spec.measures");
    }

    /**
     * {@code spec.across} (#2161): {@code within} against the metric's keys, each entry's measure, then every column
     * the entries add claimed in the same {@code seen} map as the keys and measures, and held to PostgreSQL's length.
     */
    private static List<AcrossColumn> checkAcross(MetricManifest m, Map<String, MeasureKind> kinds,
                                                  Map<String, String> units, Map<String, String> seen) {
        Across across = m.across();
        if (!across.declared()) return List.of();
        checkWithin(m, across);
        List<AcrossColumn> columns = new ArrayList<>();
        across.entries().forEach((entry, measure) -> {
            String path = "spec.across." + entry;
            String of = measure.of();
            if (!m.measures().containsKey(of))
                throw new IllegalArgumentException(path + ": '" + Text.clip(of, 40)
                    + "' is not a measure of this metric");
            if (kinds.get(of) != MeasureKind.NUMBER)
                throw new IllegalArgumentException(path + ": '" + of + "' is a date; an across entry needs a number");
            for (AcrossColumn c : AcrossColumns.of(entry, measure, units.get(of))) {
                claimEntryColumn(seen, c.column(), entry, path);
                columns.add(c);
            }
        });
        return List.copyOf(columns);
    }

    /**
     * {@code within}: keys of the metric (its {@code by} columns and its grain's unit), a strict subset of them, and
     * the grain's unit whenever there is both a grain and a dimension. A metric without keys has no groups to place.
     */
    private static void checkWithin(MetricManifest m, Across across) {
        String path = "spec.across.within";
        List<String> keys = new ArrayList<>(m.by());
        if (m.grain() != null) keys.add(m.grain().unit());
        if (keys.isEmpty())
            throw new IllegalArgumentException("spec.across: a metric needs at least one by column or a time grain "
                + "to have groups to place");
        for (String name : across.within())
            if (!keys.contains(name))
                throw new IllegalArgumentException(path + ": '" + Text.clip(name, 40)
                    + "' is not a key of this metric");
        if (!across.within().isEmpty() && across.within().size() == keys.size())
            throw new IllegalArgumentException(path + " must be a strict subset of the keys: naming all of them "
                + "leaves one group per population");
        if (m.grain() != null && !m.by().isEmpty() && !across.within().contains(m.grain().unit()))
            throw new IllegalArgumentException(path + " must name " + m.grain().unit()
                + ": with a grain and a by column, a population is one period");
    }

    /**
     * {@code spec.over_time} (#2248): a materialised metric with no time grain in {@code by}; each entry over a
     * {@code sum} or a {@code count} measure, cut in a period of a temporal column of the entity; every column it adds
     * claimed in the same {@code seen} map and held to PostgreSQL's length.
     */
    private static List<OverTimeColumn> checkOverTime(MetricManifest m, EntityColumns e, Map<String, String> seen) {
        OverTime overTime = m.overTime();
        if (!overTime.declared()) return List.of();
        if (m.grain() != null)
            throw new IllegalArgumentException("spec.over_time: a metric with over_time has no time grain in spec.by; "
                + "the period is the entry's own");
        List<OverTimeColumn> columns = new ArrayList<>();
        overTime.entries().forEach((name, entry) -> {
            String path = "spec.over_time." + name;
            if (!m.materialize())
                throw new IllegalArgumentException(path + " needs materialize: true: its series is cut at the sources' "
                    + "coverage, known when a result is built");
            Measure measure = m.measures().get(entry.of());
            if (measure == null)
                throw new IllegalArgumentException(path + ": '" + Text.clip(entry.of(), 40)
                    + "' is not a measure of this metric");
            if (!additive(measure))
                throw new IllegalArgumentException(path + ": '" + entry.of() + "' is not a sum or a count; "
                    + "over_time reads a sum or a count, a value that adds up period by period");
            String periodPath = path + ".period";
            requireColumn(e, entry.period().column(), periodPath);
            if (!ColumnKind.ofType(e.pgTypes().get(entry.period().column())).temporal())
                throw new IllegalArgumentException(periodPath + ": " + entry.period().column() + " is a "
                    + e.pgTypes().get(entry.period().column()) + " column; a period needs a date or a timestamp");
            for (OverTimeColumn c : OverTimeColumns.of(entry)) {
                claimEntryColumn(seen, c.column(), name, path);
                columns.add(c);
            }
        });
        return List.copyOf(columns);
    }

    /**
     * Claims {@code column}, an output column entry {@code entry} names, and holds it to PostgreSQL's limit for a column
     * name: the refusal names the part the entry's name adds to, never the name, echoed by {@code path}.
     */
    private static void claimEntryColumn(Map<String, String> seen, String column, String entry, String path) {
        claim(seen, column, path);
        if (column.getBytes(StandardCharsets.UTF_8).length > SqlIdentifiers.MAX_NAME_BYTES)
            throw new IllegalArgumentException(path + ": the column the entry's name makes with '"
                + column.substring(entry.length()) + "' is longer than " + SqlIdentifiers.MAX_NAME_BYTES
                + " bytes, PostgreSQL's limit for a column name; shorten the entry's name");
    }

    /** {@code path} never holds the name: the name is echoed once, clipped. */
    private static void claim(Map<String, String> seen, String name, String path) {
        String shown = "'" + Text.clip(name, 40) + "'";
        if (name.startsWith("_"))
            throw new IllegalArgumentException(path + ": " + shown
                + " is reserved: names starting with _ are the hub's");
        String earlier = seen.putIfAbsent(name.toLowerCase(Locale.ROOT), path);
        if (earlier != null)
            throw new IllegalArgumentException(path + ": " + shown + " is already an output name (" + earlier
                + "), names differ by more than case");
    }

    private static void requireColumn(EntityColumns e, String column, String path) {
        if (column == null || !e.pgTypes().containsKey(column))
            throw new IllegalArgumentException(path + ": " + e.entity() + " has no column '" + column + "'");
    }

    private static void checkBy(MetricManifest m, EntityColumns e) {
        List<String> by = m.by();
        if (by.size() > MetricManifestParser.MAX_BY_COLUMNS)
            throw new IllegalArgumentException("spec.by takes at most " + MetricManifestParser.MAX_BY_COLUMNS
                + " columns, plus one time grain");
        for (int i = 0; i < by.size(); i++) requireColumn(e, by.get(i), "spec.by[" + i + "]");
        Grain grain = m.grain();
        if (grain != null) {
            String path = "spec.by." + grain.unit();
            requireColumn(e, grain.column(), path);
            if (!ColumnKind.ofType(e.pgTypes().get(grain.column())).temporal())
                throw new IllegalArgumentException(path + ": " + grain.column() + " is a "
                    + e.pgTypes().get(grain.column()) + " column; a time grain needs a date or a timestamp");
        }
    }

    /** A value that adds up period by period: a count or a sum, filtered or not (#2299). */
    private static boolean additive(Measure measure) {
        return switch (measure) {
            case CountRows c -> true;
            case CountColumn c -> true;
            case Aggregate a -> a.fn().equals("sum");
            case CountDistinct c -> false;
            case Formula f -> false;
            case Filtered f -> additive(f.measure());
        };
    }

    /**
     * Each filter of a {@code where}, the metric's or a measure's own (#2299), goes through {@link ViewFilter#resolve},
     * with the entity's columns and declared domains: its shape first ({@link ViewFilter#requireWellFormed}), then its
     * column here, so an unknown one is named as the entity's; the domain, range and ordering checks are resolve's. Each
     * refusal is at {@code where[i]}.
     */
    private static void checkFilters(List<ViewFilter> filters, String where, EntityColumns e) {
        if (filters.isEmpty()) return;
        List<ResolvedView.Column> shown = new ArrayList<>();
        List<SchemaCard.Column> card = new ArrayList<>();
        e.pgTypes().forEach((name, type) -> {
            List<String> domain = e.domains().getOrDefault(name, List.of());
            shown.add(new ResolvedView.Column(name, name, type, domain));
            card.add(new SchemaCard.Column(name, type, name, null, null, domain));
        });
        ResolvedView view = new ResolvedView(e.entity(), e.entity(), shown);
        SchemaCard.Table table = new SchemaCard.Table(e.entity(), e.entity(), card);
        for (int i = 0; i < filters.size(); i++) {
            ViewFilter f = filters.get(i);
            String path = where + "[" + i + "]";
            at(path, () -> ViewFilter.requireWellFormed(f));
            requireColumn(e, f.column(), path);
            at(path, () -> ViewFilter.resolve(f, view, table));
        }
    }

    /** Runs {@code check}, its refusal prefixed with {@code path}. */
    private static void at(String path, Runnable check) {
        try {
            check.run();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(path + ": " + ex.getMessage(), ex);
        }
    }

    /** The measures: columns, types, units and formula references, each resolved once, a formula after its operands. */
    private static final class Measures {
        private final MetricManifest m;
        private final EntityColumns e;
        private final Map<String, String> units = new LinkedHashMap<>();
        private final Map<String, MeasureKind> kinds = new LinkedHashMap<>();
        private final List<String> resolving = new ArrayList<>();

        Measures(MetricManifest m, EntityColumns e) {
            this.m = m;
            this.e = e;
        }

        void resolveAll() {
            for (String name : m.measures().keySet()) resolve(name);
        }

        /** Each measure's unit, once {@link #resolveAll} ran: counts and date min/max have none. */
        Map<String, String> units() {
            return Map.copyOf(units);
        }

        /** Each measure's kind, once {@link #resolveAll} ran. */
        Map<String, MeasureKind> kinds() {
            return Map.copyOf(kinds);
        }

        private void resolve(String name) {
            if (kinds.containsKey(name)) return;
            resolve(name, m.measures().get(name), "spec.measures." + name);
        }

        private void resolve(String name, Measure measure, String path) {
            switch (measure) {
                case Filtered f -> {
                    checkFilters(f.where(), path + ".where", e);
                    resolve(name, f.measure(), path);
                }
                case CountRows c -> kinds.put(name, MeasureKind.NUMBER);
                case CountColumn c -> {
                    requireColumn(e, c.column(), path + ".count");
                    kinds.put(name, MeasureKind.NUMBER);
                }
                case CountDistinct c -> {
                    requireColumn(e, c.column(), path + ".count_distinct");
                    kinds.put(name, MeasureKind.NUMBER);
                }
                case Aggregate a -> aggregate(name, a, path);
                case Formula f -> formula(name, f, path);
            }
        }

        private void aggregate(String name, Aggregate a, String path) {
            String fnPath = path + "." + a.fn();
            boolean date = false;
            if (a.expr() instanceof Column c && !a.fn().equals("sum") && !a.fn().equals("avg")) {
                requireColumn(e, c.name(), fnPath);
                ColumnKind kind = ColumnKind.ofType(e.pgTypes().get(c.name()));
                date = kind.temporal();
                if (!date) requireNumeric(c.name(), fnPath);
            } else {
                for (MetricExpr leaf : leaves(a.expr())) {
                    if (!(leaf instanceof Column c)) continue;
                    requireColumn(e, c.name(), fnPath);
                    requireNumeric(c.name(), fnPath);
                }
            }
            if (date) {
                if (a.unit() != null)
                    throw new IllegalArgumentException(path + ".unit: a date has no unit; remove it from this "
                        + a.fn());
            } else {
                MetricManifestParser.requireUnit(a.unit(), path);
                units.put(name, a.unit());
            }
            kinds.put(name, date ? MeasureKind.DATE : MeasureKind.NUMBER);
        }

        private void requireNumeric(String column, String fnPath) {
            String type = e.pgTypes().get(column);
            ColumnKind kind = ColumnKind.ofType(type);
            if (kind.number()) return;
            if (kind == ColumnKind.TEXT)
                throw new IllegalArgumentException(fnPath + ": " + column + " is text in " + e.entity()
                    + ". To retype it: type it in the connector's mapping (`parse-number`), delete the entities over "
                    + "its table, `lm connector delete <connector> --force` (drops the table and its rows), apply "
                    + "the connector, run it, apply the entities, then the metrics again.");
            throw new IllegalArgumentException(fnPath + ": " + column + " is a " + type + " column in "
                + e.entity() + "; it needs a numeric column");
        }

        private void formula(String name, Formula f, String path) {
            String fnPath = path + ".formula";
            resolving.add(name);
            Set<String> refs = new LinkedHashSet<>();
            for (MetricExpr leaf : leaves(f.expr())) if (leaf instanceof MeasureRef r) refs.add(r.name());
            for (String ref : refs) {
                if (!m.measures().containsKey(ref))
                    throw new IllegalArgumentException(fnPath + ": '" + ref + "' is not a measure of this metric");
                if (resolving.contains(ref)) {
                    List<String> cycle = new ArrayList<>(resolving.subList(resolving.indexOf(ref), resolving.size()));
                    cycle.add(ref);
                    throw new IllegalArgumentException(fnPath + ": the formulas form a cycle: "
                        + String.join(" -> ", cycle));
                }
                resolve(ref);
                if (kinds.get(ref) == MeasureKind.DATE)
                    throw new IllegalArgumentException(fnPath + ": '" + ref + "' is a date; a formula needs numbers");
            }
            resolving.remove(name);
            MetricManifestParser.requireUnit(f.unit(), path);
            MetricUnits.checkDeclared(f.expr(), f.unit(), units, path);
            units.put(name, f.unit());
            kinds.put(name, MeasureKind.NUMBER);
        }
    }

    /** The leaves of an expression (columns, measure references, literals), in order of appearance. */
    static List<MetricExpr> leaves(MetricExpr expr) {
        List<MetricExpr> out = new ArrayList<>();
        addLeaves(expr, out);
        return out;
    }

    private static void addLeaves(MetricExpr expr, List<MetricExpr> out) {
        switch (expr) {
            case Column c -> out.add(c);
            case MeasureRef r -> out.add(r);
            case Literal l -> out.add(l);
            case Neg n -> addLeaves(n.e(), out);
            case Binary b -> {
                addLeaves(b.l(), out);
                addLeaves(b.r(), out);
            }
            case Call c -> c.args().forEach(arg -> addLeaves(arg, out));
        }
    }
}
