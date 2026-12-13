package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricReader.MetricRows;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.view.ViewDataReader;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2161: what {@code across} computes, on PostgreSQL. One metric per (warehouse, article), its consumption ranked,
 * shared and cut ABC within each warehouse ({@code preset: abc}, the {@code pareto [80, 95] [A, B, C]} it expands to);
 * each test its own movements. RlsEnforcedProfile, the profile {@link MetricApplyIT} uses: only there do
 * {@code lumnik_readonly} exist and the tables' RLS apply, and every read here runs as the Ask reads, the readonly pool
 * under {@link TenantRlsScope}.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricAcrossIT {

    private static final long TENANT = 1L;
    private static final String TABLE = "t_metric2161";
    private static final String SECOND = "t_metric2161_b";
    private static final String ENTITY = "AcmeStock2161";
    private static final String FUSED = "AcmeFused2161";
    private static final List<String> ENTITIES = List.of("acmestock2161", "acmefused2161");
    private static final String METRIC = "metric2161_abc";
    private static final String MAT = "metric2161_mat";
    private static final String DISPUTED = "metric2161_disputed";
    private static final String VIEW = MetricCompiler.viewName(METRIC);

    private static final String STOCK = """
        kind: Entity
        name: AcmeStock2161
        scopes: [desk]
        match: [line_no]
        sources:
          - table: t_metric2161
            map: { line_no: line_no, warehouse: warehouse, article: article, amount: amount }
        """;

    private static final String SPEC = """
        by: [warehouse, article]
        measures:
          consumption_value: { sum: amount, unit: EUR }
        across:
          within: [warehouse]
          weight:    { share: consumption_value }
          position:  { rank: consumption_value }
          abc_class: { preset: abc, of: consumption_value }""";

    @Inject MetricViewCompiler compiler;
    @Inject MetricStore store;
    @Inject MetricMaterializer materializer;
    @Inject MetricReader reader;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    private final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_acmestock2161", "line_no", "warehouse", "article",
            "amount numeric");
        entity(STOCK);
    }

    @AfterEach
    void clean() {
        for (String metric : List.of(METRIC, MAT, DISPUTED)) {
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(metric));
            sql("DELETE FROM core.metric_manifest WHERE name = '" + metric + "'"); // cascades
            sql("DELETE FROM core.metric_definition WHERE name = '" + metric + "'");
        }
        for (String e : ENTITIES) {
            sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + e));
            sql("DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        for (String t : List.of(TABLE, SECOND)) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
        }
    }

    /** The group crossing 80 % starts before it, at 50: still A. Its class's size and value share are on its row. */
    @Test
    void theCrossingGroupIsStillA() {
        rows("'L1', 'W1', 'vis', 50", "'L2', 'W1', 'clou', 40", "'L3', 'W1', 'boulon', 10");
        applied(metric(METRIC, ENTITY, SPEC));

        assertThat(read("SELECT article, abc_class, " + numbers("abc_class_before", "abc_class_count",
            "abc_class_count_share", "abc_class_share") + " FROM " + VIEW + " ORDER BY consumption_value DESC"))
            .containsExactly(
                List.of("vis", "A", "0", "2", "66.67", "90"),
                List.of("clou", "A", "50", "2", "66.67", "90"),
                List.of("boulon", "B", "90", "1", "33.33", "10"));
    }

    /** The two peers at 15 share their prior mass, 70: both A, where the second alone would start at 85. */
    @Test
    void tiePeersTravelTogether() {
        rows("'L1', 'W1', 'vis', 70", "'L2', 'W1', 'clou', 15", "'L3', 'W1', 'boulon', 15");
        applied(metric(METRIC, ENTITY, SPEC));

        assertThat(read("SELECT article, abc_class, " + numbers("abc_class_before", "position") + " FROM " + VIEW
            + " ORDER BY consumption_value DESC, article"))
            .containsExactly(
                List.of("vis", "A", "0", "1"),
                List.of("boulon", "A", "70", "2"),
                List.of("clou", "A", "70", "2"));
    }

    /**
     * Zero, a negative and a null are outside the cut's population, and every row of the warehouse counts them; their
     * class and its companions are null. The rank keeps the zero and the negative, and leaves the null out.
     */
    @Test
    void nullZeroAndNegativeAreUnclassifiedAndCounted() {
        rows("'L1', 'W1', 'vis', 60", "'L2', 'W1', 'clou', 40", "'L3', 'W1', 'boulon', 0",
            "'L4', 'W1', 'rondelle', -5", "'L5', 'W1', 'cheville', NULL");
        applied(metric(METRIC, ENTITY, SPEC));

        assertThat(read("SELECT article, abc_class, " + numbers("abc_class_before", "abc_class_count",
            "abc_class_count_share", "abc_class_share", "abc_class_population", "abc_class_unclassified", "position")
            + " FROM " + VIEW + " ORDER BY consumption_value DESC NULLS LAST"))
            .containsExactly(
                List.of("vis", "A", "0", "2", "100", "100", "2", "3", "1"),
                List.of("clou", "A", "60", "2", "100", "100", "2", "3", "2"),
                Arrays.asList("boulon", null, null, null, null, null, "2", "3", "3"),
                Arrays.asList("rondelle", null, null, null, null, null, "2", "3", "4"),
                Arrays.asList("cheville", null, null, null, null, null, "2", "3", null));
    }

    /** W2 holds only a zero and a negative: a population of 0, both unclassified, the rest null; W1 is its own. */
    @Test
    void aPartitionWithNothingClassified() {
        rows("'L1', 'W1', 'vis', 10", "'L2', 'W2', 'boulon', 0", "'L3', 'W2', 'rondelle', -3");
        applied(metric(METRIC, ENTITY, SPEC));

        assertThat(read("SELECT warehouse, article, abc_class, " + numbers("abc_class_before", "abc_class_count",
            "abc_class_count_share", "abc_class_share", "abc_class_population", "abc_class_unclassified")
            + " FROM " + VIEW + " ORDER BY warehouse, consumption_value DESC"))
            .containsExactly(
                List.of("W1", "vis", "A", "0", "1", "100", "100", "1", "0"),
                Arrays.asList("W2", "boulon", null, null, null, null, null, "0", "2"),
                Arrays.asList("W2", "rondelle", null, null, null, null, null, "0", "2"));
    }

    /** W3's total is −5: a share of it means nothing, so both shares are null, and the total is said as it is. */
    @Test
    void aShareOverANonPositiveTotalIsNull() {
        rows("'L1', 'W3', 'rondelle', -10", "'L2', 'W3', 'vis', 5");
        applied(metric(METRIC, ENTITY, SPEC));

        assertThat(read("SELECT article, " + numbers("weight", "weight_total") + " FROM " + VIEW
            + " ORDER BY consumption_value DESC"))
            .containsExactly(Arrays.asList("vis", null, "-5"), Arrays.asList("rondelle", null, "-5"));
    }

    /**
     * Two sources disagree on the amount of W1's vis: every W1 row is disputed, since each of its across values reads
     * the whole warehouse; W2's row is not.
     */
    @Test
    void aDisputeMarksItsPartitionOnly() throws Exception {
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmefused2161", "line_no", "amount numeric");
        rows("'L1', 'W1', 'vis', 50", "'L2', 'W1', 'clou', 40", "'L3', 'W2', 'vis', 30");
        sql("INSERT INTO connector." + SECOND + " (tenant_id, line_no, amount) VALUES (" + TENANT + ", 'L1', 55)");
        entity("""
            kind: Entity
            name: AcmeFused2161
            scopes: [desk]
            match: [line_no]
            sources:
              - table: t_metric2161
                map: { line_no: line_no, warehouse: warehouse, article: article, amount: amount }
              - table: t_metric2161_b
                map: { line_no: line_no, amount: amount }
            """);
        applied(metric(DISPUTED, FUSED, SPEC));

        assertThat(read("SELECT warehouse, article, \"_disputed\"::text FROM " + MetricCompiler.viewName(DISPUTED)
            + " ORDER BY warehouse, article"))
            .containsExactly(List.of("W1", "clou", "1"), List.of("W1", "vis", "1"), List.of("W2", "vis", "0"));
    }

    /** The windows live inside the view: a filter on an article keeps its class among all; alone, it would be A. */
    @Test
    void aFilterOnAnArticleKeepsItsClass() {
        rows("'L1', 'W1', 'vis', 50", "'L2', 'W1', 'clou', 40", "'L3', 'W1', 'boulon', 10");
        applied(metric(METRIC, ENTITY, SPEC));

        assertThat(read("SELECT abc_class, " + numbers("abc_class_before", "abc_class_population") + " FROM " + VIEW
            + " WHERE article = 'boulon'")).containsExactly(List.of("B", "90", "3"));
    }

    /**
     * The same manifest, materialised and built once: the published view has the live one's columns and types, and
     * every row, each cell as text at full scale. Every edge of the tests above, in one set of movements.
     */
    @Test
    void materialisedRowsEqualLiveRows() {
        rows("'L1', 'W1', 'vis', 50", "'L2', 'W1', 'clou', 40", "'L3', 'W1', 'boulon', 10",
            "'L4', 'W1', 'cheville', NULL", "'L5', 'W2', 'boulon', 0", "'L6', 'W2', 'rondelle', -3",
            "'L7', 'W3', 'rondelle', -10", "'L8', 'W3', 'vis', 5", "'L9', 'W4', 'vis', 70", "'L10', 'W4', 'clou', 15",
            "'L11', 'W4', 'boulon', 15");
        applied(metric(METRIC, ENTITY, SPEC));
        applied(metric(MAT, ENTITY, "materialize: true\n" + SPEC));

        assertThat(materializer.materialize(due(MAT))).isEqualTo(PUBLISHED);

        String order = " ORDER BY warehouse, article";
        List<List<String>> live = read("SELECT * FROM " + VIEW + order);
        assertThat(live).hasSize(11);
        assertThat(read("SELECT * FROM " + MetricCompiler.viewName(MAT) + order)).isEqualTo(live);
        assertThat(columns(MetricCompiler.viewName(MAT))).isEqualTo(columns(VIEW));
    }

    /**
     * An entity re-apply compiles each metric over it again from its stored YAML, the preset expanded again: both
     * metrics valid at version 2, every across column back in its order and type, every row's values as before.
     */
    @Test
    void anEntityReapplyKeepsTheAcrossColumns() {
        rows("'L1', 'W1', 'vis', 50", "'L2', 'W1', 'clou', 40", "'L3', 'W1', 'boulon', 10");
        applied(metric(METRIC, ENTITY, SPEC));
        applied(metric(MAT, ENTITY, "materialize: true\n" + SPEC));
        String everyRow = "SELECT * FROM " + VIEW + " ORDER BY warehouse, article";
        List<List<String>> before = read(everyRow);

        entity(STOCK);

        for (String metric : List.of(METRIC, MAT))
            assertThat(store.find(TENANT, metric)).as(metric).hasValueSatisfying(s -> {
                assertThat(s.status()).isEqualTo("valid");
                assertThat(s.definitionVersion()).isEqualTo(2);
            });
        List<String> live = columns(VIEW);
        assertThat(live).containsExactly("warehouse text", "article text", "consumption_value numeric",
            "weight numeric", "weight_total numeric", "position bigint", "position_population bigint",
            "abc_class text", "abc_class_before numeric", "abc_class_count bigint", "abc_class_count_share numeric",
            "abc_class_share numeric", "abc_class_population bigint", "abc_class_unclassified bigint",
            "_disputed bigint");
        assertThat(columns(MetricCompiler.computeViewName(MAT))).isEqualTo(live);
        assertThat(columns(MetricCompiler.viewName(MAT))).isEqualTo(live);
        assertThat(read("SELECT article, abc_class FROM " + VIEW + " ORDER BY consumption_value DESC"))
            .containsExactly(List.of("vis", "A"), List.of("clou", "A"), List.of("boulon", "B"));
        assertThat(read(everyRow)).isEqualTo(before);
    }

    /**
     * A catalogue of 40,000 articles in one warehouse, read as a user reads it ({@link MetricReader#read}, its 5 s
     * timeout): the prior mass grows with the population, never with its square. The first row, {@code a1}, holds the
     * smallest amount: everything else lies before it, so it is C.
     */
    @Test
    void aCutOverFortyThousandGroupsReadsInTime() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, warehouse, article, amount) SELECT " + TENANT
            + ", 'L' || i, 'W1', 'a' || i, i FROM generate_series(1, 40000) i");
        applied(metric(METRIC, ENTITY, SPEC));

        MetricRows read = reader.read(TENANT, METRIC, ViewDataReader.MAX_ROWS);

        assertThat(read.truncated()).isTrue();
        assertThat(read.rows()).hasSize(ViewDataReader.MAX_ROWS);
        assertThat(read.rows().getFirst()).containsEntry("article", "a1").containsEntry("abc_class", "C")
            .containsEntry("abc_class_population", 40000L);
    }

    // --- quantile (#2191): the cut by headcount ---
    // Unconventional labels on purpose, Q1 written first and so the head: the declared order decides, no name is
    // special. The docs and the demo write the usual names, [Q4, Q3, Q2, Q1].

    private static final String QUANTILE_SPEC = """
        by: [warehouse, article]
        measures:
          consumption_value: { sum: amount, unit: EUR }
        across:
          within: [warehouse]
          quarter: { quantile: consumption_value, bounds: [25, 50, 75], labels: [Q1, Q2, Q3, Q4] }""";

    private static final String QUARTER = "SELECT article, quarter, " + numbers("quarter_before", "quarter_count",
        "quarter_count_share", "quarter_share", "quarter_population", "quarter_unclassified")
        + " FROM " + VIEW + " ORDER BY consumption_value DESC NULLS LAST, article";

    /** Four groups, one per quarter: the prior headcount is 0, 25, 50, 75; the first label is the head. */
    @Test
    void aQuantileCutsByHeadcount() {
        rows("'L1', 'W1', 'vis', 40", "'L2', 'W1', 'clou', 30", "'L3', 'W1', 'boulon', 20", "'L4', 'W1', 'rondelle', 10");
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC));

        assertThat(read(QUARTER)).containsExactly(
            List.of("vis", "Q1", "0", "1", "25", "40", "4", "0"),
            List.of("clou", "Q2", "25", "1", "25", "30", "4", "0"),
            List.of("boulon", "Q3", "50", "1", "25", "20", "4", "0"),
            List.of("rondelle", "Q4", "75", "1", "25", "10", "4", "0"));
    }

    /** The two peers at 30 share their prior headcount, 0: both Q1, where the second alone would start at 25. */
    @Test
    void quantileTiePeersShareAClass() {
        rows("'L1', 'W1', 'clou', 30", "'L2', 'W1', 'vis', 30", "'L3', 'W1', 'boulon', 20", "'L4', 'W1', 'rondelle', 10");
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC));

        assertThat(read(QUARTER)).containsExactly(
            List.of("clou", "Q1", "0", "2", "50", "66.67", "4", "0"),
            List.of("vis", "Q1", "0", "2", "50", "66.67", "4", "0"),
            List.of("boulon", "Q3", "50", "1", "25", "22.22", "4", "0"),
            List.of("rondelle", "Q4", "75", "1", "25", "11.11", "4", "0"));
    }

    /** A whole population of peers: nobody lies before anybody, every group is the head. */
    @Test
    void aWholePartitionOfPeersIsTheHead() {
        rows("'L1', 'W1', 'boulon', 5", "'L2', 'W1', 'clou', 5", "'L3', 'W1', 'vis', 5");
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC));

        assertThat(read(QUARTER)).extracting(r -> r.subList(1, 6))
            .containsOnly(List.of("Q1", "0", "3", "100", "100"));
    }

    /**
     * Zero and a negative are in a quantile's population, a null is not and is counted. The total, 40, is positive,
     * so each class's value share stands, beyond 100 for the head and below 0 for the negative one, as share: says.
     */
    @Test
    void zeroAndNegativeAreInTheQuantilePopulationNullIsNot() {
        rows("'L1', 'W1', 'vis', 50", "'L2', 'W1', 'boulon', 0", "'L3', 'W1', 'rondelle', -10",
            "'L4', 'W1', 'cheville', NULL");
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC));

        assertThat(read(QUARTER)).containsExactly(
            List.of("vis", "Q1", "0", "1", "33.33", "125", "3", "1"),
            List.of("boulon", "Q2", "33.33", "1", "33.33", "0", "3", "1"),
            List.of("rondelle", "Q3", "66.67", "1", "33.33", "-25", "3", "1"),
            Arrays.asList("cheville", null, null, null, null, null, "3", "1"));
    }

    /** W3's total is −20: the classes stand, their value shares are null, as share:'s over a non-positive total. */
    @Test
    void aQuantileOverANonPositiveTotalHasNullShares() {
        rows("'L1', 'W3', 'vis', 10", "'L2', 'W3', 'rondelle', -30");
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC));

        assertThat(read(QUARTER)).containsExactly(
            Arrays.asList("vis", "Q1", "0", "1", "50", null, "2", "0"),
            Arrays.asList("rondelle", "Q3", "50", "1", "50", null, "2", "0"));
    }

    /** W2 holds only a null: a population of 0, its row unclassified; W1 is its own. */
    @Test
    void aQuantilePartitionWithNothingClassified() {
        rows("'L1', 'W1', 'vis', 10", "'L2', 'W2', 'boulon', NULL");
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC));

        assertThat(read("SELECT warehouse, " + QUARTER.substring("SELECT ".length()))).containsExactly(
            List.of("W1", "vis", "Q1", "0", "1", "100", "100", "1", "0"),
            Arrays.asList("W2", "boulon", null, null, null, null, null, "0", "1"));
    }

    /**
     * The table of {@code docs/apps/metrics-across.md}: the demo's orders by product, the usual quartile names written
     * head first, {@code [Q4, Q3, Q2, Q1]}, no {@code within} as in the demo. Q4, the upper quartile, holds 3 of the 11
     * products and 71.94 % of the value. Each row is read from the view and found in the page as it is written.
     */
    @Test
    void theDocsQuartileTableIsTheDemosOrders() {
        rows(MetricDemoFilesTest.demoOrders().stream()
            .map(o -> "'" + o[0] + "', 'W1', '" + o[1] + "', " + o[3]).toArray(String[]::new));
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC.replace("[Q1, Q2, Q3, Q4]", "[Q4, Q3, Q2, Q1]")
            .replace("  within: [warehouse]\n", "")));

        List<List<String>> rows = read("SELECT article, quarter, " + numbers("quarter_before", "quarter_share")
            + ", trim_scale(consumption_value)::text FROM " + VIEW + " ORDER BY consumption_value DESC");
        String page = MetricDemoFilesTest.read("docs/apps/metrics-across.md");
        for (List<String> r : rows)
            assertThat(page).contains("| " + r.get(0) + " | " + r.get(4) + " | " + r.get(2) + " | " + r.get(1) + " |");
        assertThat(rows).extracting(r -> r.subList(0, 4)).containsExactly(
            List.of("P-1008", "Q4", "0", "71.94"), List.of("P-1006", "Q4", "9.09", "71.94"),
            List.of("P-1002", "Q4", "18.18", "71.94"), List.of("P-1000", "Q3", "27.27", "25.3"),
            List.of("P-1009", "Q3", "36.36", "25.3"), List.of("P-1001", "Q3", "45.45", "25.3"),
            List.of("P-1010", "Q2", "54.55", "2.22"), List.of("P-1003", "Q2", "63.64", "2.22"),
            List.of("P-1004", "Q2", "72.73", "2.22"), List.of("P-1011", "Q1", "81.82", "0.55"),
            List.of("P-1005", "Q1", "90.91", "0.55"));
    }

    /** Every edge above in one set of movements, materialised: the published view equals the live one. */
    @Test
    void materialisedQuantileRowsEqualLiveRows() {
        rows("'L1', 'W1', 'clou', 30", "'L2', 'W1', 'vis', 30", "'L3', 'W1', 'boulon', 20", "'L4', 'W1', 'rondelle', 10",
            "'L5', 'W2', 'vis', 50", "'L6', 'W2', 'boulon', 0", "'L7', 'W2', 'rondelle', -10",
            "'L8', 'W2', 'cheville', NULL", "'L9', 'W3', 'vis', 10", "'L10', 'W3', 'rondelle', -30",
            "'L11', 'W4', 'boulon', NULL");
        applied(metric(METRIC, ENTITY, QUANTILE_SPEC));
        applied(metric(MAT, ENTITY, "materialize: true\n" + QUANTILE_SPEC));

        assertThat(materializer.materialize(due(MAT))).isEqualTo(PUBLISHED);

        String order = " ORDER BY warehouse, article";
        List<List<String>> live = read("SELECT * FROM " + VIEW + order);
        assertThat(live).hasSize(11);
        assertThat(read("SELECT * FROM " + MetricCompiler.viewName(MAT) + order)).isEqualTo(live);
        assertThat(columns(MetricCompiler.viewName(MAT))).isEqualTo(columns(VIEW));
    }

    /**
     * #2392: a quantile over an average beside one over a sum, live and materialised. Both classify and count; only
     * the sum's class carries a share of it. The average's would be a sum of averages: no column holds it.
     */
    @Test
    void aQuantileOverAnAverageCarriesNoShare() {
        rows("'L1', 'W1', 'vis', 40", "'L2', 'W1', 'vis', 20", "'L3', 'W1', 'clou', 25", "'L4', 'W1', 'boulon', 10");
        String spec = """
            by: [warehouse, article]
            measures:
              consumption_value: { sum: amount, unit: EUR }
              mean_amount: { avg: amount, unit: EUR }
            across:
              within: [warehouse]
              volume: { quantile: consumption_value, bounds: [50], labels: [TOP, LOW] }
              price: { quantile: mean_amount, bounds: [50], labels: [TOP, LOW] }""";
        applied(metric(METRIC, ENTITY, spec));
        applied(metric(MAT, ENTITY, "materialize: true\n" + spec));
        assertThat(materializer.materialize(due(MAT))).isEqualTo(PUBLISHED);

        for (String view : List.of(VIEW, MetricCompiler.viewName(MAT))) {
            assertThat(columns(view)).as(view).contains("volume_share numeric", "price_count bigint",
                    "price_count_share numeric")
                .noneMatch(c -> c.startsWith("price_share "));
            assertThat(read("SELECT article, price, price_count, " + numbers("price_count_share", "volume_share")
                + " FROM " + view + " ORDER BY mean_amount DESC, article")).as(view).containsExactly(
                    List.of("vis", "TOP", "2", "66.67", "89.47"),
                    List.of("clou", "TOP", "2", "66.67", "89.47"),
                    List.of("boulon", "LOW", "1", "33.33", "10.53"));
        }
    }

    // --- helpers ---

    private static String metric(String name, String entity, String spec) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Stock consumption
              source:
                entity: %s
            """.formatted(name, entity) + spec.indent(2);
    }

    private void applied(String yaml) {
        assertThat(compiler.apply(parser.parse(yaml), yaml, null, TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** Applied from the hub's own tenant, so shared, as {@link MetricApplyIT} does. */
    private void entity(String yaml) {
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    /** Movements of the tenant, each {@code line_no, warehouse, article, amount}. */
    private void rows(String... values) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, warehouse, article, amount) VALUES "
            + Stream.of(values).map(v -> "(" + TENANT + ", " + v + ")").collect(joining(", ")));
    }

    /** Each number column as text, rounded to 2 decimals and without trailing zeros: the % come at full scale. */
    private static String numbers(String... columns) {
        return Stream.of(columns).map(c -> "trim_scale(round(" + quoteIdent(c) + "::numeric, 2))::text")
            .collect(joining(", "));
    }

    /** The materialised metric's obligation for the tenant, which its apply wrote. */
    private Due due(String metric) {
        return Jdbc.queryOne(adminDs, "MetricAcrossIT.due", "SELECT tenant_id, metric, request_seq, "
            + "definition_version, attempts FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, metric);
            }, rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    /** The name and type of each column of {@code relation}, in their order. */
    private List<String> columns(String relation) {
        return Jdbc.query(adminDs, "MetricAcrossIT.columns", "SELECT a.attname || ' ' || format_type(a.atttypid, "
            + "a.atttypmod) FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass(?) AND a.attnum > 0 "
            + "AND NOT a.attisdropped ORDER BY a.attnum", ps -> ps.setString(1, relation), rs -> rs.getString(1));
    }

    /** Every row, each column as text, read as the Ask reads: the readonly pool, bound to the tenant. */
    private List<List<String>> read(String sql) {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, TENANT);
                return Jdbc.query(c, "MetricAcrossIT.read", sql, ps -> {}, MetricAcrossIT::row);
            }
        });
    }

    private static List<String> row(ResultSet rs) throws Exception {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
        return row;
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
