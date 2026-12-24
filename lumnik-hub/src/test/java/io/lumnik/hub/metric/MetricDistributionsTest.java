package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.metric.MetricDistributions.ClassFigure;
import io.lumnik.hub.metric.MetricDistributions.Distributions;
import io.lumnik.hub.metric.MetricDistributions.Plan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2191: a distribution's read plan, its class selector, its SQL and its synthesis, from a citation the compiler wrote. */
class MetricDistributionsTest {

    private static final EntityColumns STOCK = new EntityColumns("stock_movement", Set.of("stock"),
        Map.of("warehouse", "text", "article", "text", "quantity", "numeric"), Map.of(), Set.of(), "Europe/Paris");

    private static final String TWO_CUTS = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: stock_consumption
        spec:
          scope: stock
          title: Consumption
          source: { entity: stock_movement }
          by: [warehouse, article]
          measures:
            consumption_value: { sum: quantity, unit: kg }
          across:
            within: [warehouse]
            weight:    { share: consumption_value }
            abc_class: { preset: abc, of: consumption_value }
            quarter:   { quantile: consumption_value, bounds: [50], labels: [TOP, LOW] }
        """;

    private static StoredCitation citation(String yaml) {
        try {
            Map<String, Object> c = MetricCompiler.citation(
                MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), STOCK));
            return StoredCitation.parse("m", new ObjectMapper().writeValueAsString(c));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final StoredCitation CUTS = citation(TWO_CUTS);
    private static final StoredCitation NO_WITHIN = citation(TWO_CUTS.replace("    within: [warehouse]\n", ""));
    private static final StoredCitation NO_CUT = citation(TWO_CUTS
        .replace("    abc_class: { preset: abc, of: consumption_value }\n", "")
        .replace("    quarter:   { quantile: consumption_value, bounds: [50], labels: [TOP, LOW] }\n", ""));

    private static Map<String, List<String>> query(String... pairs) {
        Map<String, List<String>> q = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) q.computeIfAbsent(pairs[i], k -> new ArrayList<>()).add(pairs[i + 1]);
        return q;
    }

    // ── the plan ────────────────────────────────────────────────────────────────────────────────

    @Test
    void aPlanReadsEveryCutOfTheCitationInManifestOrder() {
        Plan p = MetricDistributions.plan(CUTS, 3, Map.of()).orElseThrow();

        assertThat(p.version()).isEqualTo(3);
        assertThat(p.within()).containsExactly("warehouse");
        assertThat(p.cuts()).extracting(MetricDistributions.Cut::entry).containsExactly("abc_class", "quarter");
        assertThat(p.cuts()).extracting(MetricDistributions.Cut::ordinal).containsExactly(0, 1);
        assertThat(p.cuts().get(0).labels()).containsExactly("A", "B", "C");
        assertThat(p.cuts().get(1).measure()).isEqualTo("consumption_value");
        assertThat(p.cuts().get(1).column(AcrossColumns.Role.CLASS_SHARE)).isEqualTo("quarter_share");
        assertThat(p.selector()).isEmpty();
    }

    @Test
    void aMetricWithoutACutHasNoPlan() {
        assertThat(MetricDistributions.plan(NO_CUT, 1, Map.of())).isEmpty();
        assertThatThrownBy(() -> MetricDistributions.plan(NO_CUT, 1, query("class", "weight:A")))
            .hasMessageContaining("class").hasMessageContaining("no cut");
    }

    @Test
    void aSelectorNamesACutALabelAndEveryPartitionKey() {
        Plan p = MetricDistributions.plan(CUTS, 1, query("class", "quarter:TOP", "within.warehouse", "W:1")).orElseThrow();

        assertThat(p.selector()).hasValueSatisfying(s -> {
            assertThat(s.cut().entry()).isEqualTo("quarter");
            assertThat(s.label()).isEqualTo("TOP");
            assertThat(s.within()).containsExactly(Map.entry("warehouse", Optional.of("W:1")));
        });
        Plan nulled = MetricDistributions.plan(CUTS, 1, query("class", "abc_class:A", "withinNull", "warehouse"))
            .orElseThrow();
        assertThat(nulled.selector().orElseThrow().within()).containsExactly(Map.entry("warehouse", Optional.empty()));
        Plan empty = MetricDistributions.plan(CUTS, 1, query("class", "abc_class:A", "within.warehouse", ""))
            .orElseThrow();
        assertThat(empty.selector().orElseThrow().within()).containsExactly(Map.entry("warehouse", Optional.of("")));
        assertThat(MetricDistributions.plan(NO_WITHIN, 1, query("class", "abc_class:C")).orElseThrow().selector()
            .orElseThrow().within()).isEmpty();
    }

    static Stream<Arguments> refusals() {
        return Stream.of(
            Arguments.of(CUTS, query("class", "abc_class"), "class"),
            Arguments.of(CUTS, query("class", ""), "class"),
            Arguments.of(CUTS, query("class", "   "), "class"),
            Arguments.of(CUTS, query("class", " abc_class:A", "within.warehouse", "W1"), "class"),
            Arguments.of(CUTS, query("class", "abc_class:A ", "within.warehouse", "W1"), "class"),
            Arguments.of(CUTS, query("class", "weight:A", "within.warehouse", "W1"), "class"),
            Arguments.of(CUTS, query("class", "abc_class:a", "within.warehouse", "W1"), "class"),
            // split at the first colon: the label is "A:B", which abc_class does not declare
            Arguments.of(CUTS, query("class", "abc_class:A:B", "within.warehouse", "W1"), "class"),
            Arguments.of(CUTS, query("class", "abc_class:A", "class", "abc_class:B", "within.warehouse", "W1"), "class"),
            Arguments.of(CUTS, query("class", "abc_class:A"), "within.warehouse"),
            Arguments.of(CUTS, query("class", "abc_class:A", "within.warehouse", "W1", "within.warehouse", "W2"),
                "within.warehouse"),
            Arguments.of(CUTS, query("class", "abc_class:A", "within.warehouse", "W1", "withinNull", "warehouse"),
                "within.warehouse"),
            Arguments.of(CUTS, query("class", "abc_class:A", "withinNull", "warehouse", "withinNull", "warehouse"),
                "withinNull"),
            Arguments.of(CUTS, query("class", "abc_class:A", "within.warehouse", "W1", "within.article", "x"),
                "within.article"),
            Arguments.of(CUTS, query("class", "abc_class:A", "within. warehouse", "W1"), "within. warehouse"),
            Arguments.of(CUTS, query("class", "abc_class:A", "within.warehouse", "W1", "withinNull", "article"),
                "withinNull"),
            Arguments.of(CUTS, query("class", "abc_class:A", "within.warehouse", "W1", "withinNull", ""), "withinNull"),
            Arguments.of(CUTS, query("within.warehouse", "W1"), "class"),
            Arguments.of(CUTS, query("withinNull", "warehouse"), "class"),
            Arguments.of(NO_WITHIN, query("class", "abc_class:A", "within.warehouse", "W1"), "within"),
            Arguments.of(NO_WITHIN, query("class", "abc_class:A", "withinNull", "warehouse"), "within"));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void aSelectorItCannotReadIsRefusedNamingTheParameter(StoredCitation c, Map<String, List<String>> q, String param) {
        assertThatThrownBy(() -> MetricDistributions.plan(c, 1, q)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(param)
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("W1").doesNotContain("W2"));
    }

    // ── the SQL ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void theDistributionSqlUnionsOneDistinctPerCut() {
        Plan p = MetricDistributions.plan(CUTS, 1, Map.of()).orElseThrow();

        assertThat(MetricDistributions.distributionSql(p, "connector.\"metric_m\"")).isEqualTo(
            "WITH v AS MATERIALIZED (SELECT \"warehouse\", min(\"warehouse\"::text) OVER (PARTITION BY \"warehouse\") "
            + "AS \"_sel0\", \"abc_class\", \"abc_class_count\", \"abc_class_count_share\", "
            + "\"abc_class_share\", \"abc_class_population\", \"abc_class_unclassified\", \"quarter\", \"quarter_count\", "
            + "\"quarter_count_share\", \"quarter_share\", \"quarter_population\", \"quarter_unclassified\" "
            + "FROM connector.\"metric_m\") SELECT * FROM ("
            + "SELECT DISTINCT 0 AS \"_cut\", \"warehouse\", \"_sel0\", \"abc_class\" AS "
            + "\"_label\", CASE \"abc_class\" WHEN 'A' THEN 0 WHEN 'B' THEN 1 WHEN 'C' THEN 2 END AS \"_rank\", "
            + "\"abc_class_count\" AS \"_count\", \"abc_class_count_share\" AS \"_count_share\", "
            + "\"abc_class_share\" AS \"_share\", \"abc_class_population\" AS \"_population\", "
            + "\"abc_class_unclassified\" AS \"_unclassified\" FROM v UNION ALL "
            + "SELECT DISTINCT 1 AS \"_cut\", \"warehouse\", \"_sel0\", \"quarter\" AS \"_label\", "
            + "CASE \"quarter\" WHEN 'TOP' THEN 0 WHEN 'LOW' THEN 1 END AS \"_rank\", "
            + "\"quarter_count\" AS \"_count\", \"quarter_count_share\" AS \"_count_share\", \"quarter_share\" AS "
            + "\"_share\", \"quarter_population\" AS \"_population\", \"quarter_unclassified\" AS \"_unclassified\" "
            + "FROM v) d ORDER BY \"warehouse\" NULLS LAST, \"_cut\", \"_rank\" NULLS LAST LIMIT ?");
    }

    /**
     * #2392: a quantile over an average has no value share column. Its distribution reads its counts and serves no
     * share, never a column the view does not have.
     */
    @Test
    void aCutWithoutAShareColumnServesNoShare() {
        StoredCitation averaged = citation(TWO_CUTS
            .replace("    consumption_value: { sum: quantity, unit: kg }\n",
                "    consumption_value: { sum: quantity, unit: kg }\n    mean_quantity: { avg: quantity, unit: kg }\n")
            .replace("    abc_class: { preset: abc, of: consumption_value }\n", "")
            .replace("quantile: consumption_value", "quantile: mean_quantity"));
        Plan p = MetricDistributions.plan(averaged, 1, Map.of()).orElseThrow();

        assertThat(p.cuts().get(0).column(AcrossColumns.Role.CLASS_SHARE)).isNull();
        assertThat(MetricDistributions.distributionSql(p, "connector.\"metric_m\"")).isEqualTo(
            "WITH v AS MATERIALIZED (SELECT \"warehouse\", min(\"warehouse\"::text) OVER (PARTITION BY \"warehouse\") "
            + "AS \"_sel0\", \"quarter\", \"quarter_count\", \"quarter_count_share\", \"quarter_population\", "
            + "\"quarter_unclassified\" FROM connector.\"metric_m\") SELECT * FROM ("
            + "SELECT DISTINCT 0 AS \"_cut\", \"warehouse\", \"_sel0\", \"quarter\" AS \"_label\", "
            + "CASE \"quarter\" WHEN 'TOP' THEN 0 WHEN 'LOW' THEN 1 END AS \"_rank\", "
            + "\"quarter_count\" AS \"_count\", \"quarter_count_share\" AS \"_count_share\", NULL::numeric AS "
            + "\"_share\", \"quarter_population\" AS \"_population\", \"quarter_unclassified\" AS \"_unclassified\" "
            + "FROM v) d ORDER BY \"warehouse\" NULLS LAST, \"_cut\", \"_rank\" NULLS LAST LIMIT ?");
    }

    @Test
    void aSelectorFiltersItsClassAndPartitionByTheViewsOwnTypes() {
        Plan p = MetricDistributions.plan(CUTS, 1, query("class", "quarter:LOW", "within.warehouse", "W1")).orElseThrow();

        assertThat(MetricDistributions.rowsWhere(p, Map.of("warehouse", "text")))
            .isEqualTo("\"quarter\" = ? AND \"warehouse\" = CAST(? AS text)");
        assertThat(MetricDistributions.rowsBinds(p)).containsExactly("LOW", "W1");
        assertThat(MetricDistributions.rowsOrder(p)).isEqualTo("\"consumption_value\" DESC NULLS LAST");
        Plan nulled = MetricDistributions.plan(CUTS, 1, query("class", "quarter:LOW", "withinNull", "warehouse"))
            .orElseThrow();
        assertThat(MetricDistributions.rowsWhere(nulled, Map.of("warehouse", "text")))
            .isEqualTo("\"quarter\" = ? AND \"warehouse\" IS NULL");
        assertThat(MetricDistributions.rowsBinds(nulled)).containsExactly("LOW");
        // a type is the catalogue's, and only one PostgreSQL could have printed
        assertThatThrownBy(() -> MetricDistributions.rowsWhere(p, Map.of("warehouse", "text); DROP TABLE x; --")))
            .isInstanceOf(IllegalStateException.class);
    }

    // ── the synthesis and the bound ─────────────────────────────────────────────────────────────

    /** One SQL row of the distribution: the cut's ordinal, the partition, the class and its figures. */
    private static Map<String, Object> row(int cut, String warehouse, String label, Long count, String countShare,
                                           String share, long population, long unclassified) {
        Map<String, Object> r = new HashMap<>();
        r.put("_cut", cut);
        r.put("warehouse", warehouse);
        r.put("_sel0", warehouse);
        r.put("_label", label);
        r.put("_count", count);
        r.put("_count_share", countShare == null ? null : new BigDecimal(countShare));
        r.put("_share", share == null ? null : new BigDecimal(share));
        r.put("_population", population);
        r.put("_unclassified", unclassified);
        return r;
    }

    private static final Plan PLAN = MetricDistributions.plan(CUTS, 1, Map.of()).orElseThrow();

    @Test
    void everyDeclaredLabelIsListedInOrderAndAnEmptyClassIsSynthesised() {
        Distributions d = MetricDistributions.assemble(PLAN, List.of(
            row(0, "W1", "A", 2L, "66.67", "90", 3, 1),
            row(0, "W1", "C", 1L, "33.33", "10", 3, 1),
            row(0, "W1", null, null, null, null, 3, 1),
            row(1, "W1", "TOP", 2L, "50", null, 4, 0),
            row(1, "W1", "LOW", 2L, "50", null, 4, 0)), 100, false);

        assertThat(d.truncated()).isFalse();
        assertThat(d.partitions()).hasSize(1);
        var w1 = d.partitions().get(0);
        assertThat(w1.within()).containsExactly(Map.entry("warehouse", "W1"));
        assertThat(w1.selector()).containsExactly(Map.entry("warehouse", "W1"));
        var abc = w1.cuts().get(0);
        assertThat(abc.entry()).isEqualTo("abc_class");
        // #2195: each cut says the measure it reads, so a reader never parses its definition
        assertThat(abc.measure()).isEqualTo("consumption_value");
        assertThat(abc.population()).isEqualTo(3);
        assertThat(abc.unclassified()).isEqualTo(1);
        assertThat(abc.classes()).extracting(ClassFigure::label).containsExactly("A", "B", "C");
        // B holds no group: none, 0 % of the groups, 0 % of the value, since the shares are defined
        assertThat(abc.classes().get(1)).isEqualTo(new ClassFigure("B", 0, BigDecimal.ZERO, BigDecimal.ZERO));
        // every share of the quartile is null (its total ≤ 0): an empty class's share is null too
        assertThat(w1.cuts().get(1).classes()).extracting(ClassFigure::share).containsExactly(null, null);
    }

    /** #2556: a partition's key reads as the rows' cells do, a date as its day, whatever the JSON library writes. */
    @Test
    void aPartitionsDateKeyReadsAsItsDay() {
        List<Map<String, Object>> rows = List.of(row(0, "2024-01-15", "A", 1L, "100", "100", 1, 0),
            row(1, "2024-01-15", "TOP", 1L, "100", null, 1, 0));
        rows.forEach(r -> r.put("warehouse", Date.valueOf("2024-01-15")));

        Distributions d = MetricDistributions.assemble(PLAN, rows, 100, false);

        assertThat(d.partitions().get(0).within()).containsExactly(Map.entry("warehouse", "2024-01-15"));
    }

    @Test
    void anEmptyClassWithEveryShareNullHasANullShare() {
        Distributions d = MetricDistributions.assemble(PLAN, List.of(
            row(0, "W1", "A", 1L, "100", "100", 1, 0),
            row(1, "W1", "TOP", 1L, "100", null, 1, 0)), 100, false);

        assertThat(d.partitions().get(0).cuts().get(1).classes().get(1))
            .isEqualTo(new ClassFigure("LOW", 0, BigDecimal.ZERO, null));
    }

    @Test
    void aPartitionWithNothingClassifiedListsEveryLabel() {
        Distributions d = MetricDistributions.assemble(PLAN, List.of(
            row(0, "W2", null, null, null, null, 0, 2),
            row(1, "W2", null, null, null, null, 0, 2)), 100, false);

        var abc = d.partitions().get(0).cuts().get(0);
        assertThat(abc.population()).isZero();
        assertThat(abc.unclassified()).isEqualTo(2);
        assertThat(abc.classes()).containsExactly(new ClassFigure("A", 0, null, null),
            new ClassFigure("B", 0, null, null), new ClassFigure("C", 0, null, null));
    }

    @Test
    void aPartitionCutInItsMiddleIsDroppedWhole() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String w : List.of("W1", "W2", "W3")) {
            rows.add(row(0, w, "A", 1L, "50", "80", 2, 0));
            rows.add(row(0, w, "B", 1L, "50", "20", 2, 0));
            rows.add(row(1, w, "TOP", 1L, "50", "80", 2, 0));
            rows.add(row(1, w, "LOW", 1L, "50", "20", 2, 0));
        }
        // the SQL limit reached: W3 is cut in its middle, dropped whole
        Distributions d = MetricDistributions.assemble(PLAN, rows.subList(0, 10), 100, true);
        assertThat(d.truncated()).isTrue();
        assertThat(d.partitions()).extracting(p -> p.within().get("warehouse")).containsExactly("W1", "W2");
        // more whole partitions than fit: the first ones, and said
        Distributions two = MetricDistributions.assemble(PLAN, rows, 2, false);
        assertThat(two.truncated()).isTrue();
        assertThat(two.partitions()).hasSize(2);
        assertThat(MetricDistributions.assemble(PLAN, rows, 3, false).truncated()).isFalse();
    }

    /**
     * The bound is what the response renders: every declared label of every cut, per partition. Here 3 + 2 = 5 figures
     * a partition, so 100 partitions in 500 figures; SQL reads at most a row per label and an unclassified row per cut
     * for one partition more, so a partition cut by the LIMIT is never one that fits.
     */
    @Test
    void theBoundCountsTheFiguresTheResponseRenders() {
        assertThat(MetricDistributions.partitionsFitting(PLAN)).isEqualTo(100);
        assertThat(MetricDistributions.sqlLimit(PLAN)).isEqualTo(101 * 7);
    }

    /** 10 and 10.0 are one SQL partition: grouped by its one canonical selector, never by the scale of a cell. */
    @Test
    void aPartitionIsGroupedByItsSelectorNeverByACellsScale() {
        Map<String, Object> ten = row(0, null, "A", 2L, "100", "100", 2, 0);
        ten.put("warehouse", new BigDecimal("10"));
        ten.put("_sel0", "10");
        Map<String, Object> tenPointZero = row(1, null, "TOP", 2L, "100", "100", 2, 0);
        tenPointZero.put("warehouse", new BigDecimal("10.0"));
        tenPointZero.put("_sel0", "10");

        Distributions d = MetricDistributions.assemble(PLAN, List.of(ten, tenPointZero), 100, false);
        assertThat(d.partitions()).hasSize(1);
        assertThat(d.partitions().get(0).selector()).containsExactly(Map.entry("warehouse", "10"));
        assertThat(d.partitions().get(0).cuts()).extracting(c -> c.classes().get(0).count()).containsExactly(2L, 2L);
    }

    @Test
    void aNullPartitionKeyIsItsOwnPartition() {
        Distributions d = MetricDistributions.assemble(PLAN, List.of(
            row(0, null, "A", 1L, "100", "100", 1, 0),
            row(1, null, "TOP", 1L, "100", "100", 1, 0)), 100, false);

        var only = d.partitions().get(0);
        assertThat(d.partitions()).hasSize(1);
        assertThat(only.within()).containsOnlyKeys("warehouse");
        assertThat(only.within().get("warehouse")).isNull();
        assertThat(only.selector()).containsOnlyKeys("warehouse");
        assertThat(only.selector().get("warehouse")).isNull();
    }

    // ── an over_time class (#2249) ──────────────────────────────────────────────────────────────

    private static final EntityColumns DATED = new EntityColumns("stock_movement", Set.of("stock"),
        Map.of("warehouse", "text", "article", "text", "quantity", "numeric", "moved_on", "date"), Map.of(), Set.of(),
        "Europe/Paris");

    private static final StoredCitation XYZ_ONLY;

    static {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: stock_regularity
            spec:
              scope: stock
              title: Regularity
              materialize: true
              source: { entity: stock_movement }
              by: [warehouse, article]
              measures:
                consumption_value: { sum: quantity, unit: kg }
              over_time:
                xyz: { preset: xyz, of: consumption_value, period: { week: moved_on }, horizon: 12 }
            """;
        try {
            XYZ_ONLY = StoredCitation.parse("m", new ObjectMapper().writeValueAsString(MetricCompiler.citation(
                MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), DATED))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** An xyz class alone is a classification: its labels, the measure its series follows, its figures counted. */
    @Test
    void anXyzClassIsPlannedAsACountedCut() {
        Plan p = MetricDistributions.plan(XYZ_ONLY, 2, Map.of()).orElseThrow();
        assertThat(p.within()).isEmpty();
        assertThat(p.cuts()).singleElement().satisfies(c -> {
            assertThat(c.entry()).isEqualTo("xyz");
            assertThat(c.labels()).containsExactly("X", "Y", "Z");
            assertThat(c.measure()).isEqualTo("consumption_value");
            assertThat(c.column(AcrossColumns.Role.LABEL)).isEqualTo("xyz");
            assertThat(c.counted()).isTrue();
        });
        assertThat(MetricDistributions.plan(XYZ_ONLY, 2, query("class", "xyz:Z")).orElseThrow().selector())
            .hasValueSatisfying(s -> assertThat(s.label()).isEqualTo("Z"));
    }

    /**
     * With no companion to read, a counted class is counted over the same locked view, by its label; its share is of
     * the demand its series reads in its window (mean × periods), never of the measure over all history.
     */
    @Test
    void aCountedClassIsCountedByItsLabel() {
        String sql = MetricDistributions.distributionSql(MetricDistributions.plan(XYZ_ONLY, 2, Map.of()).orElseThrow(),
            "connector.\"metric_m\"");
        assertThat(sql).startsWith("WITH v AS MATERIALIZED (SELECT \"xyz\", \"xyz_mean\", \"xyz_period_count\" FROM "
            + "connector.\"metric_m\")");
        assertThat(sql).contains("SELECT 0 AS \"_cut\", \"xyz\" AS \"_label\", "
                + "CASE \"xyz\" WHEN 'X' THEN 0 WHEN 'Y' THEN 1 WHEN 'Z' THEN 2 END AS \"_rank\", count(*) AS \"_count\"",
            "FROM v GROUP BY \"xyz\"", "sum((\"xyz_mean\" * \"xyz_period_count\")::numeric)", " OVER ()")
            .doesNotContain("consumption_value");
    }

    /** #2249 review: the groups a class leaves out open too, by a selector of their own: their label is null. */
    @Test
    void theUnclassifiedOpenByTheirOwnSelector() {
        Plan p = MetricDistributions.plan(XYZ_ONLY, 2, query("unclassified", "xyz")).orElseThrow();
        assertThat(p.selector()).hasValueSatisfying(s -> {
            assertThat(s.cut().entry()).isEqualTo("xyz");
            assertThat(s.label()).isNull();
        });
        assertThat(MetricDistributions.rowsWhere(p, Map.of())).isEqualTo("\"xyz\" IS NULL");
        assertThat(MetricDistributions.rowsBinds(p)).isEmpty();
        assertThatThrownBy(() -> MetricDistributions.plan(XYZ_ONLY, 2, query("unclassified", "xyz", "class", "xyz:Z")))
            .hasMessage("class and unclassified each open groups of a cut: give one");
        assertThatThrownBy(() -> MetricDistributions.plan(XYZ_ONLY, 2, query("unclassified", "abc")))
            .hasMessage("unclassified names no cut of this metric (xyz)");
        assertThatThrownBy(() -> MetricDistributions.plan(XYZ_ONLY, 2, query("unclassified", "xyz", "unclassified", "xyz")))
            .hasMessage("unclassified must be given once, as <cut>");
        assertThatThrownBy(() -> MetricDistributions.plan(NO_CUT, 1, query("unclassified", "weight")))
            .hasMessage("unclassified: this metric has no cut to open a class of");
    }
}
