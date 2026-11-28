package io.lumnik.hub.connector.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.validator.ValidationError;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code source.tables[].promote} (#2120): one key of a JSON source column — an Odoo translated {@code name},
 * {@code {"en_US": …, "fr_FR": …}} — read into a column of its own, beside the column it was read from.
 */
class JdbcPromoteTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Map<String, Object> NAME_FR =
        Map.of("name", "name_fr", "column", "name", "path", "$.fr_FR", "fallback", "$.en_US", "type", "text");

    private static List<JdbcPromote.Entry> entries(Map<String, Object>... promote) {
        return JdbcPromote.entries(Map.of("promote", List.of(promote)));
    }

    private static Map<String, Object> row(Object name) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 1);
        row.put("name", name);
        return row;
    }

    private static JdbcPromote.Rows apply(Object name) {
        return JdbcPromote.apply(entries(NAME_FR), List.of(row(name)));
    }

    // ── the run ──

    @Test
    void the_path_is_read_and_the_source_column_stays() {
        JdbcPromote.Rows rows = apply("{\"en_US\": \"Office chair\", \"fr_FR\": \"Chaise de bureau\"}");

        assertThat(rows.rows().getFirst())
            .containsEntry("name_fr", "Chaise de bureau")
            .containsEntry("name", "{\"en_US\": \"Office chair\", \"fr_FR\": \"Chaise de bureau\"}");
        assertThat(rows.unreadable()).isZero();
    }

    @Test
    void the_fallback_is_read_when_the_path_has_no_value() {
        assertThat(apply("{\"en_US\": \"Office chair\"}").rows().getFirst()).containsEntry("name_fr", "Office chair");
        assertThat(apply("{\"en_US\": \"Office chair\", \"fr_FR\": null}").rows().getFirst())
            .containsEntry("name_fr", "Office chair");
    }

    @Test
    void a_null_column_promotes_null_and_is_no_error() {
        JdbcPromote.Rows rows = apply(null);

        assertThat(rows.rows().getFirst()).containsEntry("name_fr", null);
        assertThat(rows.unreadable()).isZero();
    }

    @Test
    void neither_path_nor_fallback_promotes_null_and_is_no_error() {
        JdbcPromote.Rows rows = apply("{\"de_DE\": \"Bürostuhl\"}");

        assertThat(rows.rows().getFirst()).containsEntry("name_fr", null);
        assertThat(rows.unreadable()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{\"fr_FR\": {\"short\": \"Chaise\"}}", "{\"fr_FR\": [\"Chaise\"]}"})
    void text_that_is_not_json_or_a_value_that_is_not_scalar_is_null_and_one_cell_error(String name) {
        JdbcPromote.Rows rows = apply(name);

        assertThat(rows.rows().getFirst()).containsEntry("name_fr", null);
        assertThat(rows.unreadable()).isEqualTo(1);
    }

    @Test
    void the_json_null_promotes_null_and_is_no_error() {
        JdbcPromote.Rows rows = apply("null");

        assertThat(rows.rows().getFirst()).containsEntry("name_fr", null);
        assertThat(rows.unreadable()).isZero();
    }

    @Test
    void text_that_only_starts_as_json_is_one_cell_error() {
        assertThat(apply("{\"fr_FR\": \"Chaise\"} trailing").unreadable()).isEqualTo(1);
        assertThat(apply("123 Main St").unreadable()).isEqualTo(1);
    }

    @Test
    void a_decimal_keeps_the_digits_the_source_wrote() {
        JdbcPromote.Rows rows = JdbcPromote.apply(
            entries(Map.of("name", "price", "column", "name", "path", "$.p", "type", "decimal")),
            List.of(row("{\"p\": 12345678901234567.89}")));

        assertThat(rows.rows().getFirst()).containsEntry("price", new BigDecimal("12345678901234567.89"));
    }

    @Test
    void a_value_that_does_not_read_as_its_type_is_null_and_one_cell_error() {
        JdbcPromote.Rows rows = JdbcPromote.apply(
            entries(Map.of("name", "weight", "column", "name", "path", "$.kg", "type", "decimal")),
            List.of(row("{\"kg\": \"heavy\"}"), row("{\"kg\": 2.5}")));

        assertThat(rows.rows()).extracting(r -> r.get("weight")).containsExactly(null, new BigDecimal("2.5"));
        assertThat(rows.unreadable()).isEqualTo(1);
    }

    @Test
    void a_jsonb_column_read_by_the_driver_as_an_object_is_read_by_its_text() {
        Object pgObject = new Object() {
            @Override public String toString() { return "{\"fr_FR\": \"Chaise\"}"; }
        };

        assertThat(apply(pgObject).rows().getFirst()).containsEntry("name_fr", "Chaise");
    }

    @Test
    void a_column_the_source_table_does_not_have_fails_the_run_naming_it() {
        assertThatThrownBy(() -> JdbcPromote.apply(
                entries(Map.of("name", "x_fr", "column", "nme", "path", "$.fr_FR", "type", "text")),
                List.of(row("{}"))))
            .isInstanceOf(ConfigValidationException.class)
            .hasMessageContaining("'nme'");
    }

    @Test
    void a_promoted_name_the_source_table_already_has_fails_the_run_naming_it() {
        assertThatThrownBy(() -> JdbcPromote.apply(
                entries(Map.of("name", "id", "column", "name", "path", "$.fr_FR", "type", "text")),
                List.of(row("{}"))))
            .isInstanceOf(ConfigValidationException.class)
            .hasMessageContaining("'id'");
    }

    @Test
    void no_promote_leaves_the_rows_as_they_are() {
        List<Map<String, Object>> rows = List.of(row("{}"));

        assertThat(JdbcPromote.apply(JdbcPromote.entries(new HashMap<>()), rows).rows()).isSameAs(rows);
    }

    @Test
    void the_declared_type_is_the_hint_for_a_chunk_of_nulls() {
        assertThat(JdbcPromote.typeHints(entries(NAME_FR,
                Map.of("name", "qty", "column", "name", "path", "$.n", "type", "integer"))))
            .containsExactly(Map.entry("name_fr", "TEXT"), Map.entry("qty", "BIGINT"));
    }

    // ── the apply door ──

    private static List<ValidationError> check(String yamlishJson) throws Exception {
        JsonNode node = JSON.readTree(yamlishJson);
        return JdbcPromote.check(node, "spec.source.tables[0].promote");
    }

    @Test
    void a_well_formed_entry_is_accepted() throws Exception {
        assertThat(check(JSON.writeValueAsString(List.of(NAME_FR)))).isEmpty();
    }

    @Test
    void column_is_required() throws Exception {
        assertThat(check("[{\"name\": \"name_fr\", \"path\": \"$.fr_FR\", \"type\": \"text\"}]"))
            .extracting(ValidationError::path).contains("spec.source.tables[0].promote[0].column");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"$[\"", "\"\"", "\"  \"", "42"})
    void the_fallback_must_be_a_jsonpath(String fallback) throws Exception {
        assertThat(check("[{\"name\": \"name_fr\", \"column\": \"name\", \"path\": \"$.fr_FR\","
                + " \"fallback\": " + fallback + ", \"type\": \"text\"}]"))
            .extracting(ValidationError::path).contains("spec.source.tables[0].promote[0].fallback");
    }

    @Test
    void jsonb_is_refused_a_promoted_value_is_scalar() throws Exception {
        assertThat(check("[{\"name\": \"name_fr\", \"column\": \"name\", \"path\": \"$.fr_FR\", \"type\": \"jsonb\"}]"))
            .extracting(ValidationError::path).contains("spec.source.tables[0].promote[0].type");
    }

    @Test
    void the_promoted_name_must_not_be_its_own_column() throws Exception {
        assertThat(check("[{\"name\": \"name\", \"column\": \"name\", \"path\": \"$.fr_FR\", \"type\": \"text\"}]"))
            .extracting(ValidationError::path).contains("spec.source.tables[0].promote[0].name");
    }

    @Test
    void an_unknown_key_in_an_entry_is_refused() throws Exception {
        assertThat(check("[{\"name\": \"name_fr\", \"column\": \"name\", \"path\": \"$.fr_FR\","
                + " \"fallbak\": \"$.en_US\", \"type\": \"text\"}]"))
            .extracting(ValidationError::path).contains("spec.source.tables[0].promote[0].fallbak");
    }

    @Test
    void a_path_is_required_no_mapping_fills_a_jdbc_column() throws Exception {
        assertThat(check("[{\"name\": \"name_fr\", \"column\": \"name\", \"type\": \"text\"}]"))
            .extracting(ValidationError::path).contains("spec.source.tables[0].promote[0].path");
    }
}
