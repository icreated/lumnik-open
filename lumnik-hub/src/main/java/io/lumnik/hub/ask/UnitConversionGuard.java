package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import io.lumnik.hub.metric.MetricExpr;
import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * #2509, the epic's « the LLM never converts »: a figure that carries a unit the card shows — an Entity's column, a
 * metric's measure, a formula's figure, or a sum, an average, a min or a max of one — multiplied or divided by a factor
 * between that unit and another of its dimension (kg by 1000, by 2.2046 or 0.4536 to pounds, °F by 5/9) is a
 * conversion the model wrote and no catalogue checked: refused before it runs, naming the column and its unit. So is
 * one of slope 1 (#2513 review): a temperature plus or minus one of the catalogue's offsets, before or after its slope
 * — °C to K is {@code + 273.15}, °F to K {@code + 459.67} then {@code × 5/9}. The prompt's rule asks for it; measured on
 * qwen2.5-coder:7b, the model still wrote {@code AVG("weight") * 1000} — this guard is what holds.
 *
 * <p>It reads the SQL's arithmetic as {@link DeclaredFormulaGuard} does ({@link DeclaredFormulaGuard#expressions}):
 * brackets, casts and {@code round} set aside. Each product and quotient is read whole, as a chain: the numbers it
 * multiplies or divides by — each, and their product: {@code * 5 / 9} is 5/9 — and the units its other terms carry,
 * each with its power. A unit that cancels out ({@code sum(a) * 100 / sum(b)}, both in m) leaves a ratio: no unit, no
 * conversion. A count carries none.
 *
 * <p><b>Coarse, on purpose</b>: a number within 0.5 % of a factor counts — the model rounds 0.45359237 to 0.4536 — and
 * a legitimate number that happens to equal a factor is refused too: the accepted cost. A column read by its name alone,
 * where its tables read it apart, never cancels (#2547 review).
 */
final class UnitConversionGuard {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.005");

    /** What keeps its argument's value, so its unit: a count, a length, a rank does not. */
    private static final Set<String> CARRYING =
        Set.of("sum", "avg", "min", "max", "abs", "greatest", "least", "coalesce", "ceil", "floor");

    /** Every column read as no Entity's: the guard asks which column an operand names, never whose row it is. */
    private static final DeclaredFormulaGuard.Scope ANY_ROW =
        new DeclaredFormulaGuard.Scope(Set.of(), Set.of(), Set.of(), Set.of(), at -> null);

    /**
     * Each unit's scales to the catalogue's others of its dimension: constants, one entry per unit asked — a tenant's
     * own among them, compared by what it is. Its scales to a tenant's own units are never kept: they are the asker's.
     */
    private static final Map<Unit, Scales> SCALES = new ConcurrentHashMap<>();

    /**
     * How {@code y = a·x + b} turns a unit into each other of its dimension: its factors {@code a} and their inverses,
     * and its offsets — {@code b} after the slope, {@code b/a} before it — none for a linear unit.
     */
    private record Scales(List<BigDecimal> factors, List<BigDecimal> offsets) {}

    private UnitConversionGuard() {}

    /** A column the query converts, and the unit its card shows. */
    record Refusal(String column, String unit) {
        String message(String lang) {
            return AskSentences.unitConverted(lang, column, unit);
        }
    }

    /**
     * The units of the card tables the query reads, each table's read in its source owner's (#2547 review):
     * {@code asker}'s, the asking tenant's, but for the {@code shared} views, of a source every tenant shares, which read
     * the catalogue only. A unit's factors go to the catalogue's units of its dimension and to the asker's own: a column
     * in its tonneaux scaled by 900, or one in L divided by 900, is a conversion too.
     */
    static Optional<Refusal> check(List<Token> t, SchemaCard card, Vocabulary asker, Set<String> shared) {
        Set<String> reads = LeakGuard.declaredReads(t, card);
        List<Read> read = new ArrayList<>();
        Map<Unit, Scales> scaled = new HashMap<>();
        for (SchemaCard.Table table : card.tables()) {
            if (!reads.contains(LeakGuard.withSchema(table.name()))) continue;
            Vocabulary written = shared.contains(table.name()) ? Vocabulary.CATALOGUE : asker;
            Set<String> columns = new HashSet<>();
            Map<String, Unit> units = new HashMap<>();
            for (SchemaCard.Column c : table.columns()) {
                columns.add(c.name());
                if (Text.present(c.unit()) && UnitRef.of(c.unit(), written) instanceof UnitRef.Known k) {
                    units.put(c.name(), k.unit());
                    scaled.computeIfAbsent(k.unit(), u -> scales(u, asker));
                }
            }
            read.add(new Read(TotalForRowsGuard.qualifiers(t, table), columns, units));
        }
        if (scaled.isEmpty()) return Optional.empty();
        CardUnits units = new CardUnits(read, scaled);
        return DeclaredFormulaGuard.expressions(t, ANY_ROW).stream().map(e -> converted(e, units))
            .flatMap(Optional::stream).findFirst();
    }

    /** A card table the query reads: the names it qualifies it by, its columns, and the unit each shows. */
    private record Read(Set<String> qualifiers, Set<String> columns, Map<String, Unit> units) {}

    /** The card tables the query reads, and each unit's scales to the others of its dimension. */
    private record CardUnits(List<Read> reads, Map<Unit, Scales> scales) {

        /**
         * The units an operand naming {@code column} reads (#2547 review): the table its {@code qualifier} names; else,
         * bare or qualified by no table of the card (a CTE's, a derived table's), every table read that holds the name.
         * Loose when those read it apart — a shared word and the tenant's unit of that name, kg and g: no one unit.
         */
        Map<Unit, Carried> of(String qualifier, String column) {
            List<Read> named = qualifier == null ? List.of()
                : reads.stream().filter(r -> r.qualifiers().contains(qualifier)).toList();
            Set<Optional<Unit>> readings = new HashSet<>();
            for (Read r : named.isEmpty() ? reads : named)
                if (r.columns().contains(column)) readings.add(Optional.ofNullable(r.units().get(column)));
            Map<Unit, Carried> out = new HashMap<>();
            readings.forEach(u -> u.ifPresent(unit -> out.put(unit, new Carried(column, readings.size() > 1))));
            return out;
        }
    }

    /** What a unit an operand carries comes with: a column that gives it, and whether it is loose, never cancelling. */
    private record Carried(String column, boolean loose) {}

    /** The first conversion inside {@code e}: a product or a quotient read whole, then what its terms hold. */
    private static Optional<Refusal> converted(MetricExpr e, CardUnits units) {
        return switch (e) {
            case Binary b when b.op() == '*' || b.op() == '/' -> {
                Chain chain = new Chain(units);
                chain.add(e, false);
                yield chain.refusal().or(() -> chain.terms.stream().map(term -> converted(term, units))
                    .flatMap(Optional::stream).findFirst());
            }
            case Binary b -> shifted(b.l(), b.r(), units).or(() -> shifted(b.r(), b.l(), units))
                .or(() -> converted(b.l(), units)).or(() -> converted(b.r(), units));
            case Call c -> c.args().stream().map(a -> converted(a, units)).flatMap(Optional::stream).findFirst();
            case Neg n -> converted(n.e(), units);
            default -> Optional.empty();
        };
    }

    /**
     * A product and quotient read whole: its numbers, their product, and each unit its terms carry with its power — a
     * loose one apart, cancelling nothing.
     */
    private static final class Chain {
        private final CardUnits units;
        private final List<BigDecimal> numbers = new ArrayList<>();
        private BigDecimal product = BigDecimal.ONE;
        private final Map<Unit, Integer> powers = new HashMap<>();
        private final Set<Unit> loose = new HashSet<>();
        private final Map<Unit, String> columns = new LinkedHashMap<>();   // in the order the chain meets them
        private final List<MetricExpr> terms = new ArrayList<>();

        Chain(CardUnits units) {
            this.units = units;
        }

        void add(MetricExpr e, boolean divisor) {
            switch (e) {
                case Binary b when b.op() == '*' -> {
                    add(b.l(), divisor);
                    add(b.r(), divisor);
                }
                case Binary b when b.op() == '/' -> {
                    add(b.l(), divisor);
                    add(b.r(), !divisor);
                }
                case Neg n -> add(n.e(), divisor);
                case Literal l -> {
                    BigDecimal v = l.value().abs();
                    numbers.add(v);
                    if (v.signum() != 0)
                        product = divisor ? product.divide(v, MathContext.DECIMAL64) : product.multiply(v);
                }
                default -> {
                    terms.add(e);
                    carried(e, units).forEach((unit, carried) -> {
                        if (carried.loose()) loose.add(unit);
                        else powers.merge(unit, divisor ? -1 : 1, Integer::sum);
                        columns.putIfAbsent(unit, carried.column());
                    });
                }
            }
        }

        /** A unit left with a power of one, or loose, and a number of the chain, or their product, one of its factors. */
        Optional<Refusal> refusal() {
            for (Unit unit : lone()) {
                Scales scales = units.scales().get(unit);
                if (factor(product, scales) || numbers.stream().anyMatch(n -> factor(n, scales)))
                    return Optional.of(new Refusal(columns.get(unit), unit.symbol()));
            }
            return Optional.empty();
        }

        /** The units the chain still carries, as it meets them: each left with a power of one, and each loose one. */
        private List<Unit> lone() {
            return columns.keySet().stream()
                .filter(unit -> loose.contains(unit) || Math.abs(powers.getOrDefault(unit, 0)) == 1).toList();
        }
    }

    /** {@code operand}, carrying a unit, plus or minus {@code by}, a number near one of that unit's offsets. */
    private static Optional<Refusal> shifted(MetricExpr operand, MetricExpr by, CardUnits units) {
        if (!(by instanceof Literal l)) return Optional.empty();
        BigDecimal value = l.value().abs();
        return carried(operand, units).entrySet().stream()
            .filter(u -> units.scales().get(u.getKey()).offsets().stream().anyMatch(o -> near(value, o)))
            .findFirst().map(u -> new Refusal(u.getValue().column(), u.getKey().symbol()));
    }

    /** The units {@code e} carries, each with a column that gives it: a ratio of one unit carries none, a count none. */
    private static Map<Unit, Carried> carried(MetricExpr e, CardUnits units) {
        Map<Unit, Carried> out = new HashMap<>();
        switch (e) {
            case MeasureRef r -> {
                String name = r.name().replaceFirst("^\\?", "");   // the reader's ?qualifier.column, or ?column
                int dot = name.lastIndexOf('.');
                out.putAll(units.of(dot < 0 ? null : name.substring(0, dot), name.substring(dot + 1)));
            }
            case Call c when CARRYING.contains(c.fn().toLowerCase(Locale.ROOT)) ->
                c.args().forEach(a -> carried(a, units).forEach(out::putIfAbsent));
            case Neg n -> out.putAll(carried(n.e(), units));
            case Binary b when b.op() == '+' || b.op() == '-' -> {
                out.putAll(carried(b.l(), units));
                carried(b.r(), units).forEach(out::putIfAbsent);
            }
            case Binary b -> {
                Chain chain = new Chain(units);
                chain.add(b, false);
                chain.powers.forEach((unit, power) -> {
                    if (power == 1) out.put(unit, new Carried(chain.columns.get(unit), false));
                });
                chain.loose.forEach(unit -> out.putIfAbsent(unit, new Carried(chain.columns.get(unit), true)));
            }
            default -> { }
        }
        return out;
    }

    /** Whether {@code value} is within {@link #TOLERANCE} of one of a unit's factors, its {@code scales}. */
    private static boolean factor(BigDecimal value, Scales scales) {
        return value.compareTo(BigDecimal.ONE) != 0 && scales.factors().stream().anyMatch(f -> near(value, f));
    }

    private static boolean near(BigDecimal value, BigDecimal scale) {
        return value.subtract(scale).abs().compareTo(scale.multiply(TOLERANCE)) <= 0;
    }

    /** {@code unit}'s scales to the catalogue's units of its dimension, and to {@code vocabulary}'s own (#2542). */
    private static Scales scales(Unit unit, Vocabulary vocabulary) {
        Scales catalogue = SCALES.computeIfAbsent(unit, u -> scales(u, UnitCatalogue.all()));
        if (vocabulary.units().isEmpty()) return catalogue;
        Scales own = scales(unit, vocabulary.units());
        List<BigDecimal> factors = new ArrayList<>(catalogue.factors());
        factors.addAll(own.factors());
        List<BigDecimal> offsets = new ArrayList<>(catalogue.offsets());
        offsets.addAll(own.offsets());
        return new Scales(List.copyOf(factors), List.copyOf(offsets));
    }

    private static Scales scales(Unit u, List<Unit> others) {
        List<BigDecimal> factors = new ArrayList<>();
        List<BigDecimal> offsets = new ArrayList<>();
        for (Unit other : others) {
            if (!UnitCatalogue.converts(u, other)) continue;
            Conversion c = UnitCatalogue.conversion(u, other);
            BigDecimal slope = c.numerator().divide(c.denominator(), MathContext.DECIMAL64).abs();
            if (slope.compareTo(BigDecimal.ONE) != 0) {
                factors.add(slope);
                factors.add(BigDecimal.ONE.divide(slope, MathContext.DECIMAL64));
            }
            BigDecimal offset = c.offsetNumerator().divide(c.denominator(), MathContext.DECIMAL64).abs();
            if (offset.signum() != 0) {
                offsets.add(offset);
                offsets.add(offset.divide(slope, MathContext.DECIMAL64));
            }
        }
        return new Scales(List.copyOf(factors), List.copyOf(offsets));
    }
}
