package io.lumnik.common.unit;

import io.lumnik.common.unit.Lookup.Ambiguous;
import io.lumnik.common.unit.Lookup.Known;
import io.lumnik.common.unit.Lookup.NearMiss;
import io.lumnik.common.unit.Lookup.Unknown;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Currency;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static io.lumnik.common.unit.Dimension.AREA;
import static io.lumnik.common.unit.Dimension.CONCENTRATION;
import static io.lumnik.common.unit.Dimension.COUNT;
import static io.lumnik.common.unit.Dimension.CURRENCY;
import static io.lumnik.common.unit.Dimension.DATA;
import static io.lumnik.common.unit.Dimension.DURATION;
import static io.lumnik.common.unit.Dimension.ENERGY;
import static io.lumnik.common.unit.Dimension.FLOW;
import static io.lumnik.common.unit.Dimension.LENGTH;
import static io.lumnik.common.unit.Dimension.MASS;
import static io.lumnik.common.unit.Dimension.POWER;
import static io.lumnik.common.unit.Dimension.PRESSURE;
import static io.lumnik.common.unit.Dimension.RATIO;
import static io.lumnik.common.unit.Dimension.SPEED;
import static io.lumnik.common.unit.Dimension.TEMPERATURE;
import static io.lumnik.common.unit.Dimension.VOLUME;

/**
 * The units the hub knows (#2474), as code: typed by the compiler, validated exhaustively by {@code UnitCatalogueTest}
 * (every name unique, one base per dimension, the scale agreeing with the offset, the reference values right).
 * Factors are the legal definitions, exact — the 1959 international yard and pound, NIST's. Currencies are the JDK's
 * ISO 4217 codes. Names are case-sensitive ({@code mm} is not {@code Mm}): case is set aside only to suggest a unit,
 * never to find one, and never where it tells an SI prefix from another; a symbol that reads several ways does in any
 * case. Month and year are absent on purpose: their length depends on the calendar.
 */
public final class UnitCatalogue {

    private UnitCatalogue() {}

    private static final List<Unit> UNITS = new ArrayList<>();
    private static final Map<String, Unit> BY_NAME = new HashMap<>();
    private static final Map<Dimension, Unit> BASES = new EnumMap<>(Dimension.class);
    /** Each physical unit's names, folded, to suggest it; currencies are left out — {@code cup} is not the Cuban peso. */
    private static final Map<String, Set<Unit>> FOLDED = new HashMap<>();
    private static final Map<String, String> AMBIGUOUS = new LinkedHashMap<>();
    /**
     * Each fold that reads several ways (#2490): an ambiguous symbol's ({@code Gal}, {@code Kb}), and one an SI prefix
     * could give a symbol of another prefix ({@code mw}: MW or mW) — built once the catalogue is.
     */
    private static final Map<String, String> AMBIGUOUS_FOLDED = new HashMap<>();
    /** The SI prefixes and their factors, in descending order: case is all that tells milli from mega. */
    private static final Map<String, BigDecimal> SI_PREFIXES = siPrefixes();

    private static final Pattern SPACES = Pattern.compile("[\\s   ]+");
    /** A unit read per row (#2411), {@link UnitRef.PerRow}: one column in braces, no space, no brace inside. */
    static final Pattern PER_ROW = Pattern.compile("\\{([^{}\\s]+)}");

    static {
        base("m", LENGTH);
        unit("mm", LENGTH, factor("0.001"));
        unit("cm", LENGTH, factor("0.01"));
        unit("km", LENGTH, factor("1000"));
        unit("µm", LENGTH, factor("0.000001"), "um", "μm");
        unit("in", LENGTH, factor("0.0254"));
        unit("ft", LENGTH, factor("0.3048"));
        unit("yd", LENGTH, factor("0.9144"));
        unit("mi", LENGTH, factor("1609.344"));
        unit("nmi", LENGTH, factor("1852"));

        base("kg", MASS);
        unit("g", MASS, factor("0.001"));
        unit("mg", MASS, factor("0.000001"));
        unit("µg", MASS, factor("0.000000001"), "ug", "μg");
        unit("t", MASS, factor("1000"), "tonne");
        unit("lb", MASS, factor("0.45359237"), "lbs");
        unit("oz av", MASS, factor("0.028349523125"));
        unit("short ton", MASS, factor("907.18474"));
        unit("long ton", MASS, factor("1016.0469088"));

        base("K", TEMPERATURE);
        unit("°C", TEMPERATURE, Scale.AFFINE, affine("1", "273.15", "1"), "degC", "℃", "ºC");
        unit("°F", TEMPERATURE, Scale.AFFINE, affine("5", "2298.35", "9"), "degF", "℉", "ºF");   // K = (°F + 459.67) × 5/9

        base("m³", VOLUME, "m3");
        unit("L", VOLUME, factor("0.001"), "l");
        unit("mL", VOLUME, factor("0.000001"), "ml");
        unit("cL", VOLUME, factor("0.00001"), "cl");
        unit("hL", VOLUME, factor("0.1"), "hl");
        unit("US gal", VOLUME, factor("0.003785411784"));
        unit("UK gal", VOLUME, factor("0.00454609"));
        unit("US fl oz", VOLUME, factor("0.0000295735295625"));       // a US gallon / 128

        base("m²", AREA, "m2");
        unit("km²", AREA, factor("1000000"), "km2");
        unit("ha", AREA, factor("10000"));
        unit("ft²", AREA, factor("0.09290304"), "ft2");
        unit("acre", AREA, factor("4046.8564224"));

        base("Pa", PRESSURE);
        unit("hPa", PRESSURE, factor("100"));
        unit("kPa", PRESSURE, factor("1000"));
        unit("MPa", PRESSURE, factor("1000000"));
        unit("bar", PRESSURE, factor("100000"));
        unit("mbar", PRESSURE, factor("100"));
        unit("psi", PRESSURE, fraction("4.4482216152605", "0.00064516"));   // a pound-force over a square inch
        unit("atm", PRESSURE, factor("101325"));

        base("s", DURATION);
        unit("ms", DURATION, factor("0.001"));
        unit("min", DURATION, factor("60"));
        unit("h", DURATION, factor("3600"));
        unit("d", DURATION, factor("86400"), "day", "days", "j", "jour", "jours");
        unit("wk", DURATION, factor("604800"), "week", "weeks", "semaine", "semaines");

        base("m³/s", FLOW, "m3/s");
        unit("m³/h", FLOW, fraction("1", "3600"), "m3/h");
        unit("L/s", FLOW, factor("0.001"));
        unit("L/min", FLOW, fraction("0.001", "60"));
        unit("L/h", FLOW, fraction("0.001", "3600"));

        base("kg/m³", CONCENTRATION, "kg/m3");
        unit("g/L", CONCENTRATION, factor("1"));
        unit("mg/L", CONCENTRATION, factor("0.001"), "mg/l");
        unit("µg/m³", CONCENTRATION, factor("0.000000001"), "ug/m3", "μg/m³");

        base("m/s", SPEED);
        unit("km/h", SPEED, fraction("1000", "3600"));
        unit("mph", SPEED, fraction("1609.344", "3600"));
        unit("kn", SPEED, fraction("1852", "3600"));

        base("J", ENERGY);
        unit("cal", ENERGY, factor("4.184"));   // #2490: the thermochemical calorie; Cal (a food one) reads two ways
        unit("kcal", ENERGY, factor("4184"));
        unit("kJ", ENERGY, factor("1000"));
        unit("MJ", ENERGY, factor("1000000"));
        unit("Wh", ENERGY, factor("3600"));
        unit("kWh", ENERGY, factor("3600000"));
        unit("MWh", ENERGY, factor("3600000000"));

        base("W", POWER);
        unit("kW", POWER, factor("1000"));
        unit("MW", POWER, factor("1000000"));

        base("B", DATA);
        unit("kB", DATA, factor("1000"));
        unit("MB", DATA, factor("1000000"));
        unit("GB", DATA, factor("1000000000"));
        unit("TB", DATA, factor("1000000000000"));
        unit("KiB", DATA, factor("1024"));
        unit("MiB", DATA, factor("1048576"));
        unit("GiB", DATA, factor("1073741824"));
        unit("TiB", DATA, factor("1099511627776"));

        base("1", RATIO);
        unit("%", RATIO, factor("0.01"));
        unit("‰", RATIO, factor("0.001"));
        unit("ppm", RATIO, factor("0.000001"));
        unit("ppb", RATIO, factor("0.000000001"));

        base("pcs", COUNT, "u", "pièce", "pièces", "piece", "pieces");

        Currency.getAvailableCurrencies().stream().map(Currency::getCurrencyCode).sorted().forEach(code ->
            add(new Unit(code, CURRENCY, Scale.RATIO, Conversion.IDENTITY, code.equals("EUR") ? List.of("€") : List.of())));

        ambiguous("gal", "US gal or UK gal");
        ambiguous("fl oz", "US fl oz or a UK fluid ounce");
        ambiguous("oz", "oz av (mass) or US fl oz (volume)");
        ambiguous("ton", "t (the metric tonne), a short ton or a long ton");
        ambiguous("qt", "a US or a UK quart");
        ambiguous("pt", "a US or a UK pint");
        ambiguous("bbl", "an oil barrel, a US beer barrel or a UK barrel");
        ambiguous("Cal", "a food kilocalorie or a calorie");
        ambiguous("mb", "mbar (millibar) or MB (megabyte)");
        ambiguous("kb", "kB (kilobyte) or a kilobit");
        ambiguous("Mb", "MB (megabyte) or a megabit");
        ambiguous("Gb", "GB (gigabyte) or a gigabit");
        ambiguous("Tb", "TB (terabyte) or a terabit");
        ambiguous("$", "USD, CAD, AUD or another ISO 4217 code");
        ambiguous("£", "GBP, GIP, FKP or another ISO 4217 code");
        foldReadings();
    }

    /** Every unit the hub knows, in the catalogue's order, currencies last. */
    public static List<Unit> all() {
        return List.copyOf(UNITS);
    }

    /** The symbols that read several ways, each with its readings in words, in the catalogue's order. */
    public static Map<String, String> ambiguous() {
        return Collections.unmodifiableMap(AMBIGUOUS);
    }

    /** The base unit of a dimension; a currency has none. */
    public static Unit base(Dimension dimension) {
        Unit base = BASES.get(dimension);
        if (base == null) throw new IllegalArgumentException(dimension.words() + " has no base unit");
        return base;
    }

    /** What the catalogue makes of a unit as written. */
    public static Lookup lookup(String text) {
        Unit unit = BY_NAME.get(text);
        if (unit != null) return new Known(unit);
        // a name but for its spaces — a no-break one, two, one at an edge: that unit, whatever else the fold reads (#2490)
        Unit spaced = BY_NAME.get(SPACES.matcher(text).replaceAll(" ").strip());
        if (spaced != null) return new NearMiss(List.of(spaced.symbol()));
        String folded = fold(text);
        String reads = AMBIGUOUS.get(text);
        if (reads == null) reads = AMBIGUOUS_FOLDED.get(folded);
        if (reads != null) return new Ambiguous(reads);
        Set<Unit> near = FOLDED.getOrDefault(folded, Set.of());
        return near.isEmpty() ? new Unknown() : new NearMiss(near.stream().map(Unit::symbol).toList());
    }

    /**
     * #2490: what reads several ways once folded, built when the catalogue is. An ambiguous symbol's case reads its
     * readings — each symbol's, when two fold alike ({@code mb}, {@code Mb}). A fold an SI prefix could give a symbol of
     * another prefix reads them all, as case is all that tells milli from mega: {@code mw} is MW or mW, {@code MG/L} is
     * mg/L or Mg/L. The prefixed symbols are the catalogue's own families — a unit it holds with a prefix, of its
     * dimension and exactly the prefix's factor — so a unit added later is judged with its family. A fold of one letter
     * suggests nothing ({@code T} is a tesla, {@code k} a thousand).
     */
    private static void foldReadings() {
        Map<String, Map<String, String>> ambiguousByFold = new LinkedHashMap<>();
        AMBIGUOUS.forEach((symbol, reads) ->
            ambiguousByFold.computeIfAbsent(fold(symbol), f -> new LinkedHashMap<>()).put(symbol, reads));
        ambiguousByFold.forEach((folded, readings) -> AMBIGUOUS_FOLDED.put(folded, readings.size() == 1
            ? readings.values().iterator().next()
            : String.join("; ", readings.entrySet().stream().map(e -> e.getKey() + ": " + e.getValue()).toList())));
        Map<String, Set<String>> unheld = new LinkedHashMap<>();   // fold → the prefixed forms the catalogue lacks
        for (String family : siFamilies())
            for (String prefix : SI_PREFIXES.keySet())
                if (!BY_NAME.containsKey(prefix + family))
                    unheld.computeIfAbsent(fold(prefix + family), f -> new LinkedHashSet<>()).add(prefix + family);
        unheld.forEach((folded, forms) -> {
            Set<Unit> held = FOLDED.remove(folded);
            if (held == null) return;   // nothing it would have suggested
            List<String> reads = new ArrayList<>(held.stream().map(Unit::symbol).toList());
            reads.addAll(forms);
            AMBIGUOUS_FOLDED.putIfAbsent(folded, String.join(" or ", reads));
        });
        FOLDED.keySet().removeIf(folded -> folded.codePointCount(0, folded.length()) < 2);
    }

    /** The symbols the catalogue holds with an SI prefix, of their dimension and exactly the prefix's factor. */
    private static Set<String> siFamilies() {
        Set<String> families = new LinkedHashSet<>();
        BY_NAME.forEach((name, unit) -> SI_PREFIXES.forEach((prefix, factor) -> {
            if (!name.startsWith(prefix) || name.length() == prefix.length()) return;
            Unit root = BY_NAME.get(name.substring(prefix.length()));
            if (root == null || root == unit || root.dimension() != unit.dimension() || root.dimension() == CURRENCY
                || unit.scale() != Scale.RATIO || root.scale() != Scale.RATIO) return;
            Conversion c = conversion(unit, root);
            if (c.offsetNumerator().signum() == 0 && c.numerator().compareTo(factor.multiply(c.denominator())) == 0)
                families.add(name.substring(prefix.length()));
        }));
        return families;
    }

    private static Map<String, BigDecimal> siPrefixes() {
        Map<String, BigDecimal> prefixes = new LinkedHashMap<>();
        String[][] table = {{"Y", "24"}, {"Z", "21"}, {"E", "18"}, {"P", "15"}, {"T", "12"}, {"G", "9"}, {"M", "6"},
            {"k", "3"}, {"h", "2"}, {"da", "1"}, {"d", "-1"}, {"c", "-2"}, {"m", "-3"}, {"µ", "-6"}, {"μ", "-6"},
            {"u", "-6"}, {"n", "-9"}, {"p", "-12"}, {"f", "-15"}, {"a", "-18"}};
        for (String[] p : table) prefixes.put(p[0], BigDecimal.ONE.scaleByPowerOfTen(Integer.parseInt(p[1])));
        return prefixes;
    }

    /** Whether {@code from} converts into {@code to}: one dimension, and a currency into itself only (no rate). */
    public static boolean converts(Unit from, Unit to) {
        return from.dimension() == to.dimension() && (from.dimension() != CURRENCY || from.equals(to));
    }

    /** From one unit to another of its dimension, or a refusal in words ({@link #refusal}). */
    public static Conversion conversion(Unit from, Unit to) {
        refusal(from, to).ifPresent(why -> {
            throw new IllegalArgumentException(why);
        });
        return from.toBase().to(to.toBase());
    }

    /** Why {@code from} does not convert into {@code to}, in words: another dimension, or two currencies; empty when it does. */
    public static Optional<String> refusal(Unit from, Unit to) {
        if (converts(from, to)) return Optional.empty();
        return Optional.of(from.dimension() != to.dimension()
            ? from.symbol() + " is " + from.dimension().words() + " and " + to.symbol() + " " + to.dimension().words()
                + ": one cannot become the other"
            : from.symbol() + " and " + to.symbol() + " are two currencies, and the hub never converts one: read the "
                + "amount your source already converted, or keep each currency apart");
    }

    /**
     * Whether {@code text} holds a space that does not show as one: a no-break one, two in a row, one at an edge — a
     * suggestion then says so (#2490).
     */
    public static boolean oddlySpaced(String text) {
        return !SPACES.matcher(text).replaceAll(" ").strip().equals(text);
    }

    static String fold(String text) {
        return SPACES.matcher(text).replaceAll("").toLowerCase(Locale.ROOT);
    }

    private static Conversion factor(String factor) {
        return new Conversion(new BigDecimal(factor), BigDecimal.ZERO, BigDecimal.ONE);
    }

    private static Conversion fraction(String numerator, String denominator) {
        return new Conversion(new BigDecimal(numerator), BigDecimal.ZERO, new BigDecimal(denominator));
    }

    private static Conversion affine(String numerator, String offsetNumerator, String denominator) {
        return new Conversion(new BigDecimal(numerator), new BigDecimal(offsetNumerator), new BigDecimal(denominator));
    }

    private static void base(String symbol, Dimension dimension, String... aliases) {
        Unit base = new Unit(symbol, dimension, Scale.RATIO, Conversion.IDENTITY, List.of(aliases));
        if (BASES.putIfAbsent(dimension, base) != null)
            throw new IllegalStateException(dimension + " has two base units");
        add(base);
    }

    private static void unit(String symbol, Dimension dimension, Conversion toBase, String... aliases) {
        unit(symbol, dimension, Scale.RATIO, toBase, aliases);
    }

    private static void unit(String symbol, Dimension dimension, Scale scale, Conversion toBase, String... aliases) {
        add(new Unit(symbol, dimension, scale, toBase, List.of(aliases)));
    }

    private static void add(Unit unit) {
        UNITS.add(unit);
        List<String> names = new ArrayList<>(unit.aliases());
        names.addFirst(unit.symbol());
        for (String name : names) {
            if (BY_NAME.putIfAbsent(name, unit) != null) throw new IllegalStateException(name + " names two units");
            if (unit.dimension() != CURRENCY) FOLDED.computeIfAbsent(fold(name), f -> new LinkedHashSet<>()).add(unit);
        }
    }

    private static void ambiguous(String symbol, String reads) {
        if (BY_NAME.containsKey(symbol)) throw new IllegalStateException(symbol + " is a unit, not an ambiguous one");
        AMBIGUOUS.put(symbol, reads);
    }
}
