package io.lumnik.hub.process.watch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2211: two generations compare when who is observed and what being inside means did not change (spec §10). A change
 * anywhere the condition depends on resets the watch and says which part; an identical redeploy keeps it.
 */
class WatchFingerprintTest {

    static final String COVERAGE = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: coverage_by_article
        spec:
          scope: supply
          title: Couverture par article
          source: { entity: stock_level }
          where: [status=active]
          by: [article, warehouse]
          measures:
            stock_qty:     { sum: on_hand, unit: u }
            daily_sales:   { avg: daily_out, unit: u }
            coverage_days: { formula: stock_qty / daily_sales, unit: d }
            last_count:    { max: counted_on }
          across:
            within: [warehouse]
            abc_class: { preset: abc, of: stock_qty }
        """;

    private static final Map<String, String> TYPES = Map.of("article", "text", "warehouse", "text", "status", "text",
        "on_hand", "numeric", "daily_out", "numeric", "counted_on", "date");

    private static final ObjectMapper JSON = new ObjectMapper();

    private static EntityColumns entity(Map<String, String> types) {
        return entity("stock_level", types);
    }

    private static EntityColumns entity(String name, Map<String, String> types) {
        return new EntityColumns(name, Set.of("supply"), types, Map.of(), Set.of(), null);
    }

    private static Map<String, String> retyped(String column, String type) {
        Map<String, String> types = new HashMap<>(TYPES);
        types.put(column, type);
        return types;
    }

    static List<ViewFilter> when(String... raw) {
        return Stream.of(raw).map(ViewFilter::parseProcessCondition).toList();
    }

    /** The fixture with one piece of text replaced; the piece must be there, or the test would compare nothing. */
    private static String variant(String from, String to) {
        assertThat(COVERAGE).contains(from);
        return COVERAGE.replace(from, to);
    }

    static WatchFingerprint fingerprint(String yaml, List<ViewFilter> when) {
        return fingerprint(yaml, TYPES, when);
    }

    private static WatchFingerprint fingerprint(String yaml, Map<String, String> types, List<ViewFilter> when) {
        return WatchFingerprint.of(MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), entity(types)),
            when);
    }

    private static final List<ViewFilter> LOW = when("coverage_days < 15");

    private static String change(String before, String after, List<ViewFilter> when) {
        return fingerprint(after, when).change(fingerprint(before, when));
    }

    @Test
    void an_identical_metric_compares() {
        WatchFingerprint first = fingerprint(COVERAGE, LOW);
        WatchFingerprint again = fingerprint(COVERAGE, LOW);
        assertThat(again.change(first)).isNull();
        assertThat(again).isEqualTo(first);
    }

    @Test
    void what_the_condition_does_not_read_is_left_out() {
        String other = variant("title: Couverture par article", "title: Couverture")
            .replace("{ formula: stock_qty / daily_sales, unit: d }", "{ formula: stock_qty / daily_sales, unit: j }")
            .replace("{ max: counted_on }", "{ min: counted_on }");
        assertThat(change(COVERAGE, other, LOW)).isNull();
    }

    @Test
    void where_changes_the_definition() {
        assertThat(change(COVERAGE, variant("[status=active]", "[status=open]"), LOW))
            .isEqualTo("the definition of coverage_days changed");
    }

    @Test
    void an_operand_measure_is_followed() {
        assertThat(change(COVERAGE, variant("{ avg: daily_out, unit: u }", "{ avg: on_hand, unit: u }"), LOW))
            .isEqualTo("the definition of daily_sales changed");
    }

    @Test
    void a_class_follows_its_measure() {
        assertThat(change(COVERAGE, variant("{ sum: on_hand, unit: u }", "{ sum: daily_out, unit: u }"),
            when("abc_class = A"))).isEqualTo("the definition of stock_qty changed");
    }

    @Test
    void labels_change_the_class() {
        String xyz = variant("{ preset: abc, of: stock_qty }",
            "{ pareto: stock_qty, bounds: [80, 95], labels: [X, Y, Z] }");
        assertThat(change(COVERAGE, xyz, when("abc_class = X"))).isEqualTo("the definition of abc_class changed");
    }

    @Test
    void a_kind_change_resets() {
        List<ViewFilter> counted = when("last_count >= 1");
        WatchFingerprint date = fingerprint(COVERAGE, counted);
        WatchFingerprint number = fingerprint(variant("{ max: counted_on }", "{ max: counted_on, unit: d }"),
            retyped("counted_on", "numeric"), counted);
        assertThat(number.change(date)).isEqualTo("the kind of last_count changed");
    }

    @Test
    void a_widened_column_compares() {
        assertThat(fingerprint(COVERAGE, retyped("on_hand", "numeric"), LOW)
            .change(fingerprint(COVERAGE, retyped("on_hand", "integer"), LOW))).isNull();
    }

    @Test
    void the_condition_is_normalised() {
        assertThat(fingerprint(COVERAGE, when("coverage_days < 15", "warehouse = LYON"))
            .change(fingerprint(COVERAGE, when("warehouse = LYON", "coverage_days < 15")))).isNull();
        assertThat(fingerprint(COVERAGE, when("coverage_days < 10")).change(fingerprint(COVERAGE, LOW)))
            .isEqualTo("the condition changed");
    }

    /** A Process re-applied onto another metric of the same shape observes other groups: never compared (review). */
    @Test
    void another_metric_is_another_watch() {
        assertThat(change(COVERAGE, variant("name: coverage_by_article", "name: coverage_by_item"), LOW))
            .isEqualTo("the watched metric changed");
    }

    /** The same columns over another entity are other numbers: a new baseline, not a flood of entries (review). */
    @Test
    void another_source_is_another_definition() {
        WatchFingerprint archive = WatchFingerprint.of(MetricValidator.validate(MetricManifestParser.INSTANCE.parse(
            variant("source: { entity: stock_level }", "source: { entity: stock_level_archive }")),
            entity("stock_level_archive", TYPES)), LOW);
        assertThat(archive.change(fingerprint(COVERAGE, LOW))).isEqualTo("the source of the metric changed");
    }

    /** A number compared by value is written by value: 15.0 is 15; a text key keeps its text, 01 is not 1 (review). */
    @Test
    void a_number_compared_by_value_is_written_by_value() {
        assertThat(fingerprint(COVERAGE, when("coverage_days < 15.0"))
            .change(fingerprint(COVERAGE, LOW))).isNull();
        assertThat(fingerprint(COVERAGE, when("coverage_days = 8.00"))
            .change(fingerprint(COVERAGE, when("coverage_days = 8")))).isNull();
        assertThat(fingerprint(COVERAGE, when("warehouse = 01"))
            .change(fingerprint(COVERAGE, when("warehouse = 1")))).isEqualTo("the condition changed");
    }

    @Test
    void the_keys_in_their_order() {
        assertThat(change(COVERAGE, variant("by: [article, warehouse]", "by: [warehouse, article]"), LOW))
            .isEqualTo("the keys of the metric changed");
    }

    @Test
    void the_within_partition() {
        // one population: within is omitted, never empty (the parser's rule)
        assertThat(change(COVERAGE, variant("    within: [warehouse]\n", ""), LOW))
            .isEqualTo("the within partition changed");
    }

    @Test
    void a_column_operand_is_read() {
        assertThat(fingerprint(COVERAGE, when("stock_qty < {daily_sales}")).json().get("columns").has("daily_sales"))
            .isTrue();
        assertThat(fingerprint(COVERAGE, when("stock_qty < {daily_sales}")).json().get("columns").has("stock_qty"))
            .isTrue();
    }

    /** jsonb hands the document back with its object keys reordered: it must still compare, or a restart resets. */
    @Test
    void a_stored_fingerprint_compares() throws Exception {
        WatchFingerprint f = fingerprint(COVERAGE, when("abc_class = A", "coverage_days < 15"));
        assertThat(WatchFingerprint.parse(f.text())).isEqualTo(f);
        String sorted = JSON.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .writeValueAsString(JSON.readValue(f.text(), Map.class));
        assertThat(sorted).isNotEqualTo(f.text());
        assertThat(WatchFingerprint.parse(sorted)).isEqualTo(f);
        assertThat(WatchFingerprint.parse(sorted).change(f)).isNull();
    }

    /** #2248: a condition over an over_time column depends on its rule: another horizon is another baseline. */
    @Test
    void an_over_time_column_is_fingerprinted_by_its_rule() {
        String series = COVERAGE.replace("  where: [status=active]\n", "  materialize: true\n  where: [status=active]\n")
            + "  over_time:\n    demande: { of: stock_qty, period: { week: counted_on }, horizon: 8 }\n";
        List<ViewFilter> erratic = when("demande_stddev > 5");
        JsonNode column = fingerprint(series, erratic).json().path("columns").path("demande_stddev");
        assertThat(column.path("kind").asText()).isEqualTo("number");
        assertThat(column.path("definition").asText()).startsWith("series of stock_qty by week of counted_on");
        assertThat(fingerprint(series.replace("horizon: 8", "horizon: 12"), erratic).change(fingerprint(series, erratic)))
            .isNotNull();
    }
}
