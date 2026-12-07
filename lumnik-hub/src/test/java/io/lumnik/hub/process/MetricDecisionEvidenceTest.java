package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.inbox.DecisionReading;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.StoredCitation.AcrossEntry;
import io.lumnik.hub.metric.StoredCitation.CitedColumn;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.watch.WatchSubject;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.process.MetricProcessFitTest.COVERAGE;
import static io.lumnik.hub.process.MetricProcessFitTest.METRIC;
import static io.lumnik.hub.process.MetricProcessFitTest.process;
import static io.lumnik.hub.process.MetricProcessFitTest.validated;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2213, spec §11: what a decision opened by a metric cites — the generation, the whole group, the condition as
 * declared, the values it read with their unit and definition from the manifest, and a margin only where one means
 * something. Over the spec's own metric, {@code coverage_by_article}.
 */
class MetricDecisionEvidenceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Reads a payload as a webhook does: every number as written, so 8.00 keeps its decimals. */
    private static final ObjectMapper READ = new ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private static final Instant AS_OF = Instant.parse("2026-11-28T09:00:00Z");
    private static final Instant COMPUTED_AT = Instant.parse("2026-11-28T09:01:12Z");
    private static final StoredMetric VERSION_6 =
        new StoredMetric(METRIC, "stock_level", "supply", null, "valid", null, 6, COVERAGE, true);

    private static Map<String, Object> point() {
        Map<String, Object> p = new HashMap<>();
        p.put("article", "A-1042");
        p.put("warehouse", "LYON");
        p.put("stock_qty", new BigDecimal("40"));
        p.put("daily_sales", new BigDecimal("5"));
        p.put("coverage_days", new BigDecimal("8"));
        p.put("last_count", "2026-11-20");
        p.put("abc_class", "A");
        p.put(MetricCompiler.DISPUTED_COLUMN, 0L);
        return p;
    }

    /**
     * The evidence of an entry of {@code point} into {@code when}, at generation 417, last outside at 416: as the
     * payload writes it, read back as a webhook reads it. The Process fits the metric as the apply door checks it.
     */
    private static JsonNode evidence(List<String> when, Map<String, Object> point, Instant asOf) {
        return evidence(COVERAGE, when, point, asOf);
    }

    private static JsonNode evidence(String metric, List<String> when, Map<String, Object> point, Instant asOf) {
        StoredProcess p = process("supply", when, "{article}", List.of());
        Fits f = (Fits) MetricProcessFit.fit(VERSION_6, validated(metric), p, scope -> true);
        Change.Enter e = new Change.Enter(WatchSubject.of(MetricColumns.keys(f.v()), point), point, 416);
        try {
            return READ.readTree(JSON.writeValueAsString(MetricDecisionEvidence.of(f, p, 417, asOf, COMPUTED_AT, e)));
        } catch (JsonProcessingException x) {
            throw new AssertionError(x);
        }
    }

    private static JsonNode evidence(List<String> when) {
        return evidence(when, point(), AS_OF);
    }

    /** What the Ask cites for {@code column}: a measure's definition, an across column's entry and meaning. */
    private static String cited(String column) throws JsonProcessingException {
        StoredCitation citation = StoredCitation.parse(METRIC,
            JSON.writeValueAsString(MetricCompiler.citation(validated(COVERAGE).get())));
        for (StoredCitation.Measure m : citation.measures()) if (m.column().equals(column)) return m.definition();
        for (AcrossEntry entry : citation.across())
            for (CitedColumn c : entry.columns()) if (c.column().equals(column)) return c.words(entry.definition());
        throw new AssertionError("no citation for " + column);
    }

    /** #2225: the group's keys in the metric's by order — an order jsonb would not keep (it sorts keys by length). */
    @Test
    void the_group_keys_in_by_order() {
        JsonNode m = evidence(COVERAGE.replace("by: [article, warehouse]", "by: [warehouse, article]"),
            List.of("coverage_days < 15"), point(), AS_OF).path("metric");
        assertThat(m.path("by").toString()).isEqualTo("[\"warehouse\",\"article\"]");
    }

    /**
     * #2222: what this class writes, the inbox's reading reads back — one contract across two packages, pinned here
     * so a key renamed on one side cannot silently drop every reading.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"coverage_days < 15|>=|8", "abc_class=A|not_equal|A", "stock_qty > {daily_sales}|<=|40"})
    void the_evidence_reads_back_as_a_reading(String when, String end, String value) {
        ObjectNode reading = DecisionReading.of(evidence(List.of(when)).toString());
        assertThat(reading).isNotNull();
        JsonNode c = reading.get("conditions").get(0);
        assertThat(c.get("endOperator").asText()).isEqualTo(end);
        assertThat(c.get("value").asText()).isEqualTo(value);
    }

    /** The Ask cites a formula by its operands' names; a decision unfolds it into one definition (#2303). */
    private static final String COVERAGE_UNFOLDED = "formula(stock_qty / daily_sales); stock_qty = sum(on_hand); "
        + "daily_sales = avg(daily_out); over: where status=active, by article, warehouse";

    @Test
    void the_spec_example() throws Exception {   // spec §11, verbatim except definition: unfolded (#2303)
        JsonNode ev = evidence(List.of("coverage_days < 15"));
        assertThat(ev).isEqualTo(READ.readTree("""
            {"metric": {"name": "coverage_by_article", "by": ["article", "warehouse"],
                        "title": "Couverture par article", "definition_version": 6,
                        "generation": 417, "as_of": "2026-11-28T09:00:00Z", "computed_at": "2026-11-28T09:01:12Z"},
             "subject": {"article": "A-1042", "warehouse": "LYON"},
             "condition": ["coverage_days < 15"],
             "values": [{"column": "coverage_days", "value": 8, "unit": "d", "definition": %s}],
             "margin": {"column": "coverage_days", "operator": "<", "threshold": 15, "value": 8, "distance_inside": 7},
             "entered_since": {"last_outside_generation": 416},
             "disputed": 0, "scope": "supply"}""".formatted(JSON.writeValueAsString(COVERAGE_UNFOLDED))));
        assertThat(ev.fieldNames()).toIterable().containsExactly("metric", "subject", "condition", "values", "margin",
            "entered_since", "disputed", "scope");
    }

    @ParameterizedTest
    @CsvSource({"coverage_days > 5, 8, >, 5, 3", "coverage_days <= 8, 8, <=, 8, 0",
                "coverage_days >= 8, 8.00, >=, 8, 0", "coverage_days <= 8, 8.000000, <=, 8, 0",
                "coverage_days >= 8, 8.0000000, >=, 8, 0", "coverage_days < 15.5, 8, <, 15.5, 7.5",
                "coverage_days > 4500, 5090.00, >, 4500, 590.00", "coverage_days > 1e2, 5090.00, >, 100, 4990.00",
                "coverage_days < 1.5E+1, 8, <, 15, 7"})
    void margin_measures_the_distance_inside(String when, String value, String op, String threshold, String distance) {
        Map<String, Object> p = point();
        p.put("coverage_days", new BigDecimal(value));
        JsonNode margin = evidence(List.of(when), p, AS_OF).path("margin");
        assertThat(margin.path("column").asText()).isEqualTo("coverage_days");
        assertThat(margin.path("operator").asText()).isEqualTo(op);
        assertThat(margin.path("threshold").asText()).isEqualTo(threshold);
        assertThat(margin.path("value").asText()).as("its scale kept").isEqualTo(value);
        assertThat(margin.path("distance_inside").asText()).as("a zero is a plain 0; a non-zero keeps its scale")
            .isEqualTo(distance);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc_class=A", "coverage_days = 8", "warehouse~LY", "coverage_days < 15|warehouse=LYON",
                            "coverage_days < {stock_qty}", "last_count < 2026-12-01", "coverage_days > 1e-9999",
                            "coverage_days < 1e9999"})
    void no_margin_without_one_ordering_filter_against_a_number(String when) {
        assertThat(evidence(Arrays.asList(when.split("\\|"))).has("margin")).isFalse();
    }

    /** _disputed is a count the point holds as a whole number: one ordering against a number measures it too. */
    @Test
    void a_margin_on_the_disputed_count() {
        Map<String, Object> p = point();
        p.put(MetricCompiler.DISPUTED_COLUMN, 3L);
        JsonNode margin = evidence(List.of("_disputed > 0"), p, AS_OF).path("margin");
        assertThat(margin.path("value").asText()).isEqualTo("3");
        assertThat(margin.path("distance_inside").asText()).isEqualTo("3");
    }

    @Test
    void values_hold_each_column_the_condition_reads_once_in_order() {
        JsonNode values = evidence(List.of("coverage_days < {stock_qty}", "coverage_days > 1", "warehouse=LYON"))
            .path("values");
        assertThat(values.findValuesAsText("column")).containsExactly("coverage_days", "stock_qty", "warehouse");
        assertThat(values.get(1).path("value").decimalValue()).isEqualByComparingTo("40");
        assertThat(values.get(1).path("unit").asText()).isEqualTo("u");
        JsonNode warehouse = values.get(2);
        assertThat(warehouse.path("value").asText()).isEqualTo("LYON");
        assertThat(warehouse.path("unit").isNull()).as("unit: null, the key present").isTrue();
        assertThat(warehouse.path("definition").isNull()).as("definition: null, the key present").isTrue();
    }

    /**
     * #2305: a decision cites every figure it shows — the condition's columns, then its message's, then its declared
     * fields', each once, with its unit and definition. The group's keys stay in the subject; the condition and the
     * margin keep reading the condition only.
     */
    @Test
    void values_hold_what_the_message_and_the_fields_show() throws Exception {
        StoredProcess p = process("supply", List.of("coverage_days < 15"),
            "{article} à {warehouse} : {coverage_days} j, compté le {last_count}, {stock_qty} u",
            List.of("daily_sales", "stock_qty", "warehouse"));
        Fits f = (Fits) MetricProcessFit.fit(VERSION_6, validated(COVERAGE), p, scope -> true);
        Change.Enter e = new Change.Enter(WatchSubject.of(MetricColumns.keys(f.v()), point()), point(), 416);
        JsonNode ev = READ.readTree(JSON.writeValueAsString(MetricDecisionEvidence.of(f, p, 417, AS_OF, COMPUTED_AT, e)));

        JsonNode values = ev.path("values");
        assertThat(values.findValuesAsText("column"))
            .containsExactly("coverage_days", "last_count", "stock_qty", "daily_sales");
        assertThat(values.get(0).path("definition").asText()).isEqualTo(COVERAGE_UNFOLDED);
        assertThat(values.get(1).path("value").asText()).isEqualTo("2026-11-20");
        assertThat(values.get(1).path("definition").asText()).isEqualTo(cited("last_count"));
        assertThat(values.get(2).path("unit").asText()).isEqualTo("u");
        assertThat(ev.path("condition").toString()).isEqualTo("[\"coverage_days < 15\"]");
        assertThat(ev.path("margin").path("column").asText()).isEqualTo("coverage_days");
        assertThat(ev.path("subject").path("warehouse").asText()).isEqualTo("LYON");
    }

    /** The disputed count a message shows is the evidence's own {@code disputed}: not repeated in {@code values}. */
    @Test
    void the_disputed_count_the_message_shows_stays_in_disputed() throws Exception {
        StoredProcess p = process("supply", List.of("coverage_days < 15"), "{article} : {_disputed} contestée(s)",
            List.of("_disputed"));
        Fits f = (Fits) MetricProcessFit.fit(VERSION_6, validated(COVERAGE), p, scope -> true);
        Change.Enter e = new Change.Enter(WatchSubject.of(MetricColumns.keys(f.v()), point()), point(), 416);
        JsonNode ev = READ.readTree(JSON.writeValueAsString(MetricDecisionEvidence.of(f, p, 417, AS_OF, COMPUTED_AT, e)));
        assertThat(ev.path("values").findValuesAsText("column")).containsExactly("coverage_days");
        assertThat(ev.path("disputed").asInt()).isZero();
    }

    @Test
    void a_class_cites_its_cut_as_the_ask_does() throws Exception {
        assertThat(evidence(List.of("abc_class=A")).path("values")).isEqualTo(READ.readTree(
            "[{\"column\": \"abc_class\", \"value\": \"A\", \"unit\": null, \"definition\": "
                + JSON.writeValueAsString(cited("abc_class")) + "}]"));
    }

    @Test
    void the_subject_is_whole() {
        String article = "A-\"é" + "x".repeat(300);
        Map<String, Object> p = point();
        p.put("article", article);
        JsonNode subject = evidence(List.of("coverage_days < 15"), p, AS_OF).path("subject");
        assertThat(subject.path("article").asText()).isEqualTo(article);
        assertThat(subject.fieldNames()).toIterable().containsExactly("article", "warehouse");
    }

    @Test
    void disputed_and_an_unknown_as_of() {
        Map<String, Object> p = point();
        p.put(MetricCompiler.DISPUTED_COLUMN, 2L);
        JsonNode ev = evidence(List.of("coverage_days < 15"), p, null);
        assertThat(ev.path("disputed").asLong()).isEqualTo(2);
        assertThat(ev.path("metric").path("as_of").isNull()).as("as_of: null, the key present").isTrue();
    }
}
