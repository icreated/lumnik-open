package io.lumnik.hub.connector.mapping.hooks.cell;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.lumnik.hub.connector.mapping.MappingState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2472: {@code decimal-separator: auto} reads only what cannot be read two ways. One separator before exactly three
 * digits is {@code 1234} in a US export and {@code 1.234} in a French one: the cell is refused, never guessed. A
 * separator that repeats can only group thousands.
 */
class ParseNumberAutoSeparatorTest {

  private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
  private final ParseNumberHook hook = new ParseNumberHook();

  private Object parse(String params, String value, MappingState s) throws Exception {
    JsonNode p = YAML.readTree("column: amount\n" + params);
    hook.validateParams(p);
    Map<String, Object> row = new HashMap<>();
    row.put("amount", value);
    hook.apply(row, p, s);
    return row.get("amount");
  }

  @ParameterizedTest(name = "{0} → {1}")
  @CsvSource(delimiter = '|', nullValues = "refused", textBlock = """
      1,234.56    | 1234.56
      1.234,56    | 1234.56
      1,234,567   | 1234567
      1.234.567   | 1234567
      -1,234,567  | -1234567
      1,234,567.5 | 1234567.5
      12,5        | 12.5
      3.14        | 3.14
      0,125       | 0.125
      -0.123      | -0.123
      1,2345      | 1.2345
      1234,567    | 1234.567
      1 234,567 € | 1234.567
      ,123        | 0.123
      123,        | 123
      1234        | 1234
      12,34,567   | refused
      1,23,456    | refused
      """)
  void autoReadsWhatReadsOneWay(String value, String expected) throws Exception {
    assertThat(parse("", value, new MappingState())).isEqualTo(expected == null ? null : new BigDecimal(expected));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(delimiter = '|', textBlock = """
      1,234
      1.234
      $1,234
      -1,234
      +1.234
      123,456
      999.000
      """)
  void autoRefusesOneSeparatorBeforeThreeDigits(String value) throws Exception {
    MappingState s = new MappingState();

    assertThat(parse("", value, s)).isNull();
    assertThat(s.counters().cellErrors().get()).isEqualTo(1);
    assertThat(s.cellRefusal())
        .isEqualTo("one separator before three digits reads two ways: declare decimal-separator");
  }

  @Test
  void autoRefusesItInParenthesesToo() throws Exception {
    MappingState s = new MappingState();

    assertThat(parse("negatives-in-parens: true", "(1,234)", s)).isNull();
    assertThat(s.counters().cellErrors().get()).isEqualTo(1);
  }

  /** #2835: parentheses and a sign say the sign twice; {@code (-5)} was read as 5. */
  @ParameterizedTest
  @ValueSource(strings = {"(-5)", "( -5 )", "(+5)", "(-1 234,50 €)", "(€-5)"})
  void aSignInsideParenthesesIsRefusedAndCounted(String cell) throws Exception {
    MappingState s = new MappingState();

    assertThat(parse("negatives-in-parens: true", cell, s)).isNull();
    assertThat(s.counters().cellErrors().get()).isEqualTo(1);
  }

  @ParameterizedTest(name = "{0} with {1} → {2}")
  @CsvSource(delimiter = '|', textBlock = """
      1,234     | '.' | 1234
      1,234     | ',' | 1.234
      1.234     | ',' | 1234
      1.234     | '.' | 1.234
      1,234,567 | '.' | 1234567
      $1,234    | '.' | 1234
      """)
  void aDeclaredSeparatorReadsAsItSays(String value, String separator, String expected) throws Exception {
    assertThat(parse("decimal-separator: \"" + separator + "\"", value, new MappingState()))
        .isEqualTo(new BigDecimal(expected));
  }

  /** #2763 review: with both separators, the last is the decimal one, and the other groups thousands or nothing does. */
  @ParameterizedTest(name = "{0} → {1}")
  @CsvSource(delimiter = '|', nullValues = "refused", textBlock = """
      1,234.5       | 1234.5
      1.234,5       | 1234.5
      -1.234.567,89 | -1234567.89
      12,34,567.50  | 1234567.50
      001,234.50    | 1234.50
      1,23.5        | refused
      1.23,5        | refused
      12,5.75       | refused
      1.2.3,4       | refused
      1234,567.8    | refused
      ,123.5        | refused
      """)
  void autoReadsTheOtherSeparatorOnlyBetweenThousands(String value, String expected) throws Exception {
    MappingState state = new MappingState();
    assertThat(parse("", value, state)).isEqualTo(expected == null ? null : new BigDecimal(expected));
    assertThat(state.cellRefusal()).isEqualTo(expected == null
        ? "a thousands separator stands elsewhere than between groups of three digits" : null);
  }
}
