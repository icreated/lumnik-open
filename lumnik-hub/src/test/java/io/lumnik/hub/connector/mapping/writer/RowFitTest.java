package io.lumnik.hub.connector.mapping.writer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** #2860: which rows a table cannot take, said by the field, never by its value. */
class RowFitTest {

  private static final Map<String, String> COLUMNS = Map.of("n", "BIGINT", "d", "NUMERIC", "t", "TEXT", "b", "BOOLEAN",
      "j", "JSONB", "at", "TIMESTAMPTZ");

  static Stream<Map.Entry<String, Object>> taken() {
    return Stream.of(Map.entry("n", 1), Map.entry("n", 1.5), Map.entry("n", new BigInteger("99999999999999999999")), Map.entry("d", 2),
        Map.entry("t", "x"), Map.entry("t", 1), Map.entry("t", true), Map.entry("t", List.of(1)), Map.entry("b", false),
        Map.entry("j", List.of()), Map.entry("j", Map.of("", 1)), Map.entry("new", "x"));
  }

  @ParameterizedTest
  @MethodSource
  void taken(Map.Entry<String, Object> field) {
    assertThat(fit().refusal(Map.of(field.getKey(), field.getValue()))).isEmpty();
  }

  static Stream<List<Object>> refused() {
    return Stream.of(List.of("n", "secret", "field 'n' holds a string, and its column takes numbers"),
        List.of("n", true, "field 'n' holds a boolean, and its column takes numbers"),
        List.of("d", Map.of("k", 1), "field 'd' holds an object, and its column takes numbers"),
        List.of("b", 1, "field 'b' holds a number, and its column takes booleans"),
        List.of("j", "secret", "field 'j' holds a string, and its column takes lists and objects"),
        List.of("at", "secret", "field 'at' holds a string, and its column takes dates"),
        List.of("", 1, "a field has no name"),
        List.of("id", 1, "field 'id' has a name the hub keeps"),
        List.of("ctid", 1, "field 'ctid' has a name PostgreSQL keeps for itself"));
  }

  @ParameterizedTest
  @MethodSource
  void refused(List<Object> c) {
    assertThat(fit().refusal(Map.of((String) c.get(0), c.get(1)))).contains((String) c.get(2));
  }

  @Test
  void a_null_enters_any_column() {
    Map<String, Object> row = new LinkedHashMap<>();
    COLUMNS.keySet().forEach(column -> row.put(column, null));
    assertThat(fit().refusal(row)).isEmpty();
  }

  /** #2946 review: a refused row takes no room, a column the table has takes none, and one an accepted row brought is there. */
  @Test
  void a_row_that_brings_more_columns_than_the_table_can_take_is_refused_alone() {
    RowFit fit = new RowFit(COLUMNS, Set.of("n"), 2);
    assertThat(fit.refusal(Map.of("n", 1, "t", "x", "a1", 1))).isEmpty();
    assertThat(fit.refusal(Map.of("b1", 1, "b2", 1))).contains("it brings 2 new fields, and its table can take 1 more columns of the "
        + "1600 PostgreSQL allows");
    assertThat(fit.refusal(Map.of("a1", 2, "a2", 1))).as("one is there, one fits").isEmpty();
    assertThat(fit.refusal(Map.of("a1", 3, "a2", 2, "n", 1))).as("full, and nothing new").isEmpty();
    assertThat(fit.refusal(Map.of("a3", 1))).isPresent();
  }

  @Test
  void two_long_names_that_begin_alike_are_one_column() {
    String long1 = "c".repeat(63) + "1", long2 = "c".repeat(63) + "2";
    assertThat(fit().refusal(Map.of(long1, 1, long2, 2))).get().asString().contains("begins with the same 63 bytes as another");
    RowFit fit = fit();
    assertThat(fit.refusal(Map.of(long1, 1, "n", "refused"))).isPresent();
    assertThat(fit.refusal(Map.of(long2, 1))).as("a refused row takes no name").isEmpty();
    assertThat(fit.refusal(Map.of(long1, 1))).isPresent();
    assertThat(new RowFit(COLUMNS, Set.of(long2), 100).refusal(Map.of(long1, 1))).as("written by an earlier run").isPresent();
  }

  /** One odd message is set aside; a topic made so is refused whole, as the page says. */
  @Test
  void a_source_whose_first_rows_all_take_a_name_of_the_hub_is_refused_whole() {
    Map<String, Object> odd = Map.of("id", 1), plain = Map.of("n", 1);
    assertThat(fit().madeOfKeptNames(List.of(odd, odd))).isTrue();
    assertThat(fit().madeOfKeptNames(List.of(odd, plain))).isFalse();
    assertThat(fit().madeOfKeptNames(List.of(odd))).as("one message says nothing of the topic").isFalse();
    assertThat(new RowFit(COLUMNS, Set.of("n"), 100).madeOfKeptNames(List.of(odd, odd))).as("it has landed without it before").isFalse();
  }

  @Test
  void a_declared_column_the_table_holds_otherwise_is_the_manifests_fault() {
    assertThat(fit().refusalOf(Map.of("n", "TIMESTAMPTZ")))
        .contains("column 'n' is declared to hold dates, and in its table it takes numbers");
    assertThat(fit().refusalOf(Map.of("n", "NUMERIC", "t", "BIGINT", "at", "DATE", "new", "TEXT"))).isEmpty();
  }

  /** Known by its registry under its whole name, a long column is still judged by its type. */
  @Test
  void a_column_registered_under_a_long_name_keeps_its_type() {
    String name = "c".repeat(70);
    assertThat(new RowFit(Map.of(name, "BIGINT"), Set.of(name), 100).refusal(Map.of(name, "x"))).isPresent();
  }

  private static RowFit fit() {
    return new RowFit(COLUMNS, Set.of(), 100);
  }
}
