package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

/**
 * #2191: {@code GET /api/metrics/{name}} carries every distribution of a metric's cuts, read with its rows, and opens
 * one class of one partition. A table of movements by warehouse, article and day; the metric's population is one
 * warehouse (or one day): an ABC and a two-class quantile of the consumption value.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class MetricDistributionIT {

    private static final String TABLE = "t_dist2191";
    private static final String ENTITY = "acmedist2191";
    private static final List<String> METRICS = List.of("dist2191_wh", "dist2191_day", "dist2191_amount",
        "dist2191_plain", "dist2191_mat", "dist2191_avg");

    @Inject MetricViewCompiler compiler;
    @Inject MetricReader reader;
    @Inject MetricMaterializer materializer;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void movements() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_" + ENTITY, "line_no", "warehouse", "article", "day date",
            "amount numeric");
        String yaml = """
            kind: Entity
            name: AcmeDist2191
            scopes: [desk]
            match: [line_no]
            sources:
              - table: t_dist2191
                map: { line_no: line_no, warehouse: warehouse, article: article, day: day, amount: amount }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    @AfterEach
    void clean() {
        MetricReader real = ClientProxy.unwrap(reader);
        real.beforeLock = c -> {};
        real.betweenStatements = c -> {};
        for (String m : METRICS) {
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(m));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(m));
            sql("DELETE FROM core.metric_manifest WHERE name = '" + m + "'");
            sql("DELETE FROM core.metric_definition WHERE name = '" + m + "'");
        }
        sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + ENTITY));
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY + "'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    }

    private static final String ACROSS = """
          across:
            within: [%s]
            weight:    { share: value }
            abc_class: { preset: abc, of: value }
            quarter:   { quantile: value, bounds: [50], labels: [TOP, LOW] }
        """;

    private static String metric(String name, String by, String within) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Consumption
              source:
                entity: AcmeDist2191
              by: [%s]
              measures:
                value: { sum: amount, unit: EUR }
            """.formatted(name, by) + (within == null ? "" : ACROSS.formatted(within));
    }

    /**
     * W1 holds three articles (50, 40, 10), W2 one, "W:3" one, the empty warehouse one, the null warehouse one: five
     * partitions, ordered by key, the null one last.
     */
    private void fivePartitions() {
        rows("('L1', 'W1', 'vis', DATE '2026-08-01', 50)", "('L2', 'W1', 'clou', DATE '2026-08-01', 40)",
            "('L3', 'W1', 'boulon', DATE '2026-08-02', 10)", "('L4', 'W2', 'ecrou', DATE '2026-08-02', 30)",
            "('L5', 'W:3', 'x', DATE '2026-08-03', 5)", "('L6', '', 'y', DATE '2026-08-03', 7)",
            "('L7', NULL, 'z', DATE '2026-08-03', 9)");
        applied(metric("dist2191_wh", "warehouse, article", "warehouse"));
    }

    private static JsonPath get(String metric, Object... params) {
        RequestSpecification r = user();
        for (int i = 0; i < params.length; i += 2) r = r.queryParam((String) params[i], params[i + 1]);
        return r.get("/api/metrics/" + metric).then().statusCode(200).extract().jsonPath();
    }

    @Test
    void everyPartitionCarriesEveryCutWithEveryDeclaredLabel() {
        fivePartitions();

        JsonPath body = get("dist2191_wh");

        assertThat(body.getBoolean("distributionTruncated")).isFalse();
        assertThat(body.getList("distributions.within.warehouse")).containsExactly("", "W1", "W2", "W:3", null);
        String w1 = "distributions[1].cuts";
        assertThat(body.getList(w1 + ".entry")).containsExactly("abc_class", "quarter");
        assertThat(body.getList(w1 + ".measure")).containsExactly("value", "value");
        assertThat(body.getList(w1 + "[0].classes.label")).containsExactly("A", "B", "C");
        assertThat(body.getList(w1 + "[0].classes.count")).containsExactly(2, 1, 0);
        assertThat(body.getString(w1 + "[0].classes[0].countShare")).startsWith("66.66");
        assertThat(body.getDouble(w1 + "[0].classes[0].share")).isEqualTo(90.0);
        // C holds no article of W1: synthesised, 0 of the groups, 0 of the value
        assertThat(body.getDouble(w1 + "[0].classes[2].countShare")).isZero();
        assertThat(body.getDouble(w1 + "[0].classes[2].share")).isZero();
        assertThat(body.getInt(w1 + "[0].population")).isEqualTo(3);
        assertThat(body.getInt(w1 + "[0].unclassified")).isZero();
        assertThat(body.getList(w1 + "[1].classes.count")).containsExactly(2, 1);
        // the rows are the first page as today, untouched by the distributions
        assertThat(body.getList("rows")).hasSize(7);
    }

    @Test
    void aClassOfAPartitionNarrowsTheRowsNeverTheDistributions() {
        fivePartitions();

        JsonPath a = get("dist2191_wh", "class", "abc_class:A", "within.warehouse", "W1");
        assertThat(a.getList("rows.article")).containsExactly("vis", "clou");
        assertThat(a.getList("distributions")).hasSize(5);
        assertThat(a.getBoolean("truncated")).isFalse();
        // W2 has no B: no rows, the whole distribution all the same
        JsonPath none = get("dist2191_wh", "class", "abc_class:B", "within.warehouse", "W2");
        assertThat(none.getList("rows")).isEmpty();
        assertThat(none.getList("distributions")).hasSize(5);
    }

    @Test
    void aPartitionIsSelectedByItsOwnTextEvenAColonAnEmptyStringOrNull() {
        fivePartitions();
        JsonPath body = get("dist2191_wh");
        assertThat(body.getList("distributions.selector.warehouse")).containsExactly("", "W1", "W2", "W:3", null);

        assertThat(get("dist2191_wh", "class", "abc_class:A", "within.warehouse", "W:3").getList("rows.article"))
            .containsExactly("x");
        assertThat(get("dist2191_wh", "class", "abc_class:A", "within.warehouse", "").getList("rows.article"))
            .containsExactly("y");
        assertThat(get("dist2191_wh", "class", "abc_class:A", "withinNull", "warehouse").getList("rows.article"))
            .containsExactly("z");
    }

    @Test
    void aDateAndANumericKeyRoundTripThroughTheirSelector() {
        rows("('L1', 'W1', 'vis', DATE '2026-08-01', 12345678901234567.89)",
            "('L2', 'W1', 'clou', DATE '2026-08-01', 40)");
        applied(metric("dist2191_day", "day, article", "day"));
        applied(metric("dist2191_amount", "amount, article", "amount").replace("value: { sum: amount, unit: EUR }",
            "value: { sum: amount, unit: EUR }\n    n: { count: rows }"));

        JsonPath day = get("dist2191_day");
        assertThat(day.getString("distributions[0].selector.day")).isEqualTo("2026-08-01");
        // vis carries nearly all of the day's value: A alone, clou is C
        assertThat(get("dist2191_day", "class", "abc_class:A", "within.day", "2026-08-01").getList("rows.article"))
            .containsExactly("vis");
        assertThat(get("dist2191_day", "class", "abc_class:C", "within.day", "2026-08-01").getList("rows.article"))
            .containsExactly("clou");

        JsonPath amount = get("dist2191_amount");
        assertThat(amount.getList("distributions.selector.amount")).contains("12345678901234567.89");
        assertThat(get("dist2191_amount", "class", "abc_class:A", "within.amount", "12345678901234567.89")
            .getList("rows.article")).containsExactly("vis");

        user().queryParam("class", "abc_class:A").queryParam("within.day", "2026-13-45")
            .get("/api/metrics/dist2191_day").then().statusCode(400)
            .body("error", containsString("within.day")).body("error", not(containsString("2026-13-45")));
    }

    /** 10 and 10.0 are one partition for PostgreSQL: one chip, one selector, opening both of its articles. */
    @Test
    void aNumericKeyIsOnePartitionWhateverItsScale() {
        rows("('L1', 'W1', 'vis', DATE '2026-08-01', 10)", "('L2', 'W1', 'clou', DATE '2026-08-01', 10.0)");
        applied(metric("dist2191_amount", "amount, article", "amount"));

        JsonPath body = get("dist2191_amount");
        assertThat(body.getList("distributions")).hasSize(1);
        assertThat(body.getString("distributions[0].selector.amount")).isEqualTo("10");
        assertThat(get("dist2191_amount", "class", "abc_class:A", "within.amount", "10").getList("rows.article"))
            .containsExactlyInAnyOrder("vis", "clou");
    }

    @Test
    void aSelectorItCannotReadIs400() {
        fivePartitions();
        user().queryParam("class", "abc_class:Z").queryParam("within.warehouse", "W1")
            .get("/api/metrics/dist2191_wh").then().statusCode(400).body("error", containsString("class"));
        user().queryParam("class", "abc_class:A").get("/api/metrics/dist2191_wh").then().statusCode(400)
            .body("error", containsString("within.warehouse"));
    }

    /**
     * #2392: a quantile over an average has no value share column. Its distribution serves its counts, and no share
     * of the value: a null, never a SQL error on a column the view does not have.
     */
    @Test
    void aQuantileOverAnAverageServesItsCountsAndNoShare() {
        fivePartitions();
        applied(metric("dist2191_avg", "warehouse, article", null).replace("    value: { sum: amount, unit: EUR }\n",
            "    value: { avg: amount, unit: EUR }\n") + """
              across:
                within: [warehouse]
                price: { quantile: value, bounds: [50], labels: [TOP, LOW] }
            """);

        JsonPath body = get("dist2191_avg");
        String w1 = "distributions[1].cuts[0]";
        assertThat(body.getString(w1 + ".entry")).isEqualTo("price");
        assertThat(body.getList(w1 + ".classes.label")).containsExactly("TOP", "LOW");
        assertThat(body.getList(w1 + ".classes.count")).containsExactly(2, 1);
        assertThat(body.getList(w1 + ".classes.share")).containsExactly(null, null);
        assertThat(body.getMap("rows[0]")).doesNotContainKey("price_share").containsKey("price_count_share");
    }

    @Test
    void aMetricWithoutACutKeepsItsBody() {
        rows("('L1', 'W1', 'vis', DATE '2026-08-01', 50)");
        applied(metric("dist2191_plain", "warehouse, article", null));

        user().get("/api/metrics/dist2191_plain").then().statusCode(200)
            .body("$", not(hasKey("distributions"))).body("$", not(hasKey("distributionTruncated")));
        user().queryParam("class", "x:A").get("/api/metrics/dist2191_plain").then().statusCode(400);
    }

    /**
     * 300 warehouses of one article. Each partition renders 3 + 2 = 5 class figures (every declared label of both cuts):
     * 100 whole partitions fit the 500 figures, never more.
     */
    @Test
    void theSynthesisDropsWholePartitionsPastItsBound() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, warehouse, article, day, amount) SELECT 1, "
            + "'L' || g, 'W' || lpad(g::text, 3, '0'), 'a', DATE '2026-08-01', g FROM generate_series(1, 300) g");
        applied(metric("dist2191_wh", "warehouse, article", "warehouse"));

        JsonPath body = get("dist2191_wh");
        assertThat(body.getBoolean("distributionTruncated")).isTrue();
        assertThat(body.getList("distributions")).hasSize(100);
        assertThat(body.getList("distributions[99].cuts")).hasSize(2);
        assertThat(body.getList("distributions.cuts.classes.label").stream()
            .mapToInt(l -> ((List<?>) l).stream().mapToInt(c -> ((List<?>) c).size()).sum()).sum()).isEqualTo(500);
    }

    /** A re-apply that drops a cut between the plan and the lock: changed meanwhile, never a SQL error on its columns. */
    @Test
    void aReapplyBetweenThePlanAndTheLockIsChangedMeanwhile() {
        fivePartitions();
        String without = metric("dist2191_wh", "warehouse, article", "warehouse")
            .replace("    quarter:   { quantile: value, bounds: [50], labels: [TOP, LOW] }\n", "");
        ClientProxy.unwrap(reader).beforeLock = c -> CompletableFuture.runAsync(() -> applied(without),
            TestThreads.OWN).join();

        user().get("/api/metrics/dist2191_wh").then().statusCode(409).body("error", containsString("changed"));
    }

    /** The rows' statement gets what the distribution's left, never a fresh budget: spent, it is the timeout's 503. */
    @Test
    void theRowsGetWhatIsLeftOfTheBudget() {
        fivePartitions();
        ClientProxy.unwrap(reader).betweenStatements = c -> Thread.sleep(5_200);

        user().get("/api/metrics/dist2191_wh").then().statusCode(503).body("error", containsString("5 s"));
    }

    @Test
    void aMaterialisedMetricServesTheLiveDistributions() {
        fivePartitions();
        applied(metric("dist2191_mat", "warehouse, article", "warehouse").replace("  title:", "  materialize: true\n  title:"));
        assertThat(materializer.materialize(due("dist2191_mat"))).isEqualTo(MaterializeOutcome.PUBLISHED);

        assertThat(get("dist2191_mat").getList("distributions")).isEqualTo(get("dist2191_wh").getList("distributions"));
    }

    // --- helpers ---

    private static RequestSpecification user() {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_user", "scope:desk"), null, 1L));
    }

    private void applied(String yaml) {
        assertThat(compiler.apply(parser.parse(yaml), yaml, null, 1L)).isInstanceOf(MetricApplyResult.Applied.class);
    }

    private void rows(String... values) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, warehouse, article, day, amount) VALUES "
            + Stream.of(values).map(v -> "(1, " + v.substring(1)).collect(Collectors.joining(", ")));
    }

    private Due due(String metric) {
        return Jdbc.queryOne(adminDs, "MetricDistributionIT.due", "SELECT tenant_id, metric, request_seq, "
            + "definition_version, attempts FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?",
            ps -> ps.setString(1, metric),
            rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
