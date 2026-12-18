package io.lumnik.hub.metric;

import io.lumnik.common.text.Text;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.metric.AcrossColumns.AcrossColumn;
import io.lumnik.hub.metric.AcrossMeasure.Axis;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;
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
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.unit.UnitWarnings.Converted;
import io.lumnik.hub.unit.UnitWarnings.MeasureUnits;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.ResolvedView;
import io.lumnik.hub.view.ViewFilter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Checks a parsed {@link MetricManifest} against what its entity really has: scope, columns and their types,
 * {@code where}, output names, formulas and units. Pure: the caller reads the entity into {@link EntityColumns}.
 * Every refusal is an {@link IllegalArgumentException} naming the field path; none quotes a value read from data.
 */
public final class MetricValidator {

    private MetricValidator() {}

    /**
     * The manifest with what validation learned: each measure's unit (counts and date min/max have none) and kind, and
     * the columns of its {@code across} entries in view order (empty when it declares none), then those of its
     * {@code over_time} and {@code periods} entries. And what its units say (#2507): how a measure's figure becomes the
     * unit it declares ({@code conversionByMeasure}, the compiler's to render), or why the metric waits, invalid
     * ({@code waits}, its apply's to store).
     */
    public record Validated(MetricManifest m, EntityColumns e, Map<String, String> unitByMeasure,
                            Map<String, MeasureKind> kindByMeasure, List<AcrossColumn> across,
                            List<OverTimeColumn> overTime, List<PeriodColumn> periods,
                            Map<String, PeriodColumn> periodByColumn, Map<String, Converted> conversionByMeasure,
                            Optional<String> waits) {

        /** {@code periods} by column, built once: what {@link #periodColumn} reads. */
        public Validated(MetricManifest m, EntityColumns e, Map<String, String> unitByMeasure,
                         Map<String, MeasureKind> kindByMeasure, List<AcrossColumn> across,
                         List<OverTimeColumn> overTime, List<PeriodColumn> periods,
                         MeasureUnits measureUnits) {
            this(m, e, unitByMeasure, kindByMeasure, across, overTime, periods,
                periods.stream().collect(Collectors.toUnmodifiableMap(PeriodColumn::column, c -> c)),
                Map.copyOf(measureUnits.conversions()), measureUnits.waits());
        }

        /** The column of a periods entry named {@code name} (#2304), if it is one. */
        public Optional<PeriodColumn> periodColumn(String name) {
            return Optional.ofNullable(periodByColumn.get(name));
        }
    }

    public static Validated validate(MetricManifest m, EntityColumns e) {
        checkEntityAndScope(m, e);
        MetricManifestParser.measureCount(m.measures().size());
        Map<String, String> seen = new HashMap<>();
        checkOutputNames(m, seen);
        checkDurations(m, e, seen);
        EntityColumns rows = e.withDurations(m.durations());
        checkBy(m, rows);
        checkFilters(m.where(), "spec.where", rows);
        Measures measures = new Measures(m, rows);
        measures.resolveAll();
        Map<String, String> units = measures.units();
        Map<String, MeasureKind> kinds = measures.kinds();
        List<AcrossColumn> across = checkAcross(m, kinds, units, seen);
        return new Validated(m, rows, units, kinds, across, checkOverTime(m, rows, seen),
            checkPeriods(m, rows, units, seen), UnitWarnings.measureUnits(m, rows));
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
     * {@code spec.durations} (#2330): first no duration is read as a key or a period column, whatever else its entry
     * says, then each duration against the entity: both dates are temporal columns, distinct, the name is no column of
     * the entity's view (its formulas and joined columns too), claims an output name, and {@code open: coverage} has a
     * materialised metric.
     */
    private static void checkDurations(MetricManifest m, EntityColumns e, Map<String, String> seen) {
        Durations durations = m.durations();
        if (!durations.declared()) return;
        checkNoDurationIsAKey(m, durations);
        durations.entries().forEach((name, d) -> {
            String path = MetricManifestParser.SPEC_DURATIONS + "." + name;
            requireDurationDate(e, d.from(), path + ".from");
            requireDurationDate(e, d.to(), path + ".to");
            if (d.from().equals(d.to()))
                throw new IllegalArgumentException(path + ": from and to are the same column");
            // any column of the view, a formula's or a joined metric's too: the subselect reads it with *
            for (String column : e.viewColumns())
                if (column.equalsIgnoreCase(name))
                    throw new IllegalArgumentException(path + ": " + name + " is already a column of " + e.entity());
            claim(seen, name, path);
            if (d.open() == Durations.Open.COVERAGE) requireMaterialized(m, path + ".open", "its open lines are");
        });
    }

    private static void requireDurationDate(EntityColumns e, String column, String path) {
        requireColumn(e, column, path);
        if (!ColumnKind.ofType(e.pgTypes().get(column)).temporal())
            throw new IllegalArgumentException(path + ": " + column + " is a " + e.pgTypes().get(column)
                + " column; a duration needs a date or a timestamp");
    }

    /** A duration is a number of days per row: no key, no periods entry's column, no over_time period's. */
    private static void checkNoDurationIsAKey(MetricManifest m, Durations durations) {
        List<String> by = m.by();
        for (int i = 0; i < by.size(); i++) requireNotADuration(durations, by.get(i), "spec.by[" + i + "]", "a key");
        Grain grain = m.grain();
        if (grain != null)
            requireNotADuration(durations, grain.column(), "spec.by." + grain.unit(), "a key");
        List<String> within = m.across().within();
        for (int i = 0; i < within.size(); i++)
            requireNotADuration(durations, within.get(i), "spec.across.within[" + i + "]", "a key");
        m.periods().entries().forEach((name, entry) -> requireNotADuration(durations, entry.on(),
            "spec.periods." + name + ".on", "a periods entry"));
        m.overTime().entries().forEach((name, entry) -> requireNotADuration(durations, entry.period().column(),
            "spec.over_time." + name + ".period", "an over_time period"));
    }

    private static void requireNotADuration(Durations durations, String column, String path, String role) {
        if (column != null && durations.of(column).isPresent())
            throw new IllegalArgumentException(path + ": " + column + " is a duration, a number of days per row; "
                + role + " reads a column of the entity");
    }

    /**
     * {@code spec.across} (#2161): {@code within} against the metric's keys, each entry's measure, then every column
     * the entries add claimed in the same {@code seen} map as the keys and measures, and held to PostgreSQL's length.
     * An entry that is a share of the measure's total reads a measure that adds up (#2392); a quantile over one that
     * does not keeps its classes and counts, and adds no class share.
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
            Measure read = m.measures().get(of);
            boolean addsUp = additive(read);
            String ofATotal = shareOfATotal(measure);
            if (ofATotal != null && !addsUp)
                throw new IllegalArgumentException(path + ": " + ofATotal + " needs a measure that adds up (a sum or a "
                    + "count); '" + of + "' is " + what(read));
            for (AcrossColumn c : AcrossColumns.of(entry, measure, units.get(of), addsUp)) {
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
        requireNoGrain(m, "spec.over_time", "over_time");
        List<OverTimeColumn> columns = new ArrayList<>();
        overTime.entries().forEach((name, entry) -> {
            String path = "spec.over_time." + name;
            requireMaterialized(m, path, "its series is");
            Measure measure = m.measures().get(entry.of());
            if (measure == null)
                throw new IllegalArgumentException(path + ": '" + Text.clip(entry.of(), 40)
                    + "' is not a measure of this metric");
            if (!additive(measure))
                throw new IllegalArgumentException(path + ": '" + entry.of() + "' is not a sum or a count; "
                    + "over_time reads a sum or a count, a value that adds up period by period");
            requireTemporal(e, entry.period().column(), path + ".period");
            for (OverTimeColumn c : OverTimeColumns.of(entry)) {
                claimEntryColumn(seen, c.column(), name, path);
                columns.add(c);
            }
        });
        return List.copyOf(columns);
    }

    /**
     * {@code spec.periods} (#2304): a materialised metric with no time grain in {@code by}; each entry over {@code sum}
     * and {@code count} measures, cut in a temporal column of the entity; the entry's name and every column it adds
     * claimed in the same {@code seen} map and held to PostgreSQL's length; then each formula over the entry's own
     * operands, its units held strictly ({@link MetricUnits#checkStrict}).
     */
    private static List<PeriodColumn> checkPeriods(MetricManifest m, EntityColumns e, Map<String, String> units,
                                                   Map<String, String> seen) {
        Periods periods = m.periods();
        if (!periods.declared()) return List.of();
        List<PeriodColumn> columns = new ArrayList<>();
        periods.entries().forEach((name, entry) -> {
            String path = "spec.periods." + name;
            requireMaterialized(m, path, "its windows are");
            requireNoGrain(m, path, "periods");
            requireTemporal(e, entry.on(), path + ".on");
            for (int i = 0; i < entry.measures().size(); i++) {
                String of = entry.measures().get(i);
                Measure measure = m.measures().get(of);
                if (measure == null)
                    throw new IllegalArgumentException(path + ".measures[" + i + "]: '" + Text.clip(of, 40)
                        + "' is not a measure of this metric");
                if (!additive(measure))
                    throw new IllegalArgumentException(path + ".measures[" + i + "]: '" + of + "' is not a sum or a "
                        + "count; periods read a sum or a count, a value that adds up over a window");
            }
            claim(seen, name, path);
            List<PeriodColumn> own = PeriodColumns.of(entry, units, m.measures());
            for (PeriodColumn c : own) claimEntryColumn(seen, c.column(), name, path);
            checkPeriodFormulas(entry, units, path, e.vocabulary());
            columns.addAll(own);
        });
        return List.copyOf(columns);
    }

    /**
     * The formulas of one entry, in declared order: an operand is {@code <measure>_current} or {@code <measure>_previous}
     * of the entry's measures, or an earlier formula (so the formulas form no cycle). A measure's sides carry its unit,
     * a count's carry none, an earlier formula its declared one.
     */
    private static void checkPeriodFormulas(Periods.Entry entry, Map<String, String> units, String path,
                                            Vocabulary vocabulary) {
        Map<String, String> known = new HashMap<>();
        Set<String> unitless = new HashSet<>();
        for (String of : entry.measures())
            for (String side : List.of(of + "_current", of + "_previous")) {
                String unit = units.get(of);
                if (unit == null) unitless.add(side);
                else known.put(side, unit);
            }
        for (Map.Entry<String, Periods.Formula> declared : entry.formulas().entrySet()) {
            String at = path + ".formulas." + declared.getKey();
            Periods.Formula f = declared.getValue();
            for (String ref : f.operands()) {
                if (known.containsKey(ref) || unitless.contains(ref)) continue;
                if (entry.formulas().containsKey(ref))
                    throw new IllegalArgumentException(at + ".formula: '" + Text.clip(ref, 40) + "' is not declared "
                        + "before this formula; a formula reads the entry's earlier formulas only, which keeps them "
                        + "acyclic");
                throw new IllegalArgumentException(at + ".formula: '" + Text.clip(ref, 40) + "' is not an operand of "
                    + "this entry; an operand is <measure>_current or <measure>_previous of the entry's measures, or "
                    + "an earlier formula");
            }
            MetricManifestParser.requireUnit(f.unit(), at);
            MetricUnits.checkStrict(f.expr(), f.unit(), known, unitless, at, vocabulary);
            known.put(declared.getKey(), f.unit());
        }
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

    /**
     * A windowed entry — over_time's (#2248), periods' (#2304) — is cut at the sources' coverage, known when a result
     * is built: a materialised metric. {@code cut} names what is cut ("its series is", "its windows are").
     */
    private static void requireMaterialized(MetricManifest m, String path, String cut) {
        if (!m.materialize())
            throw new IllegalArgumentException(path + " needs materialize: true: " + cut + " cut at the sources' "
                + "coverage, known when a result is built");
    }

    /** A windowed {@code section} (over_time, periods) has no time grain in {@code spec.by}: the period is its entry's. */
    private static void requireNoGrain(MetricManifest m, String path, String section) {
        if (m.grain() != null)
            throw new IllegalArgumentException(path + ": a metric with " + section + " has no time grain in spec.by; "
                + "the period is the entry's own");
    }

    /** The column a windowed entry is cut on: a column of the entity, a date or a timestamp. */
    private static void requireTemporal(EntityColumns e, String column, String path) {
        requireColumn(e, column, path);
        if (!ColumnKind.ofType(e.pgTypes().get(column)).temporal())
            throw new IllegalArgumentException(path + ": " + column + " is a " + e.pgTypes().get(column)
                + " column; a period needs a date or a timestamp");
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

    /**
     * A value that adds up, period by period or group by group: a count or a sum, filtered or not (#2299, #2392). A
     * formula may be a ratio, so the hub never claims one adds up.
     */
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

    /** What a measure is, in a refusal's words: its aggregate (#2392). */
    private static String what(Measure measure) {
        return switch (measure) {
            case CountRows c -> "a count";
            case CountColumn c -> "a count";
            case CountDistinct c -> "a distinct count";
            case Aggregate a -> switch (a.fn()) {
                case "sum" -> "a sum";
                case "avg" -> "an average";
                case "min" -> "a minimum";
                default -> "a maximum";
            };
            case Formula f -> "a formula";
            case Filtered f -> what(f.measure());
        };
    }

    /**
     * The key of an across entry whose figure is a share of its measure's total (#2392), as the integrator wrote it:
     * {@code share}, and {@code pareto} or the preset that expands to it, whose class is read from that share; null for
     * a rank or a quantile, which only order the values.
     */
    private static String shareOfATotal(AcrossMeasure entry) {
        return switch (entry) {
            case Share s -> "share";
            case Cut c when c.axis() != Axis.WEIGHT -> null;
            case Cut c -> c.preset() != null ? "preset: " + c.preset() : c.axis().key();
            case Rank r -> null;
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
            notANumber(column, e.pgTypes().get(column), e.entity()).ifPresent(why -> {
                throw new IllegalArgumentException(fnPath + ": " + why);
            });
        }

        private void formula(String name, Formula f, String path) {
            String fnPath = path + ".formula";
            resolving.add(name);
            for (String ref : measureRefs(f.expr())) {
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
            MetricUnits.checkDeclared(f.expr(), f.unit(), units, path, e.vocabulary());
            units.put(name, f.unit());
            kinds.put(name, MeasureKind.NUMBER);
        }
    }

    /**
     * Why {@code column} of {@code entity}, of catalog type {@code type} (null: text), is not a number, and for text how to
     * retype it; empty when it is one. Asked of a measure's column, and of an Entity formula's operand (#2300).
     */
    public static Optional<String> notANumber(String column, String type, String entity) {
        ColumnKind kind = ColumnKind.ofType(type);
        if (kind.number()) return Optional.empty();
        if (kind == ColumnKind.TEXT)
            return Optional.of(column + " is text in " + entity
                + ". To retype it: type it in the connector's mapping (`parse-number`), delete the entities over "
                + "its table, `lm connector delete <connector> --force` (drops the table and its rows), apply "
                + "the connector, run it, apply the entities, then the metrics again.");
        return Optional.of(column + " is a " + type + " column in " + entity + "; it needs a numeric column");
    }

    /** The leaves of an expression (columns, measure references, literals), in order of appearance. */
    public static List<MetricExpr> leaves(MetricExpr expr) {
        List<MetricExpr> out = new ArrayList<>();
        addLeaves(expr, out);
        return out;
    }

    /** The names an expression's measure references name, in order of appearance, each once. */
    public static List<String> measureRefs(MetricExpr expr) {
        Set<String> refs = new LinkedHashSet<>();
        for (MetricExpr leaf : leaves(expr)) if (leaf instanceof MeasureRef r) refs.add(r.name());
        return List.copyOf(refs);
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
