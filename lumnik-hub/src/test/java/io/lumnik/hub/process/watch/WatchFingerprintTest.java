package io.lumnik.hub.process.watch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.process.BandTable;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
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
            rule(when), List.of());
    }

    /** A {@code when} Process's rule over {@code when}, already parsed: all its fingerprint reads. */
    private static Rule rule(List<ViewFilter> when) {
        return new Rule(null, when, List.of(when),
            new BandTable(List.of(new BandTable.Band(null, List.of(), null, List.of())), null, BandTable.Descent.SILENT));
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
            entity("stock_level_archive", TYPES)), rule(LOW), List.of());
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

    /**
     * #2304: a condition over every column of a periods entry is fingerprinted by the entry's rule, never a date: the
     * bounds are each generation's values, so a new period, which moves them, never changes the fingerprint. Another
     * period is another rule.
     */
    @Test
    void aPeriodsDefinitionHoldsNoDate() {
        String quarter = COVERAGE.replace("  where: [status=active]\n", "  materialize: true\n  where: [status=active]\n")
            + """
              periods:
                trimestre:
                  on: counted_on
                  period: quarter
                  compare: to_date
                  measures: [stock_qty]
                  formulas:
                    ecart: { formula: "stock_qty_current - stock_qty_previous", unit: u }
            """;
        List<ViewFilter> every = when("trimestre_stock_qty_current < {trimestre_stock_qty_previous}",
            "trimestre_ecart < 0", "trimestre_current_start >= 2026-01-01", "trimestre_current_end >= 2026-01-01",
            "trimestre_previous_start >= 2026-01-01", "trimestre_previous_end >= 2026-01-01", "trimestre_days >= 20",
            "trimestre_coverage_as_of >= 2026-01-01");
        JsonNode columns = fingerprint(quarter, every).json().path("columns");
        assertThat(columns.path("trimestre_current_start").path("kind").asText()).isEqualTo("date");
        assertThat(columns.path("trimestre_days").path("kind").asText()).isEqualTo("number");
        assertThat(columns.path("trimestre_ecart").path("definition").asText()).startsWith("formula(");
        assertThat(columns.toString()).as("the rule, never a date").doesNotContainPattern("\\d{4}-\\d{2}-\\d{2}")
            .contains("the quarter to date against the previous quarter to the same day (UTC)");
        assertThat(fingerprint(quarter.replace("period: quarter", "period: month"), every)
            .change(fingerprint(quarter, every))).isNotNull();
    }

    // ── #2301 PR 2: a table of bands on a metric ─

    private static final Validated V = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(COVERAGE),
        entity(TYPES));

    /** What every fingerprint of {@link #COVERAGE} over coverage_days and abc_class starts with, as written today. */
    private static final String HEAD = "{\"metric\":\"coverage_by_article\",\"source\":\"stock_level\","
        + "\"keys\":[\"article\",\"warehouse\"],\"within\":[\"warehouse\"],\"columns\":{"
        + "\"coverage_days\":{\"kind\":\"number\","
        + "\"definition\":\"formula(stock_qty / daily_sales) where status=active, by article, warehouse\"},"
        + "\"abc_class\":{\"kind\":\"label\",\"definition\":\"pareto(stock_qty, bounds [80, 95], labels [A, B, C]) "
        + "within warehouse, prior mass, null and ≤ 0 unclassified\",\"labels\":[\"A\",\"B\",\"C\"]},"
        + "\"stock_qty\":{\"kind\":\"number\",\"definition\":\"sum(on_hand) where status=active, by article, warehouse\"},"
        + "\"daily_sales\":{\"kind\":\"number\","
        + "\"definition\":\"avg(daily_out) where status=active, by article, warehouse\"}}";

    private static Rule whenRule(String... when) {
        return Rule.of(new StoredProcess("low-coverage", "supply", null, List.of(when), "decision.low-coverage",
            "{article}", List.of(), null, true, "coverage_by_article", 0));
    }

    private static BandTable.Band band(String name, String message, String... when) {
        return new BandTable.Band(name, List.of(when), message, List.of());
    }

    private static Rule tableRule(BandTable.Descent descent, String otherwise, BandTable.Band... bands) {
        return Rule.of(new StoredProcess("low-coverage", "supply", null, null, "decision.low-coverage", null,
            List.of(), null, true, "coverage_by_article", 0, null,
            new BandTable(List.of(bands), new BandTable.Band(otherwise, List.of(), null, List.of()), descent)));
    }

    private static final BandTable.Band CRITICAL = band("critique", "{article} critique", "coverage_days < 5");
    private static final BandTable.Band LOW_A = band("bas", "{article} bas", "coverage_days < 15", "abc_class = A");

    private static WatchFingerprint table(String otherwise, BandTable.Band... bands) {
        return WatchFingerprint.of(V, tableRule(BandTable.Descent.SILENT, otherwise, bands), List.of());
    }

    /** A {@code when} Process's document, byte for byte as the code before tables wrote it: no watch re-baselines. */
    @Test
    void aWhenProcessFingerprintIsUnchanged() {
        assertThat(WatchFingerprint.of(V, whenRule("coverage_days < 15", "abc_class = A"), List.of()).text()).isEqualTo(HEAD
            + ",\"condition\":[\"abc_class = A\",\"coverage_days < 15\"]}");
    }

    @Test
    void aTableFingerprintListsItsBandsInOrder() {
        assertThat(table("ok", CRITICAL, LOW_A).text()).isEqualTo(HEAD
            + ",\"bands\":[{\"name\":\"critique\",\"condition\":[\"coverage_days < 5\"]},"
            + "{\"name\":\"bas\",\"condition\":[\"abc_class = A\",\"coverage_days < 15\"]}],\"default\":\"ok\"}");
    }

    @Test
    void renamingOrReorderingBandsIsTheBandsChanged() {
        WatchFingerprint base = table("ok", CRITICAL, LOW_A);
        assertThat(table("ok", LOW_A, CRITICAL).change(base)).isEqualTo("the bands changed");
        assertThat(table("ok", band("rouge", "{article} critique", "coverage_days < 5"), LOW_A).change(base))
            .isEqualTo("the bands changed");
        assertThat(table("ok", band("critique", "{article} critique", "coverage_days < 4"), LOW_A).change(base))
            .isEqualTo("the bands changed");
        assertThat(table("ok", CRITICAL, LOW_A).change(base)).isNull();
    }

    @Test
    void renamingTheDefaultIsTheBandsChanged() {
        assertThat(table("normal", CRITICAL, LOW_A).change(table("ok", CRITICAL, LOW_A))).isEqualTo("the bands changed");
    }

    /** A table read back from jsonb, its keys reordered, still compares. */
    @Test
    void aStoredTableFingerprintCompares() throws Exception {
        WatchFingerprint f = table("ok", CRITICAL, LOW_A);
        String sorted = JSON.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .writeValueAsString(JSON.readValue(f.text(), Map.class));
        assertThat(sorted).isNotEqualTo(f.text());
        assertThat(WatchFingerprint.parse(sorted)).isEqualTo(f);
        assertThat(WatchFingerprint.parse(sorted).change(f)).isNull();
    }

    /** The words, the fields and the descent decide what is said, not who is inside: no new baseline. */
    @Test
    void aBandMessageIsNotInTheFingerprint() {
        WatchFingerprint base = table("ok", CRITICAL, LOW_A);
        WatchFingerprint reworded = WatchFingerprint.of(V, tableRule(BandTable.Descent.DECIDE, "ok",
            new BandTable.Band("critique", List.of("coverage_days < 5"), "{article}: {stock_qty}", List.of("daily_sales")),
            band("bas", "autre", "coverage_days < 15", "abc_class = A")), List.of());
        assertThat(reworded.change(base)).isNull();
        assertThat(reworded).isEqualTo(base);
    }
}
