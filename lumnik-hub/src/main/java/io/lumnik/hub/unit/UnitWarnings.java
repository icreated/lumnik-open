package io.lumnik.hub.unit;

import io.lumnik.common.text.Text;
import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.Scale;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.lux.VitalManifest;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.Measure;
import io.lumnik.hub.metric.MetricExpr;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.view.ViewFilter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * What an apply says of the units it reads (#2474): each is looked up in {@link UnitCatalogue}, and only a near miss
 * ({@code Kg}) or an ambiguous symbol ({@code gal}) is said, as a warning — never a refusal, and the unit is kept as
 * written. A known unit, one the hub does not know ({@code lots}: legitimate) and one read from the row
 * ({@code {column}}) say nothing. Then (#2476) what the declared units say of what reads them, each warning naming a
 * remedy that exists today.
 */
public final class UnitWarnings {

    private UnitWarnings() {}

    /**
     * The warnings of an Entity's columns, then of its formulas, in declared order. A reading before (#2436) carries its
     * reading's unit: a mistake in it is said once, under the key written (#2489). Each read in {@code vocabulary}, the
     * Entity's owner's (#2542): a near miss of an owner's unit is said as one of the catalogue's.
     */
    public static List<String> of(EntityManifest m, Vocabulary vocabulary) {
        List<String> warnings = new ArrayList<>();
        Map<String, String> readingOf = new HashMap<>();   // reading before → its reading
        if (m.sources() != null)
            for (EntityManifest.Source s : m.sources())
                if (s != null) s.previousColumns(m.match()).forEach((reading, before) -> readingOf.put(before, reading));
        m.columns().forEach((column, meta) -> {
            if (meta == null) return;
            EntityManifest.ColumnMeta reading = m.columns().get(readingOf.get(column));
            if (reading != null && Objects.equals(reading.unit(), meta.unit())) return;
            warn(warnings, "columns." + column + ".unit", meta.unit(), vocabulary);
        });
        m.formulas().forEach((name, f) -> warn(warnings, "formulas." + name + ".unit", f.unit(), vocabulary));
        return warnings;
    }

    /** The warnings of a Metric's measures, then of its periods' formulas, in declared order, in its owner's units. */
    public static List<String> of(MetricManifest m, Vocabulary vocabulary) {
        List<String> warnings = new ArrayList<>();
        m.measures().forEach((name, measure) ->
            warn(warnings, "spec.measures." + name + ".unit", measure.unit(), vocabulary));
        if (m.periods() != null) m.periods().entries().forEach((entry, e) -> e.formulas().forEach((name, f) ->
            warn(warnings, "spec.periods." + entry + ".formulas." + name + ".unit", f.unit(), vocabulary)));
        return warnings;
    }

    /**
     * A Metric's lookups, then what the Entity's declared units say of each aggregate (#2476): a measure declared in
     * another unit than its column holds, an aggregate over a unit read per row and pinned by no {@code where} and no
     * {@code by}, a sum of readings on a scale whose zero is not « none ».
     */
    public static List<String> of(MetricManifest m, EntityColumns e) {
        List<String> warnings = new ArrayList<>(of(m, e.vocabulary()));
        for (Read r : reads(m)) aggregate(warnings, "spec.measures." + r.name(), r.aggregate(), r.where(), m.by(), e);
        return warnings;
    }

    /** An aggregate measure, with the where it reads under: the metric's, then a filtered measure's own. */
    private record Read(String name, Measure.Aggregate aggregate, List<ViewFilter> where) {}

    private static List<Read> reads(MetricManifest m) {
        List<Read> reads = new ArrayList<>();
        for (Map.Entry<String, Measure> entry : m.measures().entrySet()) {
            List<ViewFilter> where = new ArrayList<>(m.where());
            Measure plain = entry.getValue();
            if (plain instanceof Measure.Filtered f) {
                where.addAll(f.where());
                plain = f.measure();
            }
            if (plain instanceof Measure.Aggregate a) reads.add(new Read(entry.getKey(), a, where));
        }
        return reads;
    }

    /** A column's declared unit, as an aggregate's expression keeps it: a bare column, or one under a sign or a call. */
    private record Held(String column, UnitRef unit) {}

    private static void aggregate(List<String> warnings, String path, Measure.Aggregate a, List<ViewFilter> where,
                                  List<String> by, EntityColumns e) {
        Map<String, UnitRef> units = pinnedTo(e.units(), where, e.entityVocabulary());   // a pin names the rows' unit
        UnitRef declared = a.unit() == null ? null : UnitRef.of(a.unit(), e.vocabulary());
        Optional<Held> held = held(a.expr(), units);
        // two known units that differ are no warning since #2483: the hub converts (#2507), or the metric waits, invalid
        // ({@link #measureUnits})
        // a near miss or an ambiguous symbol is said by its lookup: one mistake, said once (#2489)
        held.filter(h -> declared != null && !(h.unit() instanceof UnitRef.PerRow) && !h.unit().sameAs(declared)
                && !bothKnown(declared, h.unit()) && !nearMissOf(a.unit(), h.unit(), e.vocabulary()))
            .ifPresent(h -> warnings.add(path + ".unit: the measure declares " + declared.written() + ", and its column "
                + h.column() + " holds " + h.unit().written() + "."));
        Set<String> perRow = new LinkedHashSet<>();
        columns(a.expr(), perRow);
        for (String column : perRow) {
            if (!(units.get(column) instanceof UnitRef.PerRow p) || pinned(p.column(), where, by)) continue;
            warnings.add(path + "." + a.fn() + ": " + column + "'s unit is read from each row (" + p.column()
                + "), and " + verb(a.fn()) + " the numbers whatever their unit. Pin it with where: [" + p.column()
                + "=…], or add " + p.column() + " to by." + converting(column));
        }
        if ("sum".equals(a.fn())) {
            Optional<UnitRef> affine = held.map(Held::unit).filter(UnitWarnings::affine)
                .or(() -> Optional.ofNullable(declared).filter(UnitWarnings::affine));
            affine.ifPresent(u -> warnings.add(path + ".sum: " + u.written() + " has no « none » at its zero: a sum of "
                + "readings means nothing. avg, min and max do."));
        }
    }

    /** #2507: a measure's figure converted from the unit its column holds ({@code from}) into the one it declares. */
    public record Converted(String from, String to, Conversion conversion) {}

    /**
     * What a metric's units say of its aggregates, in one pass: how each measure's figure becomes the unit it declares
     * (#2507), and why the metric waits, invalid ({@code waits}, #2483) — its first measure whose column holds a known
     * unit the hub cannot convert into the known one it declares: another dimension, two currencies, a sum from one zero
     * to another. A figure in one unit is never served under another's label: the metric waits until they agree,
     * applied before its Entity moves to that unit, or invalidated by an Entity that moved.
     */
    public record MeasureUnits(Map<String, Converted> conversions, Optional<String> waits) {}

    /**
     * {@link MeasureUnits} of {@code m} over {@code e}: the aggregate's result converted, its expression computed in the
     * column's unit. A measure converts nothing when the two are one, when either is not known, or when it reads no unit
     * (a count, an expression with arithmetic: its declared unit is believed).
     */
    public static MeasureUnits measureUnits(MetricManifest m, EntityColumns e) {
        Map<String, Converted> conversions = new HashMap<>();
        Optional<String> waits = Optional.empty();
        for (Read r : reads(m)) {
            Optional<Apart> apart = apart(r, e);
            if (apart.isEmpty()) continue;
            Unit held = apart.get().held().unit();
            Unit declared = apart.get().declared().unit();
            Optional<String> refused = UnitCatalogue.refusal(held, declared);
            if (refused.isEmpty()) {
                Conversion c = UnitCatalogue.conversion(held, declared);
                if (!"sum".equals(r.aggregate().fn()) || c.offsetNumerator().signum() == 0) {
                    conversions.put(r.name(), new Converted(held.symbol(), declared.symbol(), c));
                    continue;
                }
                refused = Optional.of(held.symbol() + " and " + declared.symbol()
                    + " do not share their zero: a sum in one is no sum in the other");
            }
            if (waits.isEmpty()) waits = Optional.of("spec.measures." + r.name() + ".unit: the measure declares "
                + apart.get().declared().written() + ", and its column " + apart.get().column() + " holds "
                + apart.get().held().written() + " — " + refused.get() + "; the metric waits, invalid, until they agree");
        }
        return new MeasureUnits(conversions, waits);
    }

    /** A measure's column holding a known unit apart from the known one the measure declares. */
    private record Apart(String column, UnitRef.Known held, UnitRef.Known declared) {}

    private static Optional<Apart> apart(Read r, EntityColumns e) {
        if (r.aggregate().unit() == null) return Optional.empty();
        UnitRef declared = UnitRef.of(r.aggregate().unit(), e.vocabulary());
        Optional<Held> held = held(r.aggregate().expr(), pinnedTo(e.units(), r.where(), e.entityVocabulary()));
        if (held.isPresent() && held.get().unit() instanceof UnitRef.Known h && declared instanceof UnitRef.Known d
            && !h.sameAs(d)) return Optional.of(new Apart(held.get().column(), h, d));
        return Optional.empty();
    }

    /**
     * A Process's conditions in one {@code when} (a band's, or the Process's) at {@code path} (#2476): each side over a
     * unit read per row with no condition holding that unit to one value, whose remedy is that condition — the other
     * side's unit, when it has one; two columns of known, different units. Two sides of one unit say nothing, two read
     * from one column per row included. {@code declared}: the units of the Entity's columns (a table with no Entity
     * declares none) — a column it joins from a metric in its measure's (#2515).
     */
    public static List<String> of(String path, List<String> when, Map<String, UnitRef> declared,
                                  Vocabulary vocabulary) {
        List<ViewFilter> conditions = when.stream().map(ViewFilter::parseProcessCondition).toList();
        Map<String, UnitRef> units = pinnedTo(declared, conditions, vocabulary);
        List<String> warnings = new ArrayList<>();
        for (int i = 0; i < when.size(); i++) {
            ViewFilter f = conditions.get(i);
            if (f.clock() != null) continue;
            String at = path + ": '" + when.get(i) + "' ";
            UnitRef left = units.get(f.column());
            UnitRef right = f.operandColumn() == null ? null : units.get(f.operandColumn());
            if (left != null && right != null && left.sameAs(right)) continue;   // one unit, row by row too
            boolean said = false;
            if (left instanceof UnitRef.PerRow p && !pinned(p.column(), conditions, List.of())) {
                warnings.add(at + unpinned(f, f.column(), p, right));
                said = true;
            }
            if (right instanceof UnitRef.PerRow p && !pinned(p.column(), conditions, List.of())) {
                warnings.add(at + unpinned(f, f.operandColumn(), p, left));
                said = true;
            }
            if (!said && left != null && right != null && !(left instanceof UnitRef.PerRow)
                && !(right instanceof UnitRef.PerRow) && !bothKnown(left, right))   // two known: refused (#2483)
                warnings.add(at + "compares " + f.column() + " (" + left.written() + ") with " + f.operandColumn() + " ("
                    + right.written() + "): the numbers are compared as they are.");
        }
        return warnings;
    }

    /**
     * #2483: the first condition of {@code when} comparing two columns of known, different units — the hub compares
     * their numbers as they are and converts no condition, so the meaning declared is not the one executed. Empty when
     * none; a unit read per row, or one the hub does not know, is a warning
     * ({@link #of(String, List, Map, Vocabulary)}). {@code declared}, as {@link #of(String, List, Map, Vocabulary)}
     * reads it.
     */
    public static Optional<String> refusal(String path, List<String> when, Map<String, UnitRef> declared,
                                           Vocabulary vocabulary) {
        List<ViewFilter> conditions = when.stream().map(ViewFilter::parseProcessCondition).toList();
        Map<String, UnitRef> units = pinnedTo(declared, conditions, vocabulary);
        for (int i = 0; i < when.size(); i++) {
            String raw = when.get(i);
            ViewFilter f = conditions.get(i);
            if (f.clock() != null || f.operandColumn() == null) continue;
            UnitRef left = units.get(f.column());
            UnitRef right = units.get(f.operandColumn());
            if (left != null && right != null && knownApart(left, right))
                return Optional.of(path + ": '" + raw + "' compares " + f.column() + " (" + left.written() + ") with "
                    + f.operandColumn() + " (" + right.written() + "); the hub converts no condition: compare two "
                    + "columns of one unit");
        }
        return Optional.empty();
    }

    /**
     * The unit of each column {@code entity} declares one for, as {@link UnitRef#of} reads it in {@code vocabulary},
     * its reader's owner's (#2541) — its formulas' too: a row reads a formula as a column (#2489). Never a column it
     * joins from a metric: that one holds its measure's, not one the Entity writes for it (#2515,
     * {@link #unitsOf(EntityManifest, Function, Vocabulary)}).
     */
    public static Map<String, UnitRef> unitsOf(EntityManifest entity, Vocabulary vocabulary) {
        Set<String> joined = new HashSet<>();
        entity.metricJoins().forEach(j -> joined.addAll(j.map().values()));
        Map<String, UnitRef> units = new HashMap<>();
        entity.columns().forEach((column, meta) -> {
            if (meta != null && meta.unit() != null && !joined.contains(column))
                units.put(column, UnitRef.of(meta.unit(), vocabulary));
        });
        entity.formulas().forEach((name, f) -> {
            if (f.unit() != null) units.put(name, UnitRef.of(f.unit(), vocabulary));
        });
        return units;
    }

    /**
     * #2515: {@link #unitsOf(EntityManifest, Vocabulary)}, and each column {@code entity} joins from a metric in the
     * unit of the measure it is joined from ({@link #joinedMeasures}); none for a measure without one, or a metric not
     * read. #2541: the measure's unit read in {@code vocabulary}, the Entity's owner's, is read in its writer's: an
     * Entity joins a metric of its own owner only, a shared Entity a shared metric ({@code MetricJoinSql}, #2288), and
     * a metric joined is never deleted under its join ({@code JoinedMetricGuard}) — its name never changes owner.
     */
    public static Map<String, UnitRef> unitsOf(EntityManifest entity,
                                               Function<String, Optional<StoredCitation>> citationOf,
                                               Vocabulary vocabulary) {
        Map<String, UnitRef> units = unitsOf(entity, vocabulary);
        for (JoinedMeasure j : joinedMeasures(entity, citationOf))
            if (j.unit() != null) units.put(j.column(), UnitRef.of(j.unit(), vocabulary));
        return units;
    }

    /**
     * #2515: each unit {@code entity} writes for a column it joins from a metric, other than its measure's by meaning:
     * the column holds the measure's, and none for a measure without one.
     */
    public static List<String> joinedApart(EntityManifest entity,
                                           Function<String, Optional<StoredCitation>> citationOf,
                                           Vocabulary vocabulary) {
        List<String> warnings = new ArrayList<>();
        for (JoinedMeasure j : joinedMeasures(entity, citationOf)) {
            EntityManifest.ColumnMeta meta = entity.columns().get(j.column());
            if (meta == null || meta.unit() == null) continue;
            String at = "columns." + j.column() + ".unit: " + meta.unit() + ", but " + j.column() + " is joined from "
                + "measure " + j.measure() + " of metric " + j.metric();
            if (j.unit() == null)
                warnings.add(at + ", which has no unit: the column holds none — remove the unit");
            else if (!UnitRef.same(meta.unit(), j.unit(), vocabulary))
                warnings.add(at + ", in " + j.unit() + ": the column holds " + j.unit() + " — remove the unit, or write "
                    + j.unit());
        }
        return warnings;
    }

    /** A column an Entity joins from a metric's measure, and that measure's unit as its citation states it; null: none. */
    public record JoinedMeasure(String column, String metric, String measure, String unit) {}

    /**
     * Each column {@code entity} joins from a metric, with the measure it maps, of the definition {@code citationOf}
     * gives — empty: the metric's columns are not read. The one reading of what a joined column holds (#2436, #2515).
     */
    public static List<JoinedMeasure> joinedMeasures(EntityManifest entity,
                                                     Function<String, Optional<StoredCitation>> citationOf) {
        List<JoinedMeasure> joined = new ArrayList<>();
        for (EntityManifest.MetricJoin j : entity.metricJoins())
            citationOf.apply(j.metric()).ifPresent(citation -> {
                for (CitedMeasure c : citation.cited(j.map().keySet()))
                    joined.add(new JoinedMeasure(j.map().get(c.column()), j.metric(), c.column(),
                        Text.present(c.unit()) ? c.unit() : null));
            });
        return joined;
    }

    /** The unit each measure of {@code metric} declares, as {@link UnitRef#of} reads it: a column of its row (#2508). */
    public static Map<String, UnitRef> unitsOf(MetricManifest metric, Vocabulary vocabulary) {
        Map<String, UnitRef> units = new HashMap<>();
        metric.measures().forEach((name, measure) -> {
            if (measure.unit() != null) units.put(name, UnitRef.of(measure.unit(), vocabulary));
        });
        return units;
    }

    /**
     * Whether a unit {@code was} declared, {@code now} declares otherwise, by meaning: dropped, or another one. None given
     * where there was none moves no number (#2484, #2485).
     */
    public static boolean moved(UnitRef was, UnitRef now) {
        return was != null && (now == null || !was.sameAs(now));
    }

    /** Whether a unit of {@code was}, a definition's, moved in {@code now}: an apply moving none judges nothing. */
    public static boolean anyMoved(Map<String, UnitRef> was, Map<String, UnitRef> now) {
        return was.entrySet().stream().anyMatch(e -> moved(e.getValue(), now.get(e.getKey())));
    }

    /** Two units the catalogue knows: their difference is a fact, not a name the hub cannot read. */
    private static boolean bothKnown(UnitRef a, UnitRef b) {
        return a instanceof UnitRef.Known && b instanceof UnitRef.Known;
    }

    /**
     * #2483: two units the catalogue knows, and different — a meaning the hub would not execute as it reads it: a
     * Process's condition and a Vital's threshold are refused, as the hub converts neither; a measure is converted, or
     * waits (#2507). The one test of a metric, a Process and a Vital.
     */
    public static boolean knownApart(UnitRef a, UnitRef b) {
        return bothKnown(a, b) && !a.sameAs(b);
    }

    /**
     * A Vital's {@code spec.unit}, looked up as any unit, then read against the unit of the measure it reads (#2476): its
     * thresholds are compared with the measure's number, whatever either says. Two known units that differ are no
     * warning: the vital does not fit ({@code VitalFit}, #2483). {@code spec.unit} is read in {@code vocabulary}, the
     * vital's owner's; the measure's in {@code measures}, its metric's owner's (#2541).
     */
    public static List<String> of(VitalManifest vital, MetricManifest metric, Vocabulary vocabulary,
                                  Vocabulary measures) {
        List<String> warnings = new ArrayList<>();
        if (vital.unit() == null) return warnings;
        warn(warnings, "spec.unit", vital.unit(), vocabulary);
        Measure measure = metric.measures().get(vital.measure());
        UnitRef reads = UnitRef.of(vital.unit(), vocabulary);
        UnitRef held = measure == null || measure.unit() == null ? null : UnitRef.of(measure.unit(), measures);
        if (measure != null && !(held != null && reads.sameAs(held)) && !nearMissOf(vital.unit(), held, vocabulary)
            && !(held != null && bothKnown(reads, held)))
            warnings.add("spec.unit: the vital reads " + vital.unit() + ", and the measure holds "
                + (held == null ? "no unit" : held.written())
                + ". The thresholds are compared with the measure's number.");
        return warnings;
    }

    /** An order compares numbers, {@code =} and {@code ~} the text; the remedy names the other side's unit, if any. */
    private static String unpinned(ViewFilter f, String column, UnitRef.PerRow p, UnitRef other) {
        String value = other == null || other instanceof UnitRef.PerRow ? "…" : other.written();
        return (f.ordering() ? "compares " + column + " as a number" : "reads " + column + " as written")
            + ", whatever its unit, read from each row (" + p.column() + "). Add the condition " + p.column() + "="
            + value + "." + converting(column);
    }

    /** #2480: the remedy the Entity now offers, beside the pin: one unit for the column, each source's own. */
    private static String converting(String column) {
        return " Or let the Entity convert it: one unit in columns." + column + ".unit, each source's in its units.";
    }

    private static Optional<Held> held(MetricExpr expr, Map<String, UnitRef> units) {
        return switch (expr) {
            case MetricExpr.Column c -> Optional.ofNullable(units.get(c.name())).map(u -> new Held(c.name(), u));
            case MetricExpr.Neg n -> held(n.e(), units);
            case MetricExpr.Call c when c.fn().equals("abs") || c.fn().equals("round") -> held(c.args().getFirst(), units);
            case MetricExpr.Call c when Set.of("coalesce", "least", "greatest").contains(c.fn()) -> {
                List<Optional<Held>> args = c.args().stream().filter(x -> !(x instanceof MetricExpr.Literal))
                    .map(x -> held(x, units)).toList();
                boolean one = !args.isEmpty() && args.stream().allMatch(h -> h.isPresent()
                    && h.get().unit().sameAs(args.getFirst().get().unit()));
                yield one ? args.getFirst() : Optional.empty();
            }
            default -> Optional.empty();
        };
    }

    private static void columns(MetricExpr expr, Set<String> into) {
        switch (expr) {
            case MetricExpr.Column c -> into.add(c.name());
            case MetricExpr.Neg n -> columns(n.e(), into);
            case MetricExpr.Binary b -> {
                columns(b.l(), into);
                columns(b.r(), into);
            }
            case MetricExpr.Call c -> c.args().forEach(x -> columns(x, into));
            case MetricExpr.Literal l -> { }
            case MetricExpr.MeasureRef r -> { }
        }
    }

    /** One unit per group: a where holding the unit column to one value, or the unit column among the dimensions. */
    private static boolean pinned(String unitColumn, List<ViewFilter> where, List<String> by) {
        return by.contains(unitColumn) || pin(unitColumn, where).isPresent();
    }

    /**
     * The one value the conditions of {@code where} hold {@code unitColumn} to ({@code u=g}); none when none does — nor
     * when two disagree (#2489 review: a Process's bands each pin their own; their union pins nothing).
     */
    private static Optional<String> pin(String unitColumn, List<ViewFilter> where) {
        List<String> values = where.stream().filter(f -> f.column().equals(unitColumn) && "=".equals(f.op())
            && f.operandColumn() == null && f.clock() == null).map(ViewFilter::value).distinct().toList();
        return values.size() == 1 ? Optional.of(values.getFirst()) : Optional.empty();
    }

    /**
     * #2489: {@code units}, each read per row that {@code where} holds to one unit the hub knows read as that unit — the
     * figures are in it, so the rules of two units judge it as any other. A value it does not know (an ERP's
     * {@code KG}, a code) pins and says nothing, as it did.
     */
    public static Map<String, UnitRef> pinnedTo(Map<String, UnitRef> units, List<ViewFilter> where,
                                                Vocabulary vocabulary) {
        Map<String, UnitRef> pinned = null;   // copied only when a pin is found
        for (Map.Entry<String, UnitRef> e : units.entrySet()) {
            if (!(e.getValue() instanceof UnitRef.PerRow p)) continue;
            Optional<UnitRef> unit = pin(p.column(), where).map(v -> UnitRef.of(v, vocabulary))
                .filter(u -> u instanceof UnitRef.Known);
            if (unit.isEmpty()) continue;
            if (pinned == null) pinned = new HashMap<>(units);
            pinned.put(e.getKey(), unit.get());
        }
        return pinned == null ? units : pinned;
    }

    private static String verb(String fn) {
        return switch (fn) {
            case "sum" -> "a sum adds";
            case "avg" -> "an avg averages";
            default -> "a " + fn + " compares";
        };
    }

    private static boolean affine(UnitRef u) {
        return u instanceof UnitRef.Known k && k.unit().scale() == Scale.AFFINE;
    }

    private static void warn(List<String> warnings, String path, String unit, Vocabulary vocabulary) {
        // a unit read per row names a column, not a unit: nothing to look up (#2476)
        if (unit == null || UnitRef.of(unit) instanceof UnitRef.PerRow) return;
        said(unit, vocabulary).ifPresent(w -> warnings.add(path + ": " + w));
    }

    /**
     * A near miss of {@code held} ({@code Kg} beside {@code kg}): one mistake, which its lookup says — never said again
     * as two units apart (#2489). A near miss of another unit is a second mistake, said. {@code unit} read in
     * {@code vocabulary}, its writer's.
     */
    private static boolean nearMissOf(String unit, UnitRef held, Vocabulary vocabulary) {
        return held != null && vocabulary.lookup(unit) instanceof Lookup.NearMiss n
            && n.suggestions().stream().anyMatch(s -> UnitRef.of(s, vocabulary).sameAs(held));
    }

    /**
     * The near miss's question: {@code did you mean "kg"?}, each suggestion quoted or not; {@code unit} holding a space
     * that does not show as one says so, as the two look the same (#2490).
     */
    public static String didYouMean(String unit, Lookup.NearMiss n, boolean quoted) {
        return "did you mean " + String.join(" or ", n.suggestions().stream().map(s -> quoted ? "\"" + s + "\"" : s)
            .toList()) + (UnitCatalogue.oddlySpaced(unit) ? " (mind the spaces)" : "") + "?";
    }

    /**
     * Why the hub does not convert {@code from} into {@code to}, said of {@code looked}, the one of the two it does not
     * know: it reads several ways, it is a near miss of a unit it knows, or neither (#2480, #2508). {@code looked} as
     * {@code vocabulary}, its writer's, reads it (#2542).
     */
    public static String unknown(UnitRef looked, UnitRef from, UnitRef to, Vocabulary vocabulary) {
        return switch (vocabulary.lookup(looked.written())) {
            case Lookup.Ambiguous a -> looked.written() + " reads several ways (" + a.reads() + "): write one of them";
            case Lookup.NearMiss n -> looked.written() + " is not a unit the hub knows; "
                + didYouMean(looked.written(), n, false);
            default -> "the hub does not convert " + from.written() + " into " + to.written();
        };
    }

    private static Optional<String> said(String unit, Vocabulary vocabulary) {
        return switch (vocabulary.lookup(unit)) {
            case Lookup.NearMiss n -> Optional.of("unit \"" + unit + "\" is not one the hub knows; "
                + didYouMean(unit, n, true) + " It is compared as written and will never be converted.");
            case Lookup.Ambiguous a -> Optional.of("unit \"" + unit + "\" reads several ways (" + a.reads() + "); "
                + "it is compared as written and will never be converted.");
            case Lookup.Known k -> Optional.empty();
            case Lookup.Unknown u -> Optional.empty();
        };
    }
}
