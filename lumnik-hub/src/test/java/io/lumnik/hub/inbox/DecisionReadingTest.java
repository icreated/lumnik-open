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

    /** #2409: the clock is served as written, one way; its duration column is cited with its value. */
    @Test
    void a_clock_operand() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["observed_at < now - {valid_hours} h"],
             "values":[{"column":"observed_at","value":"2026-12-08T01:10:00Z"},{"column":"valid_hours","value":12}]}""");
        assertThat(r.get("conditions").get(0).get("operand").toString())
            .isEqualTo("{\"kind\":\"clock\",\"value\":\"now-{valid_hours}h\"}");
        assertThat(r.get("cited").findValuesAsText("column")).as("the subject's validity, with its value")
            .containsExactly("valid_hours");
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
        "{\"condition\":[\"x > {y}\"],\"values\":[{\"column\":\"x\",\"value\":2}]}",
        "{\"condition\":[\"x < now-{y}h\"],\"values\":[{\"column\":\"x\",\"value\":\"2026-12-01T00:00:00Z\"}]}",
        "{not json"})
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

    /**
     * #2304: a periodic value's window is read with it — on a condition, a column operand and a cited value alike — as
     * the evidence wrote it; a value without one reads as before, with no {@code window} key.
     */
    @Test
    void theWindowIsRead() {
        String window = "{\"entry\":\"trimestre\",\"current_start\":\"2026-10-01\",\"current_end\":\"2026-11-10\","
            + "\"previous_start\":\"2026-07-01\",\"previous_end\":\"2026-08-10\",\"days\":40,"
            + "\"coverage_as_of\":\"2026-11-10T17:00:00Z\"}";
        ObjectNode r = DecisionReading.of("""
            {"condition":["trimestre_ca_current < {trimestre_ca_previous}", "ca > 0"],
             "values":[{"column":"trimestre_ca_current","value":41200.00,"unit":"EUR","definition":"d1","window":%1$s},
                       {"column":"trimestre_ca_previous","value":52900.00,"unit":"EUR","definition":"d2","window":%1$s},
                       {"column":"ca","value":93400.00,"unit":"EUR","definition":"sum(ca)"},
                       {"column":"trimestre_days","value":40,"unit":null,"definition":"d3","window":%1$s}]}"""
            .formatted(window));
        JsonNode condition = r.get("conditions").get(0);
        assertThat(condition.get("window").toString()).isEqualTo(window);
        assertThat(condition.get("operand").get("window").toString()).isEqualTo(window);
        assertThat(r.get("conditions").get(1).has("window")).as("a value without one").isFalse();
        assertThat(r.get("cited").get(0).get("window").toString()).isEqualTo(window);
        assertThat(r.get("cited").get(0).get("value").toString()).isEqualTo("40");
    }

    /**
     * #2362: an unfolded definition's parts are read with it — on a condition, a column operand and a cited value
     * alike — as the evidence wrote them; a value without them reads as before, with no {@code parts} key.
     */
    @Test
    void thePartsAreRead() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["rate > {floor}", "n > 0"],
             "values":[{"column":"rate","value":0.5,"unit":"%","definition":"formula(late / n); late = count(rows); \
            n = count(rows)","parts":["formula(late / n)","late = count(rows)","n = count(rows)"]},
                       {"column":"floor","value":0.1,"unit":"%","definition":"formula(n * 0)","parts":["formula(n * 0)"]},
                       {"column":"n","value":4,"unit":null,"definition":"count(rows)"},
                       {"column":"double","value":1,"unit":"%","definition":"formula(rate * 2)",
                        "parts":["formula(rate * 2)"]}]}""");
        JsonNode condition = r.get("conditions").get(0);
        assertThat(condition.get("parts").toString())
            .isEqualTo("[\"formula(late / n)\",\"late = count(rows)\",\"n = count(rows)\"]");
        assertThat(condition.get("operand").get("parts").toString()).isEqualTo("[\"formula(n * 0)\"]");
        assertThat(r.get("conditions").get(1).has("parts")).as("a value without them").isFalse();
        assertThat(r.get("cited").get(0).get("parts").toString()).isEqualTo("[\"formula(rate * 2)\"]");
    }

    /** A reading whose evidence cites nothing beyond its condition is as before: no {@code cited} key. */
    @Test
    void nothing_beyond_the_condition_adds_no_key() {
        ObjectNode r = DecisionReading.of("""
            {"condition":["x > 1"],"values":[{"column":"x","value":2,"unit":null,"definition":"count(rows)"}]}""");
        assertThat(r.has("cited")).isFalse();
    }
}
