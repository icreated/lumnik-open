package io.lumnik.common.unit;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The units one owner reads (#2526, #2539): the catalogue, and beside it the units the owner defines in its kind: Units
 * ({@code tonneau: { is: 900 L }}). An apply refuses a new name the catalogue reads ({@link #catalogueRefusal}), so the
 * owner's names and the catalogue's are apart. One the catalogue came to read after it was applied keeps the owner's
 * meaning (#2540, Sergey): the owner's units are asked first, and nothing moves under the data it holds. An owner's
 * unit is an ordinary {@link Unit} — linear on a catalogue unit, of its dimension — so every operation from one unit to
 * another ({@link UnitCatalogue#conversion}, {@link UnitCatalogue#refusal}) holds for it unchanged.
 */
public final class Vocabulary {

    /** The catalogue alone: what an owner without units reads, and a manifest every tenant shares. */
    public static final Vocabulary CATALOGUE = new Vocabulary(List.of());

    /** A letter first, then letters, digits and {@code . _ / -}: no space, no brace, at most 32. */
    private static final Pattern NAME = Pattern.compile("\\p{L}[\\p{L}\\p{N}._/-]{0,31}");

    private final List<Unit> units;
    private final Map<String, Unit> byName = new LinkedHashMap<>();
    /** Each name folded as the catalogue folds its own — case and spaces set aside (#2542): its near misses. */
    private final Map<String, Set<Unit>> folded = new HashMap<>();

    /** {@code units}, each by its symbol and its aliases; a name given twice is refused. */
    public Vocabulary(List<Unit> units) {
        this.units = List.copyOf(units);
        for (Unit u : this.units) {
            for (String name : names(u)) {
                if (byName.putIfAbsent(name, u) != null)
                    throw new IllegalArgumentException("a name given twice: each names one unit");
                folded.computeIfAbsent(UnitCatalogue.fold(name), f -> new LinkedHashSet<>()).add(u);
            }
        }
    }

    /** The owner's units, in the order defined. */
    public List<Unit> units() {
        return units;
    }

    /**
     * What {@code text} reads as: the owner's unit, else the catalogue's, else — but for its case or its spaces — a
     * near miss of the owner's (#2542), as the catalogue's are of its own; else what the catalogue makes of it. An
     * apply refuses an owner's name the catalogue reads even as a near miss, so the two near misses never meet.
     */
    public Lookup lookup(String text) {
        Unit own = byName.get(text);
        if (own != null) return new Lookup.Known(own);
        Lookup catalogue = UnitCatalogue.lookup(text);
        if (catalogue instanceof Lookup.Known || folded.isEmpty()) return catalogue;
        Set<Unit> near = folded.getOrDefault(UnitCatalogue.fold(text), Set.of());
        return near.isEmpty() ? catalogue : new Lookup.NearMiss(near.stream().map(Unit::symbol).toList());
    }

    /** Whether {@code name} names one of the owner's units. */
    public boolean defines(String name) {
        return byName.containsKey(name);
    }

    /** Why {@code name} cannot be written as an owner's unit, in words; empty when it can. The words never quote it. */
    public static Optional<String> nameRefusal(String name) {
        return name != null && NAME.matcher(name).matches() ? Optional.empty()
            : Optional.of("a name is a letter, then letters, digits and . _ / -, at most 32");
    }

    /** Why the catalogue keeps {@code name} for itself, in words — it reads it in some way; empty when it does not. */
    public static Optional<String> catalogueRefusal(String name) {
        return switch (UnitCatalogue.lookup(name)) {
            case Lookup.Known k -> Optional.of("a name of the catalogue's " + k.unit().symbol()
                + ": a tenant unit never takes it");
            case Lookup.Ambiguous a -> Optional.of("a name that reads several ways (" + a.reads()
                + "): a tenant unit never takes it");
            case Lookup.NearMiss n -> Optional.of("a name that reads like " + String.join(" or ", n.suggestions())
                + ": a tenant unit never takes it");
            case Lookup.Unknown u -> Optional.empty();
        };
    }

    /**
     * {@code factor} of {@code base}, named {@code symbol} and {@code aliases}: of the base's dimension, its zero none of
     * it. Refused, in words: a base with a shifted zero, a currency, a factor that is not above zero.
     */
    public static Unit define(String symbol, List<String> aliases, BigDecimal factor, Unit base) {
        if (base.scale() != Scale.RATIO)
            throw new IllegalArgumentException(base.symbol() + " has a shifted zero: a unit is defined on one whose zero "
                + "means none of it");
        if (base.dimension() == Dimension.CURRENCY)
            throw new IllegalArgumentException(base.symbol() + " is a currency: converting one needs a dated rate");
        if (factor.signum() <= 0) throw new IllegalArgumentException("a unit is a factor above zero of its base");
        Conversion b = base.toBase();
        // written zeros dropped, so one quantity written two ways (900 L, 0.9 m3) is one record
        return new Unit(symbol, base.dimension(), Scale.RATIO, new Conversion(factor.multiply(b.numerator())
            .stripTrailingZeros(), b.offsetNumerator(), b.denominator()), aliases);
    }

    /**
     * Append only: the first name {@code before} reads that this vocabulary reads as another quantity, or not at all;
     * empty when it keeps every one. A new name is free.
     */
    public Optional<String> drops(Vocabulary before) {
        for (Unit was : before.units) {
            for (String name : names(was)) {
                Unit now = byName.get(name);
                if (now == null || !sameQuantity(was, now)) return Optional.of(name);
            }
        }
        return Optional.empty();
    }

    private static boolean sameQuantity(Unit a, Unit b) {
        if (a.dimension() != b.dimension()) return false;
        Conversion c = a.toBase().to(b.toBase());
        return c.offsetNumerator().signum() == 0 && c.numerator().compareTo(c.denominator()) == 0;
    }

    private static List<String> names(Unit u) {
        List<String> names = new ArrayList<>(List.of(u.symbol()));
        names.addAll(u.aliases());
        return names;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Vocabulary v && v.units.equals(units);
    }

    @Override
    public int hashCode() {
        return units.hashCode();
    }
}
