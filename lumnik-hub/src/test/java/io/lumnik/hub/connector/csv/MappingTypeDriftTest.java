package io.lumnik.hub.connector.csv;

import io.lumnik.hub.validator.ValidationError;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #1882: a mapping that types a column the table already holds as another type is said at the apply. */
class MappingTypeDriftTest {

  private static Map<String, Object> mapping(String hook, String column) {
    return Map.of("cell", List.of(Map.of(hook, Map.of("column", column))));
  }

  @ParameterizedTest(name = "{0} on a {1} column")
  @CsvSource({
      "parse-date,    text,        true",
      "parse-date,    int8,        true",
      "parse-date,    date,        false",
      "parse-date,    timestamptz, false",
      "parse-number,  text,        true",
      "parse-number,  timestamptz, true",
      "parse-number,  numeric,     false",
      "parse-number,  int8,        false",
      "parse-boolean, text,        true",
      "parse-boolean, bool,        false"})
  void aTypedColumnHeldAsAnotherFamilyIsSaid(String hook, String held, boolean said) {
    List<ValidationError> w = MappingTypeDrift.warnings("connector.t_probe", mapping(hook, "delivered"),
        Map.of("delivered", held));
    assertThat(w).hasSize(said ? 1 : 0);
    if (said) {
      assertThat(w.get(0).severity()).isEqualTo(ValidationError.Severity.WARNING);
      assertThat(w.get(0).message()).contains("delivered", held, hook, "connector.t_probe");
      assertThat(w.get(0).recommendations()).isNotEmpty();
    }
  }

  /** #1966: parse-coordinates types the two columns its `lat` and `lon` name. */
  @ParameterizedTest(name = "parse-coordinates on lat {0}, lon {1}")
  @CsvSource({
      "text,    text,    2",
      "text,    numeric, 1",
      "numeric, text,    1",
      "numeric, float8,  0"})
  void aPairIsTypedColumnByColumn(String lat, String lon, int said) {
    Map<String, Object> mapping = Map.of("cell",
        List.of(Map.of("parse-coordinates", Map.of("lat", "latitude", "lon", "longitude", "reason", "why"))));
    List<ValidationError> w = MappingTypeDrift.warnings("connector.t_probe", mapping,
        Map.of("latitude", lat, "longitude", lon, "why", "text"));
    assertThat(w).hasSize(said);
    assertThat(w).allSatisfy(e -> assertThat(e.message()).contains("parse-coordinates", "text", "connector.t_probe"));
    if (said == 1) assertThat(w.get(0).message()).contains("text".equals(lat) ? "\"latitude\"" : "\"longitude\"");
  }

  /** #2520: parse-quantity types the column its `value` names, a number; its `unit` is text, and `column` is left. */
  @Test
  void aQuantityTypesItsValueColumnOnly() {
    Map<String, Object> mapping = Map.of("cell",
        List.of(Map.of("parse-quantity", Map.of("column", "quantity", "value", "qty", "unit", "unit"))));
    List<ValidationError> w = MappingTypeDrift.warnings("connector.t_probe", mapping,
        Map.of("quantity", "text", "qty", "text", "unit", "text"));
    assertThat(w).singleElement().satisfies(e -> assertThat(e.message()).contains("\"qty\"", "parse-quantity"));
    assertThat(MappingTypeDrift.warnings("connector.t_probe", mapping, Map.of("quantity", "text", "qty", "numeric",
        "unit", "text"))).isEmpty();
  }

  @Test
  void aColumnTheTableDoesNotHoldYetIsNotDrift() {
    assertThat(MappingTypeDrift.warnings("connector.t_probe", mapping("parse-date", "delivered"), Map.of())).isEmpty();
  }

  @Test
  void aHookThatDoesNotTypeAColumnSaysNothing() {
    assertThat(MappingTypeDrift.warnings("connector.t_probe", mapping("lower", "delivered"),
        Map.of("delivered", "text"))).isEmpty();
  }

  @Test
  void noMappingSaysNothing() {
    assertThat(MappingTypeDrift.warnings("connector.t_probe", null, Map.of("delivered", "text"))).isEmpty();
    assertThat(MappingTypeDrift.warnings("connector.t_probe", Map.of(), Map.of("delivered", "text"))).isEmpty();
  }
}
