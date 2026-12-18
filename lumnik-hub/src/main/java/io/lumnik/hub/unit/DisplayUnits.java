package io.lumnik.hub.unit;

import io.lumnik.common.text.Text;
import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * #2523: the unit a figure is shown in under a tenant's display (#2522) — the unit its dimension names, else the
 * counterpart of its stored unit in the display's system, else the unit it is stored in — and the figure, computed exactly
 * and rounded once. No system and no dimension named: nothing converted (#2527 review). Presentation only: nothing stored,
 * compared or exported reads it.
 */
public final class DisplayUnits {

    private DisplayUnits() {}

    /**
     * Each system's counterpart of a unit, of the same order of magnitude (settled with Sergey, 2026-12-16): data, each
     * symbol a unit the catalogue knows, each pair of one dimension (checked as the class loads). A unit already in the
     * system, or one with no counterpart, is not here: shown as stored. The catalogue has no UK fluid ounce: uk keeps mL.
     * metric takes back every unit us or uk shows (review).
     */
    private static final Map<UnitSystem, Map<Unit, Unit>> COUNTERPARTS = counterparts(Map.of(
        UnitSystem.US, Map.ofEntries(Map.entry("m", "ft"), Map.entry("km", "mi"), Map.entry("cm", "in"),
            Map.entry("mm", "in"), Map.entry("kg", "lb"), Map.entry("g", "oz av"), Map.entry("t", "short ton"),
            Map.entry("L", "US gal"), Map.entry("mL", "US fl oz"), Map.entry("°C", "°F"), Map.entry("K", "°F"),
            Map.entry("km/h", "mph"), Map.entry("bar", "psi"), Map.entry("kPa", "psi"), Map.entry("m²", "ft²"),
            Map.entry("ha", "acre")),
        UnitSystem.UK, Map.ofEntries(Map.entry("m", "ft"), Map.entry("km", "mi"), Map.entry("cm", "in"),
            Map.entry("mm", "in"), Map.entry("kg", "lb"), Map.entry("g", "oz av"), Map.entry("t", "long ton"),
            Map.entry("L", "UK gal"), Map.entry("°C", "°F"), Map.entry("K", "°F"), Map.entry("km/h", "mph"),
            Map.entry("bar", "psi"), Map.entry("kPa", "psi"), Map.entry("m²", "ft²"), Map.entry("ha", "acre")),
        UnitSystem.METRIC, Map.ofEntries(Map.entry("ft", "m"), Map.entry("mi", "km"), Map.entry("in", "cm"),
            Map.entry("lb", "kg"), Map.entry("oz av", "g"), Map.entry("°F", "°C"), Map.entry("US gal", "L"),
            Map.entry("UK gal", "L"), Map.entry("mph", "km/h"), Map.entry("psi", "bar"), Map.entry("acre", "ha"),
            Map.entry("yd", "m"), Map.entry("ft²", "m²"), Map.entry("short ton", "t"), Map.entry("long ton", "t"),
            Map.entry("US fl oz", "mL"))));

    /** The table as units, read once; a symbol the catalogue does not know, or a pair across dimensions, fails the load. */
    private static Map<UnitSystem, Map<Unit, Unit>> counterparts(Map<UnitSystem, Map<String, String>> symbols) {
        Map<UnitSystem, Map<Unit, Unit>> units = new EnumMap<>(UnitSystem.class);
        symbols.forEach((system, pairs) -> {
            Map<Unit, Unit> read = new HashMap<>();
            pairs.forEach((stored, shown) -> {
                Unit from = known(stored);
                Unit to = known(shown);
                if (from.dimension() != to.dimension())
                    throw new IllegalStateException(system + ": " + stored + " and " + shown + " are two dimensions");
                read.put(from, to);
            });
            units.put(system, Map.copyOf(read));
        });
        return Map.copyOf(units);
    }

    private static Unit known(String symbol) {
        if (UnitCatalogue.lookup(symbol) instanceof Lookup.Known k) return k.unit();
        throw new IllegalStateException(symbol + " is no unit the catalogue knows");
    }

    /** The table, for its test. */
    static Map<UnitSystem, Map<Unit, Unit>> counterparts() {
        return COUNTERPARTS;
    }

    /** The unit a figure stored in {@code stored} is shown in under {@code display}. */
    public static Unit shown(Unit stored, UnitsManifest.Display display) {
        Unit named = display.units().get(stored.dimension());
        if (named != null) return named;
        if (display.system() == null) return stored;
        return COUNTERPARTS.get(display.system()).getOrDefault(stored, stored);
    }

    /** The most significant digits a converted figure keeps: a computed one carries many it does not mean (review). */
    private static final int MOST_DIGITS = 6;

    /**
     * {@code value}, stored in {@code from}, in {@code to}: computed exactly, rounded once to the significant digits of the
     * stored value as written, at least 3 and at most 6 — 12.5 kg is 27.6 lb, 2000 kg 4409 lb, an average written with 17
     * digits keeps 6 — and never in an exponent. The same unit: the value as stored.
     */
    public static BigDecimal convert(BigDecimal value, Unit from, Unit to) {
        if (from.equals(to)) return value;
        int digits = Math.min(MOST_DIGITS, Math.max(3, value.precision()));
        BigDecimal rounded = UnitCatalogue.conversion(from, to).apply(value)
            .round(new MathContext(digits, RoundingMode.HALF_UP));
        return rounded.scale() < 0 ? rounded.setScale(0) : rounded;
    }

    /**
     * What a read shows under a display: each column the display moves, with the unit it is shown in, and the rows, in the
     * order read, each holding those columns only — the others are in the rows as stored.
     */
    public record Shown(Map<String, String> units, List<Map<String, Object>> rows) {}

    /**
     * {@code rows}, whose columns hold the units {@code unitByColumn} names (as written, in the order to show; a blank, or
     * one {@code vocabulary} — its writer's, #2542 — does not know, is shown as stored), under {@code display}; empty
     * when no column moves: the rows
     * are shown as stored. A unit with an offset (°C, °F, K) moves only a column of {@code levels} — a reading's average,
     * minimum or maximum: a gap or a sum of readings in °C is no reading, and 10 °C apart is 18 °F apart, not 50 (review).
     * A value that is no finite number is shown as stored. The rows read are left as they are.
     */
    public static Optional<Shown> read(List<Map<String, Object>> rows, Map<String, String> unitByColumn,
                                       Set<String> levels, UnitsManifest.Display display, Vocabulary vocabulary) {
        Map<String, Unit[]> moved = new LinkedHashMap<>();
        unitByColumn.forEach((column, written) -> {
            if (written == null || !(vocabulary.lookup(written) instanceof Lookup.Known k)) return;
            Unit to = target(k.unit(), display, levels.contains(column));
            if (to != null) moved.put(column, new Unit[] {k.unit(), to});
        });
        if (moved.isEmpty()) return Optional.empty();
        Map<String, String> units = new LinkedHashMap<>();
        moved.forEach((column, fromTo) -> units.put(column, fromTo[1].symbol()));
        List<Map<String, Object>> shown = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> figures = new LinkedHashMap<>();
            moved.forEach((column, fromTo) -> {
                Object stored = row.get(column);
                BigDecimal figure = figure(stored, fromTo[0], fromTo[1]);
                figures.put(column, figure == null ? stored : figure);
            });
            shown.add(figures);
        }
        return Optional.of(new Shown(units, shown));
    }

    /**
     * #2523, Search and an Entity's read: one row whose units are as declared — a unit read per row ({@code {column}})
     * from that row's own column — under {@code display}: {@code {values, units}}, the figures it moves and the unit each
     * is shown in; empty when it moves none. {@code levels}: the columns that hold readings, which alone move under a
     * unit with an offset ({@link #read}). A value it does not convert is in neither: the units are the row's own, and
     * 12,5 kg is never shown as 12,5 lb (review). Each unit read in {@code vocabulary}, its writer's (#2542).
     */
    public static Optional<Row> row(Map<String, ?> row, Map<String, String> declared, Set<String> levels,
                                    UnitsManifest.Display display, Vocabulary vocabulary) {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, String> units = new LinkedHashMap<>();
        declared.forEach((column, written) -> {
            String unit = stored(written, row);
            if (unit == null || !(vocabulary.lookup(unit) instanceof Lookup.Known k)) return;
            Unit to = target(k.unit(), display, levels.contains(column));
            BigDecimal figure = to == null ? null : figure(row.get(column), k.unit(), to);
            if (figure == null) return;
            values.put(column, figure);
            units.put(column, to.symbol());
        });
        return values.isEmpty() ? Optional.empty() : Optional.of(new Row(values, units));
    }

    /**
     * The unit a value of a column declared {@code written} is stored in, in {@code row}: as written, or for a unit read
     * per row ({@code {column}}) the row's own, at its edges trimmed; null when the row says none, or does not hold the
     * column it is read from. What one record's field says (#2523 review) — a view's column says {@code written}.
     */
    public static String stored(String written, Map<String, ?> row) {
        if (written == null || !(UnitRef.of(written) instanceof UnitRef.PerRow p)) return written;
        return row.get(p.column()) instanceof String text && Text.present(text) ? text.strip() : null;
    }

    /** One row's figures the display moves, and the unit each is shown in: what a row read writes under {@link #DISPLAY}. */
    public record Row(Map<String, Object> values, Map<String, String> units) {}

    /** The key a row read writes its display under, beside the row's own columns: no Entity may map a column to it. */
    public static final String DISPLAY = "_display";

    /** The unit {@code stored} is shown in under {@code display}; null when it stays — under an offset, all but a level. */
    private static Unit target(Unit stored, UnitsManifest.Display display, boolean level) {
        Unit to = shown(stored, display);
        if (to.equals(stored)) return null;
        boolean offset = UnitCatalogue.conversion(stored, to).offsetNumerator().signum() != 0;
        return offset && !level ? null : to;
    }

    /**
     * A number as an index or a column writes it as text: digits, and an exponent of at most two — a float column writes
     * 1.0E7 — never a longer one to expand (#1090).
     */
    private static final Pattern WRITTEN = Pattern.compile("[+-]?\\d{1,40}(\\.\\d{1,40})?([eE][+-]?\\d{1,2})?");

    /** {@code value} in {@code to}: a finite number, or one written as text; null for anything else. */
    private static BigDecimal figure(Object value, Unit from, Unit to) {
        BigDecimal number = switch (value) {
            case Double d when !Double.isFinite(d) -> null;
            case Float f when !Float.isFinite(f) -> null;
            case Number n -> new BigDecimal(n.toString());
            case String text when WRITTEN.matcher(text.strip()).matches() -> new BigDecimal(text.strip());
            case null, default -> null;
        };
        return number == null ? null : convert(number, from, to);
    }
}
