package io.lumnik.hub.connector.mapping.hooks.cell;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.connector.mapping.MappingState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2701: with a declared decimal separator, the other one groups thousands or the cell is refused, never multiplied. */
class ParseNumberDeclaredSeparatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final MappingState state = new MappingState();

    private Object parsed(String cell, String separator) {
        ObjectNode params = JSON.createObjectNode().put("column", "v").put("decimal-separator", separator)
            .put("negatives-in-parens", true);
        ParseNumberHook hook = new ParseNumberHook();
        hook.validateParams(params);
        Map<String, Object> row = new HashMap<>(Map.of("v", cell));
        hook.apply(row, params, state);
        return row.get("v");
    }

    /** The same text with its two separators exchanged. */
    private static String mirror(String cell) {
        return cell.replace('.', '#').replace(',', '.').replace('#', ',');
    }

    @ParameterizedTest
    @ValueSource(strings = {"12.5", "0.75", "4200.00", "12.34.567", "0.234", "1.23,5", "1,234.5", "-12.5", "(12.5)",
        ".5", "1234.567", "1..234", "1.234.", "12.5 €", "1\u00A0234.5"})
    void the_other_separator_elsewhere_than_between_thousands_is_refused(String cell) {
        assertThat(parsed(cell, ",")).as(cell).isNull();
        assertThat(state.cellRefusal()).isEqualTo(
            "a separator other than decimal-separator stands elsewhere than between groups of three digits");
        assertThat(parsed(mirror(cell), ".")).as(mirror(cell)).isNull();
        assertThat(state.counters().cellErrors().get()).isEqualTo(2);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        1.234          | 1234
        1.234.567      | 1234567
        1.234,5        | 1234.5
        -12.345,67     | -12345.67
        +1.234         | 1234
        (1.234,50)     | -1234.50
        1 234,56 €     | 1234.56
        12,5           | 12.5
        ,5             | 0.5
        0,234          | 0.234
        1234567        | 1234567
        1.234,5E2      | 123450
        """)
    void a_number_written_with_the_declared_one_reads_as_before(String cell, BigDecimal value) {
        assertThat((BigDecimal) parsed(cell, ",")).isEqualByComparingTo(value);
        assertThat((BigDecimal) parsed(mirror(cell), ".")).isEqualByComparingTo(value);
        assertThat(state.counters().cellErrors().get()).isZero();
    }

    /** A cell may be as long as its source makes it. */
    @Test
    void a_long_cell_is_read_in_one_pass() {
        assertThat(parsed("1" + ".234".repeat(20_000) + "x", ",")).isNull();
        assertThat(parsed("1" + ".234".repeat(20_000), ",")).isNotNull();
    }

    /** The declared separator is there: the other one can only group, by thousands, by lakhs, or in a padded amount. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        12,34,567.50   | 1234567.50
        1,00,000.00    | 100000
        001,234.50     | 1234.50
        000,000.00     | 0
        """)
    void grouping_beside_the_declared_separator_reads_whatever_its_shape(String cell, BigDecimal value) {
        assertThat((BigDecimal) parsed(cell, ".")).isEqualByComparingTo(value);
        assertThat((BigDecimal) parsed(mirror(cell), ",")).isEqualByComparingTo(value);
    }
}
