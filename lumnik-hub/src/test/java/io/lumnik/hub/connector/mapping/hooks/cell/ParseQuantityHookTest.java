package io.lumnik.hub.connector.mapping.hooks.cell;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.connector.mapping.MappingState;
import io.lumnik.hub.connector.mapping.MappingValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static io.lumnik.hub.testsupport.TestUnits.DEPOT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** parse-quantity on a row (#2520): what it writes, what it counts, what it refuses before any row. */
class ParseQuantityHookTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final String COMMA = "{ column: quantity, value: qty, unit: unit, decimal-separator: \",\" }";
    private static final String LISTED = "{ column: quantity, value: qty, unit: unit, decimal-separator: \",\", "
        + "units: [kg, pce] }";

    private final ParseQuantityHook hook = new ParseQuantityHook();
    private final MappingState state = new MappingState();

    private static JsonNode yaml(String src) {
        try {
            return YAML.readTree(src);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> applied(String params, Object quantity) {
        return applied(params, quantity, state);
    }

    private Map<String, Object> applied(String params, Object quantity, MappingState in) {
        Map<String, Object> row = new HashMap<>();
        row.put("line", "L0001");
        row.put("quantity", quantity);
        hook.validateParams(yaml(params), in::vocabulary);   // as the engine does, before any row
        hook.apply(row, yaml(params), in);
        return row;
    }

    private long cellErrors() {
        return state.counters().cellErrors().get();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        12,5 kg     | 12.5   | kg
        12,5kg      | 12.5   | kg
        '  3 pce  ' | 3      | pce
        1 234,5 kg  | 1234.5 | kg
        -2 kg       | -2     | kg
        12 €        | 12     | EUR
        20 degC     | 20     | °C
        5 m3        | 5      | m³
        2 US gal    | 2      | US gal
        """)
    void a_number_then_its_unit_lands_as_a_number_and_the_catalogues_symbol(String cell, String value, String unit) {
        Map<String, Object> row = applied(COMMA, cell);
        assertThat(row).containsEntry("qty", new BigDecimal(value)).containsEntry("unit", unit)
            .containsEntry("quantity", cell).containsEntry("line", "L0001");
        assertThat(cellErrors()).isZero();
    }

    /** The no-break spaces a spreadsheet writes in French (#1878) read as spaces: inside, between and around. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        12,5\u00A0kg               | 12.5   | kg
        12,50\u202F€               | 12.50  | EUR
        1\u202F234,5\u00A0kg      | 1234.5 | kg
        \u00A03 pce\u00A0         | 3      | pce
        """)
    void no_break_spaces_read_as_spaces(String cell, String value, String unit) {
        Map<String, Object> row = applied(COMMA, cell);
        assertThat(row).containsEntry("qty", new BigDecimal(value)).containsEntry("unit", unit)
            .containsEntry("quantity", cell).containsEntry("line", "L0001");
        assertThat(cellErrors()).isZero();
    }

    /** A unit the catalogue does not know is written as typed: an opaque unit, never guessed into another. */
    @Test
    void a_unit_the_catalogue_does_not_know_is_written_as_typed() {
        assertThat(applied(COMMA, "4 colis")).containsEntry("qty", new BigDecimal("4")).containsEntry("unit", "colis");
        assertThat(cellErrors()).isZero();
    }

    /**
     * #2542: a unit of the connector's tenant reads as that unit, its symbol written, listed or not; another tenant's
     * cell holds the word as typed; the tenant's name but for its case is a near miss, refused.
     */
    @Test
    void a_unit_of_the_tenant_reads_as_its_own_and_stays_a_word_elsewhere() {
        MappingState depot = new MappingState(() -> DEPOT);
        assertThat(applied(COMMA, "12,5 sacs", depot)).containsEntry("qty", new BigDecimal("12.5"))
            .containsEntry("unit", "sac");
        assertThat(applied("{ column: quantity, value: qty, unit: unit, units: [sacs, kg] }", "3 sac", depot))
            .containsEntry("unit", "sac");
        assertThat(applied(COMMA, "12,5 sacs")).as("another tenant's").containsEntry("unit", "sacs");
        assertThat(depot.counters().cellErrors().get()).isZero();
        assertThat(applied(COMMA, "12 Sacs", depot)).containsEntry("qty", null).containsEntry("unit", null);
        assertThat(depot.cellRefusal()).isEqualTo(ParseQuantityHook.NEAR_MISS);
    }

    /**
     * #2547 review: the list is judged in the connector's tenant's units, at its apply as before each run — the units its
     * cells are read in. Sac, a near miss of the tenant's sac, would match no cell: refused. A list for another tenant
     * may hold it, a word.
     */
    @Test
    void a_listed_unit_is_judged_in_the_tenants_units() {
        JsonNode params = yaml("{ column: quantity, value: qty, unit: unit, units: [Sac, kg] }");
        assertThatThrownBy(() -> hook.validateParams(params, () -> DEPOT)).isInstanceOf(MappingValidationException.class)
            .hasMessage("parse-quantity hook: 'units': Sac is not as the hub writes it — did you mean sac?");
        assertThatCode(() -> hook.validateParams(params, () -> Vocabulary.CATALOGUE)).doesNotThrowAnyException();
    }

    /** Anything but a number then its unit is unreadable: both columns emptied, one cell counted. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        env. 4 kg | not a number followed by its unit
        kg 4      | not a number followed by its unit
        4         | not a number followed by its unit
        12 Kg     | a unit written as no unit the hub knows, but nearly one: write it as the hub does
        3 gal     | a unit symbol that reads several ways: write one of them
        1 kg 500 g | not a number followed by its unit
        3 x 500 g | not a number followed by its unit
        1e3 kg    | not a number followed by its unit
        4 kg env. | not a number followed by its unit
        """)
    void anything_else_is_unreadable_and_counted_once(String cell, String reason) {
        Map<String, Object> row = applied(COMMA, cell);
        assertThat(row).containsEntry("qty", null).containsEntry("unit", null).containsEntry("quantity", cell);
        assertThat(cellErrors()).isEqualTo(1);
        assertThat(state.cellRefusal()).isEqualTo(reason);
    }

    /**
     * A cell longer than a quantity is written is refused at once: no reading of it grows with its length (a lazy
     * unit before trailing spaces would, quadratically — a cell is the source's to fill).
     */
    @Test
    void a_cell_longer_than_a_quantity_is_refused_without_reading_it() {
        String hostile = "1 k" + " ".repeat(200_000) + "x";
        Map<String, Object> row = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> applied(COMMA, hostile));
        assertThat(row).containsEntry("qty", null).containsEntry("unit", null);
        assertThat(state.cellRefusal()).isEqualTo("not a number followed by its unit");
    }

    /** A number already read as one carries no unit: a quantity has one. */
    @Test
    void a_number_without_its_unit_is_unreadable() {
        assertThat(applied(COMMA, new BigDecimal("4"))).containsEntry("qty", null).containsEntry("unit", null);
        assertThat(cellErrors()).isEqualTo(1);
    }

    /** parse-number's rule: one separator before three digits reads two ways, unless the separator is declared. */
    @Test
    void the_ambiguous_separator_is_refused_unless_declared() {
        Map<String, Object> row = applied("{ column: quantity, value: qty, unit: unit }", "1,234 kg");
        assertThat(row).containsEntry("qty", null).containsEntry("unit", null);
        assertThat(state.cellRefusal()).isEqualTo("one separator before three digits reads two ways: declare "
            + "decimal-separator");
        assertThat(applied(COMMA, "1,234 kg")).containsEntry("qty", new BigDecimal("1.234"));
    }

    /** With units listed, any other unit is unreadable; a listed one by another name of it is the same unit. */
    @Test
    void with_units_listed_another_unit_is_unreadable() {
        assertThat(applied(LISTED, "3 pce")).containsEntry("unit", "pce");
        assertThat(applied(LISTED, "12 kg")).containsEntry("unit", "kg");
        assertThat(cellErrors()).isZero();
        Map<String, Object> row = applied(LISTED, "4 colis");
        assertThat(row).containsEntry("qty", null).containsEntry("unit", null);
        assertThat(state.cellRefusal()).isEqualTo("a unit not in units");
        assertThat(applied("{ column: quantity, value: qty, unit: unit, units: [°C] }", "20 degC"))
            .containsEntry("unit", "°C");
    }

    /** An empty cell writes nothing: nothing counted, and a column the row already holds keeps its value. */
    @Test
    void an_empty_cell_counts_nothing_and_writes_nothing() {
        assertThat(applied(COMMA, "  ")).containsEntry("qty", null).containsEntry("unit", null)
            .containsEntry("quantity", null);
        assertThat(applied(COMMA, null)).containsEntry("qty", null).containsEntry("unit", null);
        assertThat(cellErrors()).isZero();
        Map<String, Object> row = new HashMap<>(Map.of("quantity", " ", "unit", "kg"));
        hook.apply(row, yaml(COMMA), state);
        assertThat(row).containsEntry("unit", "kg");
    }

    /** value may be the column itself: the text is replaced by its number. */
    @Test
    void the_value_may_replace_the_column() {
        Map<String, Object> row = applied("{ column: quantity, value: quantity, unit: unit, decimal-separator: \",\" }",
            "12,5 kg");
        assertThat(row).containsEntry("quantity", new BigDecimal("12.5")).containsEntry("unit", "kg");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        { value: qty, unit: unit }                                    | 'column'
        { column: quantity, unit: unit }                              | 'value'
        { column: quantity, value: qty }                              | 'unit'
        { column: quantity, value: qty, unit: qty }                   | 'value' and 'unit' must name two different columns
        { column: quantity, value: qty, unit: quantity }              | 'unit' must name a column other than 'column'
        { column: quantity, value: qty, unit: unit, units: kg }       | 'units' must be a list of units
        { column: quantity, value: qty, unit: unit, units: [] }       | 'units' must be a list of units
        { column: quantity, value: qty, unit: unit, units: ['  '] }   | 'units' must be a list of units
        { column: quantity, value: qty, unit: unit, units: [Kg] }     | 'units': Kg is not as the hub writes it — did you mean kg?
        { column: quantity, value: qty, unit: unit, units: [gal] }    | 'units': gal reads several ways (US gal or UK gal): write one of them
        { column: quantity, value: qty, unit: unit, decimal-separator: comma } | decimal-separator
        """)
    void what_it_cannot_honour_is_refused_before_any_row(String params, String words) {
        assertThatThrownBy(() -> hook.validateParams(yaml(params))).isInstanceOf(MappingValidationException.class)
            .hasMessageContaining(words);
    }

    /** #2701: 12.5 kg under a declared comma was 125 kg. */
    @Test
    void the_separator_that_was_not_declared_is_refused_with_its_reason() {
        assertThat(applied(COMMA, "12.5 kg")).containsEntry("qty", null).containsEntry("unit", null);
        assertThat(cellErrors()).isEqualTo(1);
        assertThat(state.cellRefusal()).startsWith("a separator other than decimal-separator");
        assertThat(applied(COMMA, "1.234,5 kg")).containsEntry("qty", new BigDecimal("1234.5"));
    }
}
