package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.inbox.DecisionReading;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.HeldBy;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricValidator.Validated;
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

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.UUID;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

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
    private static final ObjectMapper READ = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .build();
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
        Change.Decide e = rise(f, point, 416);
        return written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), p, 417, asOf, COMPUTED_AT,
            null, e, null, new LinkedHashMap<>()));
    }

    /** The evidence as the payload writes it, read back as a webhook reads it. */
    private static JsonNode written(Map<String, Object> evidence) {
        try {
            return READ.readTree(JSON.writeValueAsString(evidence));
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
    /** #2362: the parts it joins, in its order. */
    private static final List<String> COVERAGE_PARTS = List.of("formula(stock_qty / daily_sales)",
        "stock_qty = sum(on_hand)", "daily_sales = avg(daily_out)", "over: where status=active, by article, warehouse");

    @Test
    void the_spec_example() throws Exception {   // spec §11, verbatim except definition: unfolded (#2303), its parts (#2362)
        JsonNode ev = evidence(List.of("coverage_days < 15"));
        assertThat(ev).isEqualTo(READ.readTree("""
            {"metric": {"name": "coverage_by_article", "by": ["article", "warehouse"],
                        "title": "Couverture par article", "definition_version": 6,
                        "generation": 417, "as_of": "2026-11-28T09:00:00Z", "computed_at": "2026-11-28T09:01:12Z"},
             "subject": {"article": "A-1042", "warehouse": "LYON"},
             "condition": ["coverage_days < 15"],
             "values": [{"column": "coverage_days", "value": 8, "unit": "d", "definition": %s, "parts": %s}],
             "margin": {"column": "coverage_days", "operator": "<", "threshold": 15, "value": 8, "distance_inside": 7},
             "entered_since": {"last_outside_generation": 416},
             "disputed": 0, "scope": "supply"}""".formatted(JSON.writeValueAsString(COVERAGE_UNFOLDED),
            JSON.writeValueAsString(COVERAGE_PARTS))));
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
        Change.Decide e = rise(f, point(), 416);
        JsonNode ev = written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), p, 417, AS_OF,
            COMPUTED_AT, null, e, null, new LinkedHashMap<>()));

        JsonNode values = ev.path("values");
        assertThat(values.findValuesAsText("column"))
            .containsExactly("coverage_days", "last_count", "stock_qty", "daily_sales");
        assertThat(values.get(0).path("definition").asText()).isEqualTo(COVERAGE_UNFOLDED);
        // #2362: an unfolded formula hands its parts; a measure cited whole has none
        assertThat(strings(values.get(0).path("parts"))).isEqualTo(COVERAGE_PARTS);
        for (int i = 1; i < 4; i++) assertThat(values.get(i).has("parts")).as(values.get(i).toString()).isFalse();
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
        Change.Decide e = rise(f, point(), 416);
        JsonNode ev = written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), p, 417, AS_OF,
            COMPUTED_AT, null, e, null, new LinkedHashMap<>()));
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

    // ── periods (#2304) ──────────────────────────────────────────────────────────────────────────

    private static final EntityColumns LIGNE = new EntityColumns("ligne", Set.of("ventes"),
        Map.of("famille", "text", "montant_ht", "numeric", "date_piece", "date"), Map.of(), Set.of(), "Europe/Paris");

    /** The spec's growth shape: a family's sales, the quarter to date and the month to date against the ones before. */
    private static final String GROWTH = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: croissance
        spec:
          scope: ventes
          title: Croissance par famille
          source: { entity: ligne }
          materialize: true
          by: [famille]
          measures:
            ca: { sum: "greatest(montant_ht, 0)", unit: EUR }
          periods:
            trimestre:
              on: date_piece
              period: quarter
              compare: to_date
              measures: [ca]
              formulas:
                croissance_ca: { formula: "round((ca_current - ca_previous) / ca_previous * 100, 1)", unit: "%" }
            mois:
              on: date_piece
              period: month
              compare: to_date
              measures: [ca]
        """;

    private static final StoredMetric GROWTH_1 =
        new StoredMetric("croissance", "ligne", "ventes", null, "valid", null, 1, GROWTH, true);

    /** The decline rule: the quarter to date behind the same days of the last quarter, once it counts 20 days. */
    private static final List<String> DECLINE = List.of("trimestre_ca_current<{trimestre_ca_previous}",
        "trimestre_days>=20");

    private static final LocalDate OCTOBER = LocalDate.parse("2026-10-01");
    private static final LocalDate NOVEMBER = LocalDate.parse("2026-11-01");

    /** One family on 10 November, its coverage at 18:00 in Paris, in the zone the build's jsonb writes it in. */
    private static Map<String, Object> growthPoint() {
        Map<String, Object> p = new HashMap<>();
        p.put("famille", "Outillage");
        p.put("ca", new BigDecimal("93400.00"));
        p.put("trimestre_ca_current", new BigDecimal("41200.00"));
        p.put("trimestre_ca_previous", new BigDecimal("52900.00"));
        p.put("trimestre_croissance_ca", new BigDecimal("-22.1"));
        p.put("trimestre_current_start", "2026-10-01");
        p.put("trimestre_current_end", "2026-11-10");
        p.put("trimestre_previous_start", "2026-07-01");
        p.put("trimestre_previous_end", "2026-08-10");
        p.put("trimestre_days", new BigDecimal("40"));
        p.put("trimestre_coverage_as_of", "2026-11-10T18:00:00+01:00");
        p.put("mois_ca_current", new BigDecimal("9100.00"));
        p.put("mois_ca_previous", new BigDecimal("14800.00"));
        p.put("mois_current_start", "2026-11-01");
        p.put("mois_current_end", "2026-11-10");
        p.put("mois_previous_start", "2026-10-01");
        p.put("mois_previous_end", "2026-10-10");
        p.put("mois_days", new BigDecimal("9"));
        p.put("mois_coverage_as_of", "2026-11-10T18:00:00+01:00");
        p.put(MetricCompiler.DISPUTED_COLUMN, 0L);
        return p;
    }

    private static StoredProcess growthProcess(Roll roll, List<String> when, String message) {
        return new StoredProcess("croissance-baisse", "ventes", null, when, "decision.croissance-baisse", message,
            List.of(), null, true, "croissance", 0, roll);
    }

    /**
     * A {@code when} Process's rise from no band, last there at {@code since}: what the watch decides on an entry, into
     * its one band whatever the point holds — a test of what is cited, not of the verdict.
     */
    private static Change.Decide rise(Fits f, Map<String, Object> point, long since) {
        return new Change.Decide(WatchSubject.of(MetricColumns.keys(f.v()), point), point, RowEntry.Move.RISE,
            Optional.empty(), new RowEntry.Observed(0, List.of(ProcessRuleEvaluator.Verdict.TRUE)), since,
            Optional.of(new RowEntry.Kept(RowEntry.State.INSIDE, null)));
    }

    /** An entry into {@code p} at generation 418, last outside at {@code since}, the watch's period as given. */
    private static JsonNode growthEvidence(StoredProcess p, Map<String, Object> point, long since,
                                           Long periodGeneration, SequencedMap<String, LocalDate> periodStarted) {
        Fits f = (Fits) MetricProcessFit.fit(GROWTH_1, () -> MetricValidator.validate(
            MetricManifestParser.INSTANCE.parse(GROWTH), LIGNE), p, scope -> true);
        Change.Decide e = rise(f, point, since);
        return written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), p, 418, AS_OF, COMPUTED_AT,
            null, e, periodGeneration, periodStarted));
    }

    private static JsonNode growthEvidence(StoredProcess p, Map<String, Object> point) {
        return growthEvidence(p, point, 417, 418L, started("trimestre", OCTOBER));
    }

    /** A watch's period started with {@code entry} alone, moved forward to {@code start}. */
    private static SequencedMap<String, LocalDate> started(String entry, LocalDate start) {
        SequencedMap<String, LocalDate> started = new LinkedHashMap<>();
        started.put(entry, start);
        return started;
    }

    private static final String TO_DATE = "over date_piece, the quarter to date against the previous quarter to the "
        + "same day (Europe/Paris)";
    private static final String WINDOW = "; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), "
        + "40 complete days, coverage 2026-11-10T17:00:00Z";
    private static final String WINDOW_OBJECT = """
        {"entry": "trimestre", "current_start": "2026-10-01", "current_end": "2026-11-10",
         "previous_start": "2026-07-01", "previous_end": "2026-08-10", "days": 40,
         "coverage_as_of": "2026-11-10T17:00:00Z"}""";

    /**
     * Spec « The proof »: each periodic value is cited with its window — its static rule, then both intervals (ends
     * exclusive), the complete days and the coverage as an instant in UTC — and the same window as an object.
     */
    @Test
    void aPeriodicValueCitesItsWindow() throws Exception {
        JsonNode values = growthEvidence(growthProcess(Roll.REARM, DECLINE, "{famille}"), growthPoint())
            .path("values");
        assertThat(values.findValuesAsText("column"))
            .containsExactly("trimestre_ca_current", "trimestre_ca_previous", "trimestre_days");
        assertThat(values.findValuesAsText("definition")).containsExactly(
            "sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to date (Europe/Paris): "
                + "ca over the current window" + WINDOW,
            "sum(greatest(montant_ht, 0)), by famille; over date_piece, the previous quarter to the same day "
                + "(Europe/Paris): ca over the previous window" + WINDOW,
            TO_DATE + ": the complete days in the current window" + WINDOW);
        for (JsonNode v : values) assertThat(v.path("window")).isEqualTo(READ.readTree(WINDOW_OBJECT));
        assertThat(values.get(0).fieldNames()).toIterable()
            .containsExactly("column", "value", "unit", "definition", "window");
        assertThat(values.get(0).path("value").toString()).isEqualTo("41200.00");
        assertThat(values.get(0).path("unit").asText()).isEqualTo("EUR");
        assertThat(values.get(2).path("unit").asText()).isEqualTo("days");
    }

    /** One complete day is said in the singular; none, in the plural (the quarter's first day, its bounds written). */
    @ParameterizedTest
    @CsvSource({"1, 2026-10-02, 2026-07-02, 1 complete day", "0, 2026-10-01, 2026-07-01, 0 complete days"})
    void theDaysAreCounted(String days, String currentEnd, String previousEnd, String said) {
        Map<String, Object> p = growthPoint();
        p.put("trimestre_days", new BigDecimal(days));
        p.put("trimestre_current_end", currentEnd);
        p.put("trimestre_previous_end", previousEnd);
        JsonNode cited = growthEvidence(growthProcess(Roll.REARM, DECLINE, "{famille}"), p).path("values").get(2);
        assertThat(cited.path("definition").asText()).isEqualTo(TO_DATE + ": the complete days in the current window"
            + "; current [2026-10-01, " + currentEnd + "), previous [2026-07-01, " + previousEnd + "), " + said
            + ", coverage 2026-11-10T17:00:00Z");
    }

    /** No coverage: every column of the entry is null, so its static rule alone, and no window — never [null, null). */
    @Test
    void withoutCoverageTheRuleStandsAlone() {
        Map<String, Object> p = growthPoint();
        for (String suffix : List.of("ca_current", "ca_previous", "croissance_ca", "current_start", "current_end",
            "previous_start", "previous_end", "days", "coverage_as_of")) p.put("trimestre_" + suffix, null);
        JsonNode values = growthEvidence(growthProcess(Roll.REARM, DECLINE, "{famille}"), p).path("values");
        assertThat(values.findValuesAsText("definition")).containsExactly(
            "sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to date (Europe/Paris): "
                + "ca over the current window",
            "sum(greatest(montant_ht, 0)), by famille; over date_piece, the previous quarter to the same day "
                + "(Europe/Paris): ca over the previous window",
            TO_DATE + ": the complete days in the current window");
        for (JsonNode v : values) assertThat(v.has("window")).as(v.path("column").asText()).isFalse();
    }

    /** An entry's formula is unfolded down to its measure (#2303), its rule last, then its window. */
    @Test
    void aPeriodFormulaUnfoldsWithItsWindow() throws Exception {
        JsonNode values = growthEvidence(growthProcess(Roll.REARM, DECLINE,
            "{famille} : {trimestre_croissance_ca} %"), growthPoint()).path("values");
        JsonNode formula = values.get(3);
        assertThat(formula.path("column").asText()).isEqualTo("trimestre_croissance_ca");
        assertThat(formula.path("unit").asText()).isEqualTo("%");
        assertThat(formula.path("definition").asText()).isEqualTo(
            "formula(round(((trimestre_ca_current - trimestre_ca_previous) / trimestre_ca_previous) * 100, 1)); "
                + "trimestre_ca_current = ca over the current window; "
                + "trimestre_ca_previous = ca over the previous window; ca = sum(greatest(montant_ht, 0)); "
                + "over: by famille; " + TO_DATE + WINDOW);
        assertThat(formula.path("window")).isEqualTo(READ.readTree(WINDOW_OBJECT));
        // #2362: its parts, the entry's rule last with its window — one part: another entry whose window reads the
        // same is still said with its own rule; a side, cited whole, has none
        List<String> parts = strings(formula.path("parts"));
        assertThat(parts).startsWith("formula(round(((trimestre_ca_current - trimestre_ca_previous) / "
            + "trimestre_ca_previous) * 100, 1))", "trimestre_ca_current = ca over the current window")
            .endsWith("over: by famille", TO_DATE + WINDOW);
        assertThat(String.join("; ", parts)).isEqualTo(formula.path("definition").asText());
        assertThat(values.get(0).has("parts")).isFalse();
    }

    /**
     * Spec « rearm »: entered at the first result of a new period, never seen outside since it started, a decision
     * cites the period it entered in — its start — never a generation of the period before.
     */
    @Test
    void aRearmedEntryCitesThePeriodStart() {
        JsonNode since = growthEvidence(growthProcess(Roll.REARM, DECLINE, "{famille}"), growthPoint())
            .path("entered_since");
        assertThat(since.toString())
            .isEqualTo("{\"period_started\":[{\"entry\":\"trimestre\",\"start\":\"2026-10-01\"}]}");
        // seen outside in the new period, at 418 or later: that generation, as any entry
        assertThat(growthEvidence(growthProcess(Roll.REARM, DECLINE, "{famille}"), growthPoint(), 420, 418L,
            started("trimestre", OCTOBER)).path("entered_since").toString())
            .isEqualTo("{\"last_outside_generation\":420}");
        assertThat(growthEvidence(growthProcess(Roll.REARM, DECLINE, "{famille}"), growthPoint(), 418, 418L,
            started("trimestre", OCTOBER)).path("entered_since").toString())
            .isEqualTo("{\"last_outside_generation\":418}");
        // after a baseline, no entry moved: no period started
        assertThat(growthEvidence(growthProcess(Roll.REARM, DECLINE, "{famille}"), growthPoint(), 417, 418L,
            new LinkedHashMap<>()).path("entered_since").toString()).isEqualTo("{\"last_outside_generation\":417}");
    }

    /** With the month rolled alone, a rearmed decision cites the month only, though the Process reads the quarter. */
    @Test
    void aRearmCitesOnlyTheEntryThatRolled() {
        StoredProcess p = growthProcess(Roll.REARM, List.of("mois_ca_current<{mois_ca_previous}",
            "trimestre_days>=20"), "{famille}");
        assertThat(growthEvidence(p, growthPoint(), 417, 418L, started("mois", NOVEMBER)).path("entered_since")
            .toString()).isEqualTo("{\"period_started\":[{\"entry\":\"mois\",\"start\":\"2026-11-01\"}]}");
    }

    /**
     * What rolled, as the watch stores it — every entry that moved forward at the period's generation, in the watch's
     * order — whatever the Process reads now: it states what reset the subject.
     */
    @Test
    void aPeriodStartedIsCitedAsTheWatchStoresIt() {
        StoredProcess p = growthProcess(Roll.REARM, List.of("trimestre_days>=20", "mois_ca_current<{mois_ca_previous}"),
            "{famille}");
        SequencedMap<String, LocalDate> stored = new LinkedHashMap<>();
        stored.put("mois", NOVEMBER);
        stored.put("trimestre", OCTOBER);
        assertThat(growthEvidence(p, growthPoint(), 417, 418L, stored).path("entered_since").toString())
            .isEqualTo("{\"period_started\":[{\"entry\":\"mois\",\"start\":\"2026-11-01\"},"
                + "{\"entry\":\"trimestre\",\"start\":\"2026-10-01\"}]}");
    }

    /**
     * Code review: a rearm on the quarter at 417; the message re-applied without the quarter keeps the watch (no
     * change of fingerprint), so the Process now reads the month alone; a subject unknown at 417, bridged, enters at
     * 418. It was reset by the quarter's roll: the decision cites that start, never "outside at 416", a result of the
     * period before, which the rearm wiped.
     */
    @Test
    void aRearmCitesWhatRolledThoughTheProcessReadsItNoMore() {
        StoredProcess monthOnly = growthProcess(Roll.REARM, List.of("mois_ca_current<{mois_ca_previous}"), "{famille}");
        assertThat(growthEvidence(monthOnly, growthPoint(), 416, 417L, started("trimestre", OCTOBER))
            .path("entered_since").toString())
            .isEqualTo("{\"period_started\":[{\"entry\":\"trimestre\",\"start\":\"2026-10-01\"}]}");
        // seen outside since that roll: the generation it was last outside, as any entry
        assertThat(growthEvidence(monthOnly, growthPoint(), 417, 417L, started("trimestre", OCTOBER))
            .path("entered_since").toString()).isEqualTo("{\"last_outside_generation\":417}");
    }

    /**
     * The real-model lane's growth decision ({@code DecisionExplanationClosedIT}, {@code growth-window.json}) is this
     * evidence as written — its keys in jsonb's order, its head aside — so the model is replayed on what the hub sends.
     */
    @Test
    void theRealModelsGrowthFixtureIsWhatTheEvidenceWrites() throws Exception {
        JsonNode fixture;
        try (InputStream in = MetricDecisionEvidenceTest.class.getResourceAsStream(
            "/inbox/explanation/growth-window.json")) {
            fixture = READ.readTree(in).path("evidence");
        }
        JsonNode written = growthEvidence(growthProcess(Roll.REARM, DECLINE,
            "{famille} : CA du trimestre {trimestre_ca_current} EUR contre {trimestre_ca_previous} EUR "
                + "({trimestre_croissance_ca} %)"), growthPoint());
        for (String field : List.of("subject", "condition", "values", "entered_since", "disputed", "scope"))
            assertThat(fixture.path(field)).as(field).isEqualTo(written.path(field));
        assertThat(fixture.path("metric").path("by")).isEqualTo(written.path("metric").path("by"));
    }

    /**
     * The same, for the threshold rule (the spec's recommended coverage with a number): its fixture
     * ({@code growth-threshold.json}) is what the evidence writes for {@code trimestre_croissance_ca<-10} and
     * {@code trimestre_days>=20}, the days cited with their unit.
     */
    @Test
    void theRealModelsThresholdFixtureIsWhatTheEvidenceWrites() throws Exception {
        JsonNode fixture;
        try (InputStream in = MetricDecisionEvidenceTest.class.getResourceAsStream(
            "/inbox/explanation/growth-threshold.json")) {
            fixture = READ.readTree(in).path("evidence");
        }
        JsonNode written = growthEvidence(growthProcess(Roll.REARM,
            List.of("trimestre_croissance_ca<-10", "trimestre_days>=20"), "{famille}"), growthPoint());
        for (String field : List.of("subject", "condition", "values", "entered_since", "disputed", "scope"))
            assertThat(fixture.path(field)).as(field).isEqualTo(written.path(field));
        assertThat(fixture.path("metric").path("by")).isEqualTo(written.path("metric").path("by"));
    }

    /** {@code continue}: the state crosses the period: an entry is one as any other, its last outside generation. */
    @Test
    void continueCitesTheLastOutsideGeneration() {
        assertThat(growthEvidence(growthProcess(Roll.CONTINUE, DECLINE, "{famille}"), growthPoint())
            .path("entered_since").toString()).isEqualTo("{\"last_outside_generation\":417}");
    }

    // ── #2362: the lab replay's decision ─────────────────────────────────────────────────────────

    /** class-a-part-falls-below-cover's metric: three formulas, each over the one before, and a class. */
    private static final String REPLAY = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: couverture_a
        spec:
          scope: achats
          title: Couverture et classe ABC des articles
          source: { entity: stock_a }
          materialize: true
          by: [fournisseur, article, libelle]
          measures:
            stock:            { sum: stock, unit: u }
            conso:            { sum: conso_jour, unit: u }
            valeur:           { sum: valeur_12m, unit: EUR }
            couverture:       { formula: "round(stock / conso, 1)", unit: j }
            jours_sous_seuil: { formula: "greatest(15 - couverture, 0)", unit: j }
            manque_unites:    { formula: "round(jours_sous_seuil * conso, 0)", unit: u }
          across:
            classe: { preset: abc, of: valeur }
        """;

    private static final EntityColumns STOCK_A = new EntityColumns("stock_a", Set.of("achats"),
        Map.of("fournisseur", "text", "article", "text", "libelle", "text", "stock", "numeric", "conso_jour", "numeric",
            "valeur_12m", "numeric"), Map.of(), Set.of(), null);

    /**
     * What the app's « Pourquoi » de-duplicates (inbox.test.mjs, « each part of a definition is shown once »): the
     * replay's reading hands these parts, in this order; the class is cited whole.
     */
    @Test
    void theReplaysReadingHandsEachFormulasParts() {
        StoredProcess p = new StoredProcess("article-a-sous-seuil", "achats", null,
            List.of("classe = A", "jours_sous_seuil > 0"), "decision.article-a-sous-seuil",
            "{article} ({libelle}), {fournisseur} : {couverture} jours de stock, {jours_sous_seuil} jours et "
                + "{manque_unites} unités sous le seuil", List.of(), null, true, "couverture_a", 0);
        Fits f = (Fits) MetricProcessFit.fit(new StoredMetric("couverture_a", "stock_a", "achats", null, "valid", null,
            1, REPLAY, true), () -> MetricValidator.validate(MetricManifestParser.INSTANCE.parse(REPLAY), STOCK_A), p,
            scope -> true);
        Map<String, Object> point = new HashMap<>(Map.of("fournisseur", "FOURN-A", "article", "R39006000",
            "libelle", "Joint de corps de pompe", "stock", new BigDecimal("54"), "conso", new BigDecimal("6"),
            "valeur", new BigDecimal("1000"), "couverture", new BigDecimal("9.0"),
            "jours_sous_seuil", new BigDecimal("6.0"), "manque_unites", new BigDecimal("72"), "classe", "A"));
        point.put(MetricCompiler.DISPUTED_COLUMN, 0L);
        ObjectNode reading = DecisionReading.of(written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()),
            p, 185, AS_OF, COMPUTED_AT, null, rise(f, point, 184), null, new LinkedHashMap<>())).toString());

        String rows = "over: by fournisseur, article, libelle";
        assertThat(reading.path("conditions").get(0).has("parts")).as("a class is cited whole").isFalse();
        assertThat(strings(reading.path("conditions").get(1).path("parts"))).containsExactly(
            "formula(greatest(15 - couverture, 0))", "couverture = formula(round(stock / conso, 1))",
            "stock = sum(stock)", "conso = sum(conso_jour)", rows);
        JsonNode cited = reading.path("cited");
        assertThat(cited.findValuesAsText("column")).containsExactly("couverture", "manque_unites");
        assertThat(strings(cited.get(0).path("parts"))).containsExactly("formula(round(stock / conso, 1))",
            "stock = sum(stock)", "conso = sum(conso_jour)", rows);
        assertThat(strings(cited.get(1).path("parts"))).containsExactly("formula(round(jours_sous_seuil * conso, 0))",
            "jours_sous_seuil = formula(greatest(15 - couverture, 0))", "conso = sum(conso_jour)",
            "couverture = formula(round(stock / conso, 1))", "stock = sum(stock)", rows);
        for (JsonNode v : List.of(reading.path("conditions").get(1), cited.get(0), cited.get(1)))
            assertThat(String.join("; ", strings(v.path("parts")))).isEqualTo(v.path("definition").asText());
    }

    private static List<String> strings(JsonNode array) {
        List<String> strings = new ArrayList<>();
        array.forEach(s -> strings.add(s.asText()));
        return strings;
    }

    // ── #2301 PR 2: a table of bands ─────────────────────────────────────────────────────────────

    /** A {@code when} Process's evidence, byte for byte as before the tables: no band changed it. */
    @Test
    void aWhenEvidenceIsByteIdentical() throws Exception {
        StoredProcess p = process("supply", List.of("coverage_days < 15"), "{article}", List.of());
        Fits f = (Fits) MetricProcessFit.fit(VERSION_6, validated(COVERAGE), p, scope -> true);
        assertThat(JSON.writeValueAsString(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), p, 417,
            AS_OF, COMPUTED_AT, null, rise(f, point(), 416), null, new LinkedHashMap<>()))).isEqualTo(
            "{\"metric\":{\"name\":\"coverage_by_article\",\"title\":\"Couverture par article\","
                + "\"definition_version\":6,\"generation\":417,\"as_of\":\"2026-11-28T09:00:00Z\","
                + "\"computed_at\":\"2026-11-28T09:01:12Z\",\"by\":[\"article\",\"warehouse\"]},"
                + "\"subject\":{\"article\":\"A-1042\",\"warehouse\":\"LYON\"},"
                + "\"condition\":[\"coverage_days < 15\"],"
                + "\"values\":[{\"column\":\"coverage_days\",\"value\":8,\"unit\":\"d\",\"definition\":"
                + "\"formula(stock_qty / daily_sales); stock_qty = sum(on_hand); daily_sales = avg(daily_out); "
                + "over: where status=active, by article, warehouse\",\"parts\":[\"formula(stock_qty / daily_sales)\","
                + "\"stock_qty = sum(on_hand)\",\"daily_sales = avg(daily_out)\","
                + "\"over: where status=active, by article, warehouse\"]}],"
                + "\"margin\":{\"column\":\"coverage_days\",\"operator\":\"<\",\"threshold\":15,\"value\":8,"
                + "\"distance_inside\":7},"
                + "\"entered_since\":{\"last_outside_generation\":416},\"disputed\":0,\"scope\":\"supply\"}");
    }

    private static final BandTable.Band CRITICAL = new BandTable.Band("critique", List.of("stock_qty < 10"),
        "{article}: {coverage_days}", List.of("daily_sales"));
    private static final BandTable.Band LOW = new BandTable.Band("bas", List.of("coverage_days < 15", "abc_class = A"),
        "{article} bas", List.of());
    private static final BandTable.Band OK = new BandTable.Band("ok", List.of(), "{article} remonte",
        List.of("daily_sales"));
    private static final StoredProcess TABLE = new StoredProcess("low-coverage", "supply", null, null,
        "decision.low-coverage", null, List.of(), null, true, METRIC, 0, null,
        new BandTable(List.of(CRITICAL, LOW), OK, BandTable.Descent.DECIDE));

    /** The table's decision on {@code point}, from {@code before} (empty: no band, last there at 416). */
    private static JsonNode tableEvidence(Map<String, Object> point, Optional<RowEntry.Kept> before) {
        Fits f = (Fits) MetricProcessFit.fit(VERSION_6, validated(COVERAGE), TABLE, scope -> true);
        RowEntry.Observed now = f.rule().observe(point);
        RowEntry.Step step = RowEntry.step(before, now, f.rule().table());
        assertThat(step.decide()).as("the step decides").isTrue();
        Change.Decide d = new Change.Decide(WatchSubject.of(MetricColumns.keys(f.v()), point), point, step.move(),
            before, now, before.isEmpty() ? 416L : null, step.next());
        return written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), TABLE, 417, AS_OF,
            COMPUTED_AT, null, d, null, new LinkedHashMap<>()));
    }

    private static final Optional<RowEntry.Kept> IN_CRITICAL =
        Optional.of(new RowEntry.Kept(RowEntry.State.INSIDE, "critique"));

    /**
     * Ruling 2 and 3: a rise is explained as an entry — its condition is the reached band's lines as written, its
     * margin read on them alone (two lines: none) — never the first band's.
     */
    @Test
    void aRiseCitesTheReachedBandsLinesAsCondition() {
        JsonNode ev = tableEvidence(point(), Optional.empty());
        assertThat(ev.path("condition").toString()).isEqualTo("[\"coverage_days < 15\",\"abc_class = A\"]");
        assertThat(ev.has("margin")).as("two lines: no margin, never the first band's").isFalse();
        assertThat(ev.path("values").findValuesAsText("column")).containsExactly("coverage_days", "abc_class");
        assertThat(ev.path("entered_since").toString()).isEqualTo("{\"last_outside_generation\":416}");

        Map<String, Object> p = point();
        p.put("stock_qty", new BigDecimal("4"));
        JsonNode critical = tableEvidence(p, Optional.empty());
        assertThat(critical.path("condition").toString()).isEqualTo("[\"stock_qty < 10\"]");
        assertThat(critical.path("margin").toString()).isEqualTo("{\"column\":\"stock_qty\",\"operator\":\"<\","
            + "\"threshold\":10,\"value\":4,\"distance_inside\":6}");
        assertThat(critical.path("values").findValuesAsText("column"))
            .containsExactly("stock_qty", "coverage_days", "daily_sales");
    }

    /** Ruling 1 to 3: a descent has no condition, no margin and no « since »: its proof is the payload's band. */
    @Test
    void aDescentHasNoConditionNoMarginNoEnteredSince() {
        JsonNode ev = tableEvidence(point(), IN_CRITICAL);
        assertThat(ev.fieldNames()).toIterable()
            .containsExactly("metric", "subject", "values", "disputed", "scope");
        assertThat(DecisionReading.of(ev.toString())).as("no reading: the model abstains").isNull();
    }

    /** The left band's lines are cited, the failing one included, then the reached band's and its words'. */
    @Test
    void aDescentIntoABandCitesTheLeftAndReachedBandsColumns() {
        assertThat(tableEvidence(point(), IN_CRITICAL).path("values").findValuesAsText("column"))
            .containsExactly("coverage_days", "abc_class", "stock_qty");
    }

    /** Into no band, every band's lines prove each one is left, then the default's words. */
    @Test
    void aDescentIntoNoBandCitesEveryBandsColumns() {
        Map<String, Object> p = point();
        p.put("coverage_days", new BigDecimal("20"));
        assertThat(tableEvidence(p, IN_CRITICAL).path("values").findValuesAsText("column"))
            .containsExactly("stock_qty", "coverage_days", "abc_class", "daily_sales");
    }

    /**
     * A key stays in {@code values} only when a line this decision cites reads it: another band's line reading it does
     * not, and the reached band's message showing it cites it in the subject only.
     */
    @Test
    void aKeyReadByAnotherBandsLineIsNotCited() {
        BandTable.Band paris = new BandTable.Band("palier-1", List.of("warehouse = PARIS"), "{article}", List.of());
        BandTable.Band low = new BandTable.Band("palier-2", List.of("coverage_days < 15"), "{warehouse} bas",
            List.of());
        StoredProcess table = new StoredProcess("low-coverage", "supply", null, null, "decision.low-coverage", null,
            List.of(), null, true, METRIC, 0, null, new BandTable(List.of(paris, low), OK, BandTable.Descent.DECIDE));
        Fits f = (Fits) MetricProcessFit.fit(VERSION_6, validated(COVERAGE), table, scope -> true);
        RowEntry.Observed now = f.rule().observe(point());
        assertThat(now.rank()).as("palier-2 reached").isEqualTo(1);
        Change.Decide d = new Change.Decide(WatchSubject.of(MetricColumns.keys(f.v()), point()), point(),
            RowEntry.Move.RISE, Optional.empty(), now, 416L, RowEntry.step(Optional.empty(), now, f.rule().table()).next());
        JsonNode ev = written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), table, 417, AS_OF,
            COMPUTED_AT, null, d, null, new LinkedHashMap<>()));
        assertThat(ev.path("values").findValuesAsText("column")).containsExactly("coverage_days");
    }

    /**
     * The metric's citation is one evaluation's ({@link MetricDecisionEvidence#citation}): built at its first ask, the
     * same one for every decision after it; a decision that unfolds no formula never asks for it.
     */
    @Test
    void theCitationIsBuiltOnceAndAskedOnlyForAFormula() {
        Validated v = validated(COVERAGE).get();
        Supplier<StoredCitation> citation = MetricDecisionEvidence.citation(v);
        assertThat(citation.get()).isSameAs(citation.get());
        int[] asked = {0};
        MetricDecisionEvidence.Citation counted = new MetricDecisionEvidence.Citation(v, () -> {
            asked[0]++;
            return citation.get();
        });
        MetricDecisionEvidence.values(v, counted, Set.of("stock_qty", "abc_class"), point());
        assertThat(asked[0]).as("no formula cited").isZero();
        MetricDecisionEvidence.values(v, counted, Set.of("coverage_days"), point());
        assertThat(asked[0]).as("a formula cited").isEqualTo(1);
    }

    // ── durations (#2330) ────────────────────────────────────────────────────────────────────────

    private static final EntityColumns LINES = new EntityColumns("lines", Set.of("desk"),
        Map.of("fournisseur", "text", "commande_le", "date", "promis_le", "date", "recu_le", "date",
            "montant", "numeric"), Map.of(), Set.of(), "Europe/Paris");

    /** A late count (open lines counted to the coverage), a plain amount, a mean over a duration left empty. */
    private static final String LATE = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: retards
        spec:
          scope: desk
          title: Retards
          source: { entity: lines }
          materialize: true
          by: [fournisseur]
          measures:
            n: { count: rows }
            en_retard: { count: rows, where: [retard>7] }
            taux_retard: { formula: "en_retard / n * 100", unit: "%" }
            montant: { sum: montant, unit: EUR }
            delai_moyen: { avg: delai_promis, unit: days }
          across:
            position: { rank: en_retard }
          durations:
            retard: { from: promis_le, to: recu_le, open: coverage }
            delai_promis: { from: commande_le, to: promis_le, open: empty }
          periods:
            mois:
              on: commande_le
              period: month
              compare: complete
              measures: [en_retard, n, montant]
              formulas:
                part: { formula: "en_retard_current / n_current * 100", unit: "%" }
                plain: { formula: "montant_current - montant_previous", unit: EUR }
        """;
    /** The same metric whose {@code where} reads the coverage duration: every measure reads it. */
    private static final String LATE_WHERE = LATE.replace("  materialize: true\n", "  materialize: true\n  where: [retard>=0]\n");
    /** The same metric with a series of its late count. */
    private static final String LATE_SERIES = LATE.replace("  across:\n",
        "  over_time:\n    serie: { of: en_retard, period: { month: commande_le }, horizon: 6 }\n  across:\n");
    private static final Instant COVERAGE_AT = Instant.parse("2026-11-27T22:30:00Z");

    /** The evidence of an entry into {@code when}, on {@link #LATE}, the generation's coverage as given. */
    private static JsonNode lateEvidenceAt(String manifest, Instant coverage, String... when) {
        StoredProcess p = new StoredProcess("retards-fournisseur", "desk", null, List.of(when), "decision.retards",
            "{fournisseur}", List.of(), null, true, "retards", 0,
            Stream.of(when).anyMatch(w -> w.startsWith("mois_")) ? Roll.REARM : null);
        MetricProcessFit.Fit fit = MetricProcessFit.fit(new StoredMetric("retards", "lines", "desk", null, "valid", null,
            1, manifest, true), () -> MetricValidator.validate(MetricManifestParser.INSTANCE.parse(manifest), LINES), p,
            scope -> true);
        assertThat(fit).as(fit.toString()).isInstanceOf(Fits.class);
        Fits f = (Fits) fit;
        Map<String, Object> point = new HashMap<>();
        point.put("fournisseur", "ACME");
        point.put(MetricCompiler.DISPUTED_COLUMN, 0L);
        return written(MetricDecisionEvidence.of(f, MetricDecisionEvidence.citation(f.v()), p, 5, AS_OF, COMPUTED_AT,
            coverage, rise(f, point, 4), null, new LinkedHashMap<>()));
    }

    private static JsonNode lateEvidence(String... when) {
        return lateEvidenceAt(LATE, COVERAGE_AT, when);
    }

    /** A measure, a formula over it and a periods side or formula of it cite the coverage, in UTC. */
    @ParameterizedTest
    @ValueSource(strings = {"en_retard>3", "taux_retard>10", "mois_en_retard_current>3", "mois_part>10",
        "position<2"})
    void aCoverageDurationCitesTheCoverage(String when) {
        JsonNode metric = lateEvidence(when).path("metric");
        assertThat(metric.path("coverage_as_of").asText()).isEqualTo("2026-11-27T22:30:00Z");
        assertThat(metric.fieldNames()).toIterable().last().isEqualTo("coverage_as_of");
    }

    @Test
    void theDefinitionCarriesTheClauses() {
        assertThat(lateEvidence("en_retard>3").path("values").get(0).path("definition").asText())
            .endsWith("; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' "
                + "coverage");
    }

    /**
     * An across or an over_time column names the coverage in {@code metric}: its words name the rule it is counted by,
     * as a measure's do.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "LATE | position<2 | rank(en_retard) over every group, 1 = largest",
        "LATE_SERIES | serie_stddev>1 | series of en_retard by month of commande_le (Europe/Paris)"})
    void anAcrossOrOverTimeColumnNamesItsDurations(String manifest, String when, String starts) {
        JsonNode evidence = lateEvidenceAt(manifest.equals("LATE") ? LATE : LATE_SERIES, COVERAGE_AT, when);
        assertThat(evidence.path("metric").has("coverage_as_of")).isTrue();
        assertThat(evidence.path("values").get(0).path("definition").asText()).startsWith(starts)
            .endsWith("; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' "
                + "coverage");
    }

    /** A measure that reads no duration, or only an {@code open: empty} one, cites none: no coverage is said. */
    @ParameterizedTest
    @ValueSource(strings = {"montant>3", "delai_moyen>3", "mois_montant_current>3", "mois_plain>3", "n>3",
        "_disputed>3", "fournisseur=ACME"})
    void noCoverageDurationCitesNoCoverage(String when) {
        assertThat(lateEvidence(when).path("metric").has("coverage_as_of")).isFalse();
    }

    /** One column among several is enough. */
    @Test
    void oneCoverageDurationAmongOthersIsEnough() {
        assertThat(lateEvidence("montant>3", "en_retard>3").path("metric").has("coverage_as_of")).isTrue();
    }

    /** Never a null instant written: a generation without coverage says none. */
    @Test
    void aGenerationWithoutCoverageSaysNone() {
        assertThat(lateEvidenceAt(LATE, null, "en_retard>3").path("metric").has("coverage_as_of")).isFalse();
    }

    /** A metric whose where reads the duration: a measure takes it, a column that takes no measure never does. */
    @ParameterizedTest
    @CsvSource({"montant>3, true", "mois_days>3, false", "mois_current_start>2026-01-01, false",
        "mois_coverage_as_of>2026-01-01, false"})
    void aWhereDurationIsReadByMeasuresOnly(String when, boolean cited) {
        assertThat(lateEvidenceAt(LATE_WHERE, COVERAGE_AT, when).path("metric").has("coverage_as_of")).isEqualTo(cited);
    }

    /**
     * #2400: the source holding the result's date is frozen as opaque ids under the head, never a name; a generation
     * that stored none adds nothing.
     */
    @Test
    void the_source_of_the_results_date_is_frozen_as_ids() {
        UUID connector = UUID.fromString("24000000-0000-0000-0000-0000000000c1");
        UUID endpoint = UUID.fromString("24000000-0000-0000-0000-0000000000c2");
        Map<String, Object> evidence = new LinkedHashMap<>(Map.of("metric",
            MetricDecisionEvidence.head("m", "M", 1, 4L, "2026-02-27T07:00:00Z", "2026-02-27T08:00:00Z")));

        MetricDecisionEvidence.withHeldBy(evidence, new HeldBy.Stream(connector, endpoint,
            new HeldBy.Seen("erp", "lines", List.of("desk"))));

        assertThat(((Map<?, ?>) evidence.get("metric")).get(MetricDecisionEvidence.HELD_BY))
            .isEqualTo(Map.of("connector", connector.toString(), "endpoint", endpoint.toString()));
        Map<String, Object> none = new LinkedHashMap<>(Map.of("metric",
            MetricDecisionEvidence.head("m", "M", 1, 4L, null, "2026-02-27T08:00:00Z")));
        assertThat(((Map<?, ?>) MetricDecisionEvidence.withHeldBy(none, null).get("metric"))
            .containsKey(MetricDecisionEvidence.HELD_BY)).isFalse();
    }
}
