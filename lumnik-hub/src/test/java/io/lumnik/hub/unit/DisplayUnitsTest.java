package io.lumnik.hub.unit;

import io.lumnik.common.unit.Dimension;
import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.Vocabulary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.lumnik.hub.testsupport.TestUnits.DEPOT;
import static org.assertj.core.api.Assertions.assertThat;

/** #2523: the unit a figure is shown in under a tenant's display, and the figure, rounded once. */
class DisplayUnitsTest {

    private static Unit unit(String symbol) {
        return ((Lookup.Known) UnitCatalogue.lookup(symbol)).unit();
    }

    private static UnitsManifest.Display display(UnitSystem system, Map<Dimension, Unit> named) {
        return new UnitsManifest.Display("en-US", system, named);
    }

    /**
     * #2542: a unit is read in its writer's units — 2 of a tenant's sacks of 25 kg are 50 kg under a display in kg, its
     * own sacks a display unit too — and is a word where they are not.
     */
    @Test
    void aUnitIsReadInItsWritersUnits() {
        UnitsManifest.Display kilos = display(null, Map.of(Dimension.MASS, unit("kg")));
        assertThat(DisplayUnits.row(Map.of("w", 2), Map.of("w", "sac"), Set.of(), kilos, DEPOT))
            .contains(new DisplayUnits.Row(Map.of("w", new BigDecimal("50")), Map.of("w", "kg")));
        assertThat(row(Map.of("w", 2), Map.of("w", "sac"), Set.of(), kilos)).isEmpty();
        Unit sac = ((Lookup.Known) DEPOT.lookup("sac")).unit();
        assertThat(read(List.of(Map.of("w", 50)), Map.of("w", "kg"), Set.of(),
            display(null, Map.of(Dimension.MASS, sac)))).hasValueSatisfying(shown ->
                assertThat(shown.rows().getFirst().get("w")).isEqualTo(new BigDecimal("2")));
    }

    /** {@link DisplayUnits#read}, every unit read in the catalogue alone. */
    private static Optional<DisplayUnits.Shown> read(List<Map<String, Object>> rows, Map<String, String> units,
                                                     Set<String> levels, UnitsManifest.Display display) {
        return DisplayUnits.read(rows, units, levels, display, Vocabulary.CATALOGUE);
    }

    /** {@link DisplayUnits#row}, every unit read in the catalogue alone. */
    private static Optional<DisplayUnits.Row> row(Map<String, ?> row, Map<String, String> declared, Set<String> levels,
                                                  UnitsManifest.Display display) {
        return DisplayUnits.row(row, declared, levels, display, Vocabulary.CATALOGUE);
    }

    /** No system and no dimension named: nothing converted, whatever the locale (#2527 review). */
    @Test
    void withoutASystemNorADimensionNamedNothingMoves() {
        assertThat(DisplayUnits.shown(unit("lb"), display(null, Map.of()))).isEqualTo(unit("lb"));
        assertThat(DisplayUnits.shown(unit("kg"), UnitsManifest.DEFAULT)).isEqualTo(unit("kg"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        US     | m        | ft
        US     | km       | mi
        US     | mm       | in
        US     | kg       | lb
        US     | g        | oz av
        US     | t        | short ton
        US     | L        | US gal
        US     | mL       | US fl oz
        US     | °C       | °F
        US     | km/h     | mph
        US     | bar      | psi
        US     | ha       | acre
        UK     | L        | UK gal
        UK     | t        | long ton
        UK     | mL       | mL
        METRIC | mi       | km
        METRIC | lb       | kg
        METRIC | °F       | °C
        METRIC | US gal   | L
        METRIC | km       | km
        METRIC | yd       | m
        METRIC | ft²      | m²
        METRIC | short ton | t
        METRIC | long ton | t
        METRIC | US fl oz | mL
        US     | lb       | lb
        US     | mg       | mg
        """)
    void aSystemShowsEachUnitInItsCounterpartOfTheSameMagnitude(UnitSystem system, String stored, String shown) {
        assertThat(DisplayUnits.shown(unit(stored), display(system, Map.of())).symbol()).isEqualTo(shown);
    }

    /** A dimension the display names wins over the system: every figure of it, in that unit. */
    @Test
    void aDimensionNamedWins() {
        UnitsManifest.Display d = display(UnitSystem.US, Map.of(Dimension.LENGTH, unit("km")));
        assertThat(DisplayUnits.shown(unit("m"), d).symbol()).isEqualTo("km");
        assertThat(DisplayUnits.shown(unit("mi"), d).symbol()).isEqualTo("km");
        assertThat(DisplayUnits.shown(unit("kg"), d).symbol()).isEqualTo("lb");
    }

    /** Computed exactly, rounded once to the stored value's significant digits, at least 3. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        12.5  | kg | lb | 27.6
        3     | m  | ft | 9.84
        300   | km | mi | 186
        0.5   | kg | lb | 1.10
        20    | °C | °F | 68.0
        10.25 | lb | kg | 4.649
        7     | kg | kg | 7
        2000  | kg | lb | 4409
        2000.0000 | kg | lb | 4409.25
        1.6666666666666667 | kg | lb | 3.67437
        """)
    void aFigureIsComputedExactlyAndRoundedOnce(String value, String from, String to, String shown) {
        assertThat(DisplayUnits.convert(new BigDecimal(value), unit(from), unit(to)).toPlainString()).isEqualTo(shown);
    }

    /**
     * A read shows each column the display moves, every row holding only those, in the order of the rows read; the
     * others are in the rows as stored. A value that is no finite number is shown as stored.
     */
    @Test
    void aReadShowsOnlyWhatTheDisplayMoves() {
        List<Map<String, Object>> rows = List.of(row("A", new BigDecimal("12.5"), new BigDecimal("3")),
            row("B", null, new BigDecimal("1")), row("C", Double.NaN, new BigDecimal("2")));
        Map<String, String> units = Map.of("weight", "kg", "count", "pcs", "code", "");
        Optional<DisplayUnits.Shown> shown = read(rows, units, Set.of(), display(UnitSystem.US, Map.of()));
        assertThat(shown).isPresent();
        assertThat(shown.get().units()).isEqualTo(Map.of("weight", "lb"));
        assertThat(shown.get().rows().get(0)).isEqualTo(Map.of("weight", new BigDecimal("27.6")));
        assertThat(shown.get().rows().get(1)).containsEntry("weight", null).hasSize(1);
        assertThat(shown.get().rows().get(2)).containsEntry("weight", Double.NaN);
        assertThat(rows.get(0)).as("the stored rows are left as they are").containsEntry("weight", new BigDecimal("12.5"));
        assertThat(read(rows, units, Set.of(), UnitsManifest.DEFAULT)).as("nothing moves: no block").isEmpty();
    }

    /**
     * A unit with an offset (°C, °F, K) moves a level only: an average, a minimum, a maximum of readings. A gap, a sum or
     * any other figure in °C is no reading — 10 °C apart is 18 °F apart, never 50 °F: shown as stored.
     */
    @Test
    void aUnitWithAnOffsetMovesALevelOnly() {
        Map<String, Object> row = new HashMap<>(Map.of("warmth", new BigDecimal("25"), "range", new BigDecimal("10"),
            "weight", new BigDecimal("12.5")));
        Optional<DisplayUnits.Shown> shown = read(List.of(row),
            Map.of("warmth", "°C", "range", "°C", "weight", "kg"), Set.of("warmth"), display(UnitSystem.US, Map.of()));
        assertThat(shown.get().units()).isEqualTo(Map.of("warmth", "°F", "weight", "lb"));
        assertThat(shown.get().rows().get(0)).containsEntry("warmth", new BigDecimal("77.0")).doesNotContainKey("range");
    }

    /**
     * #2523, Search and an Entity's read: one row, its units as declared — one read from the row's own column — and a
     * number written as text, as an index or a float column writes it. Shown: the figures it moves and their units;
     * nothing: empty.
     */
    @Test
    void aRowReadsItsOwnUnitAndANumberWrittenAsText() {
        Map<String, Object> row = Map.of("reading", "2", "reading_unit", "bar", "weight", "12.5", "code", "A1");
        Map<String, String> declared = Map.of("reading", "{reading_unit}", "weight", "kg");
        Optional<DisplayUnits.Row> shown = row(row, declared, Set.of("reading", "weight"),
            display(UnitSystem.US, Map.of()));
        assertThat(shown).contains(new DisplayUnits.Row(Map.of("reading", new BigDecimal("29.0"), "weight",
            new BigDecimal("27.6")), Map.of("reading", "psi", "weight", "lb")));
        assertThat(row(Map.of("reading", "2", "reading_unit", "KG"), declared, Set.of("reading"),
            display(UnitSystem.US, Map.of())))
            .as("a unit per row the catalogue does not know: as stored").isEmpty();
        assertThat(row(row, declared, Set.of(), UnitsManifest.DEFAULT)).isEmpty();
    }

    /**
     * A value the display does not convert is no figure in the unit shown: it is left out of the values and of the units
     * both, never shown as 12,5 lb for 12,5 kg (review). An exponent of at most two digits is read, as a float column
     * writes one; never a longer one (#1090).
     */
    @ParameterizedTest(name = "{0} kg")
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
        12,5        | null
        .5          | null
        1e999999999 | null
        12.5 kg     | null
        null        | null
        1.2E+3      | 2650
        1.0E7       | 22000000
        2.5e-2      | 0.0551
        """)
    void aValueTheDisplayDoesNotConvertIsLeftOut(String weight, String lb) {
        Map<String, Object> row = new HashMap<>();
        row.put("weight", weight);
        row.put("reading", "2");
        Optional<DisplayUnits.Row> shown = row(row, Map.of("weight", "kg", "reading", "bar"),
            Set.of(), display(UnitSystem.US, Map.of()));
        if (lb == null)
            assertThat(shown).contains(new DisplayUnits.Row(Map.of("reading", new BigDecimal("29.0")),
                Map.of("reading", "psi")));
        else
            assertThat(shown).contains(new DisplayUnits.Row(Map.of("reading", new BigDecimal("29.0"), "weight",
                new BigDecimal(lb)), Map.of("reading", "psi", "weight", "lb")));
    }

    /**
     * #2523 review: one record says the unit its value is stored in — a unit read per row, its row's, at its edges
     * trimmed; none when its row says none. A column's own, as written.
     */
    @ParameterizedTest(name = "{0} with {1}")
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
        kg             | g/L      | kg
        {chlore_unite} | g/L      | g/L
        {chlore_unite} | ' mg/L ' | mg/L
        {chlore_unite} | KG       | KG
        {chlore_unite} | '  '     | null
        {chlore_unite} | null     | null
        """)
    void aRecordSaysTheUnitItsValueIsStoredIn(String written, String rowUnit, String stored) {
        Map<String, Object> row = new HashMap<>();
        row.put("chlore", "2");
        row.put("chlore_unite", rowUnit);
        assertThat(DisplayUnits.stored(written, row)).isEqualTo(stored);
        assertThat(DisplayUnits.stored("{chlore_unite}", Map.of("chlore", "2")))
            .as("the row does not hold the column its unit is read from").isNull();
    }

    private static Map<String, Object> row(String code, Object weight, BigDecimal count) {
        Map<String, Object> row = new HashMap<>();
        row.put("code", code);
        row.put("weight", weight);
        row.put("count", count);
        return row;
    }

    /** Every counterpart is a unit the catalogue knows, of the dimension of the unit it shows. */
    @Test
    void theCounterpartsAreCatalogueUnitsOfOneDimension() {
        DisplayUnits.counterparts().forEach((system, pairs) -> pairs.forEach((stored, shown) ->
            assertThat(shown.dimension()).as(system + " " + stored.symbol()).isEqualTo(stored.dimension())));
    }
}
