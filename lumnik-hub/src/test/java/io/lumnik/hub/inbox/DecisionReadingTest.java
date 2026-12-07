package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2222, spec §6: a decision's condition read from its stored evidence — neutral, additive, all or nothing. */
class DecisionReadingTest {

    private static JsonNode only(String evidence) {
        ObjectNode r = DecisionReading.of(evidence);
        assertThat(r).isNotNull();
        assertThat(r.get("conditions")).hasSize(1);
        return r.get("conditions").get(0);
    }

    @Test
    void a_number_against_a_threshold() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["order_value > 4500"],
             "values":[{"column":"order_value","value":5090.00,"unit":"EUR","definition":"sum(amount), by code"}]}""");
        assertThat(r.get("match").asText()).isEqualTo("all");
        assertThat(r.get("endsWhen").asText()).isEqualTo("any");
        JsonNode c = r.get("conditions").get(0);
        assertThat(c.get("column").asText()).isEqualTo("order_value");
        assertThat(c.get("operator").asText()).isEqualTo(">");
        assertThat(c.get("value").toString()).isEqualTo("5090.00");   // digits kept
        assertThat(c.get("unit").asText()).isEqualTo("EUR");
        assertThat(c.get("definition").asText()).isEqualTo("sum(amount), by code");
        assertThat(c.get("operand").toString()).isEqualTo("{\"kind\":\"numeric\",\"value\":\"4500\"}");
        assertThat(c.get("endOperator").asText()).isEqualTo("<=");
    }

    @ParameterizedTest
    @CsvSource({"x > 1,<=", "x >= 1,<", "x < 1,>=", "x <= 1,>", "x = a,not_equal", "x ~ a,not_contains"})
    void every_operator_has_its_complement(String condition, String end) {
        JsonNode c = only("{\"condition\":[\"" + condition + "\"],\"values\":[{\"column\":\"x\",\"value\":1}]}");
        assertThat(c.get("endOperator").asText()).isEqualTo(end);
    }

    @Test
    void a_class_is_text() {
        JsonNode c = only("""
            {"condition":["nc_quartile=Q4"],
             "values":[{"column":"nc_quartile","value":"Q4","unit":null,"definition":"quantile of lots_nc, within site"}]}""");
        assertThat(c.get("value").asText()).isEqualTo("Q4");
        assertThat(c.get("unit").isNull()).isTrue();
        assertThat(c.get("operand").toString()).isEqualTo("{\"kind\":\"text\",\"value\":\"Q4\"}");
        assertThat(c.get("endOperator").asText()).isEqualTo("not_equal");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "x > 1e3|numeric|1e3",
        "code = 0042|text|0042",
        "ref ~ 1000|text|1000",
        "x >   12.50  |numeric|12.50"})
    void a_literal_is_served_as_the_parser_returns_it(String condition, String kind, String value) {
        String column = condition.substring(0, condition.indexOf(' '));
        JsonNode c = only("{\"condition\":[\"" + condition + "\"],\"values\":[{\"column\":\"" + column + "\",\"value\":1}]}");
        assertThat(c.get("operand").get("kind").asText()).isEqualTo(kind);
        assertThat(c.get("operand").get("value").isTextual()).isTrue();
        assertThat(c.get("operand").get("value").asText()).isEqualTo(value);
    }

    @Test
    void a_temporal_operand() {
        JsonNode c = only("{\"condition\":[\"due_on < 2026-12-01\"],\"values\":[{\"column\":\"due_on\",\"value\":\"2026-11-20\"}]}");
        assertThat(c.get("operand").toString()).isEqualTo("{\"kind\":\"temporal\",\"value\":\"2026-12-01\"}");
    }

    @Test
    void a_column_operand() {
        JsonNode c = only("""
            {"condition":["order_value > {credit_limit}"],
             "values":[{"column":"order_value","value":5090.00,"unit":"EUR","definition":"sum(amount), by code"},
                       {"column":"credit_limit","value":5000.00,"unit":"EUR","definition":"max(credit), by code"}]}""");
        assertThat(c.get("operand").toString()).isEqualTo(
            "{\"kind\":\"column\",\"column\":\"credit_limit\",\"value\":5000.00,\"unit\":\"EUR\",\"definition\":\"max(credit), by code\"}");
        assertThat(c.get("endOperator").asText()).isEqualTo("<=");
    }

    @Test
    void several_conditions_keep_their_order() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["b >= 2", "a <= 1"],
             "values":[{"column":"a","value":0},{"column":"b","value":3}]}""");
        assertThat(r.get("conditions").findValuesAsText("column")).containsExactly("b", "a");
        assertThat(r.get("conditions").get(0).get("value").asInt()).isEqualTo(3);
        assertThat(r.get("conditions").get(1).get("value").asInt()).isZero();
    }

    @Test
    void two_conditions_on_one_column() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["x > 10", "x < 20"], "values":[{"column":"x","value":15}]}""");
        assertThat(r.get("conditions")).hasSize(2);
        assertThat(r.get("conditions").findValuesAsText("endOperator")).containsExactly("<=", ">=");
        assertThat(r.get("conditions").get(1).get("value").asInt()).isEqualTo(15);
    }

    @Test
    void a_null_observed_value_is_kept() {
        JsonNode c = only("{\"condition\":[\"x > 1\"],\"values\":[{\"column\":\"x\",\"value\":null}]}");
        assertThat(c.get("value").isNull()).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "[1]", "\"x\"", "{}", "{\"condition\":\"x>1\"}", "{\"condition\":[1]}",
        "{\"condition\":[\"no operator\"],\"values\":[]}", "{\"condition\":[\"x > 1\"],\"values\":[]}",
        "{\"condition\":[\"x > {y}\"],\"values\":[{\"column\":\"x\",\"value\":2}]}", "{not json"})
    void omitted_when(String evidence) {
        assertThat(DecisionReading.of(evidence)).isNull();
    }

    /**
     * #2305: the values the evidence cites beyond the condition — what its message shows — are served as {@code cited},
     * each with its unit and definition, in the evidence's order; a column a condition names is not repeated there.
     */
    @Test
    void what_the_message_shows_is_cited_after_the_conditions() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["recent_mean <= 0", "ca >= {plancher}"],
             "values":[{"column":"recent_mean","value":0,"unit":null,"definition":"series of commandes"},
                       {"column":"ca","value":103500,"unit":"EUR","definition":"sum(montant_ht), by client"},
                       {"column":"plancher","value":40000,"unit":"EUR","definition":"max(seuil), by client"},
                       {"column":"derniere_commande","value":"2026-10-09","unit":null,
                        "definition":"max(date_commande), by client"},
                       {"column":"commandes","value":23,"unit":null,"definition":"count(rows), by client"}]}""");
        assertThat(r.get("conditions")).hasSize(2);
        JsonNode cited = r.get("cited");
        assertThat(cited.findValuesAsText("column")).containsExactly("derniere_commande", "commandes");
        assertThat(cited.get(0).get("definition").asText()).isEqualTo("max(date_commande), by client");
        assertThat(cited.get(0).get("value").asText()).isEqualTo("2026-10-09");
        assertThat(cited.get(1).get("unit").isNull()).isTrue();
    }

    /** A reading whose evidence cites nothing beyond its condition is as before: no {@code cited} key. */
    @Test
    void nothing_beyond_the_condition_adds_no_key() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["x > 1"],"values":[{"column":"x","value":2,"unit":null,"definition":"count(rows)"}]}""");
        assertThat(r.has("cited")).isFalse();
    }
}
