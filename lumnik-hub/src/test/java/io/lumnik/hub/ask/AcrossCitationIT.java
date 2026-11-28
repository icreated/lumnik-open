package io.lumnik.hub.ask;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.MetricCitation;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricDemoFilesTest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * #2161: an answer over a metric with {@code across} is cited by the facts its rows show, as any metric's answer
 * (#2180). The card lists every across column of the view apart from its measures, so a row showing a class, its size,
 * its shares or a rank read as they are is cited for those columns, and a value computed under a name of its own only
 * for a measure (#2187); a measure shown under an across column's name is an alias swap, and a count of classes is a
 * count, whatever it equals. The demo's twelve orders, by product code: 11 codes, 12928.24 EUR;
 * A holds P-1008, P-1006, P-1002 and P-1000. The model is a mock: the SQL is seeded, and the agent runs it as an ask
 * does.
 *
 * <p>Under {@link ReadonlyTransactionsProfile}, as {@link MetricCitationIT}: production enlists the Ask's connection in
 * the read's transaction, which is what the probe is claimed to run in; %test does not.
 */
@QuarkusTest
@TestProfile(ReadonlyTransactionsProfile.class)
class AcrossCitationIT {

    private static final long TENANT = 1L;
    private static final String SCOPE = "across2161";
    private static final String TABLE = "t_across2161";
    private static final String ENTITY_VIEW = "v_acrossproducts2161";
    private static final String METRIC = "across2161_abc";
    private static final String VIEW = "connector.metric_" + METRIC;

    private static final String ENTITY_YAML = """
        kind: Entity
        name: AcrossProducts2161
        scopes: [across2161]
        match: [order_no]
        sources:
          - table: t_across2161
            map: { order_no: order_no, code: code, amount: amount }
        """;

    private static final String METRIC_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: across2161_abc
        spec:
          scope: across2161
          title: Products by order value
          source:
            entity: AcrossProducts2161
          by: [code]
          measures:
            order_value: { sum: amount, unit: EUR }
          across:
            weight:    { share: order_value }
            position:  { rank: order_value }
            abc_class: { preset: abc, of: order_value }
        """;

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore cards;
    @Inject MetricSchemaBuilder metricSchemas;
    @Inject MetricViewCompiler metrics;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @InjectMock @Analytic ChatPort chatPort;

    @BeforeEach
    void theDemoOrdersTheirMetricAndTheCard() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "order_no", "code", "amount numeric");
        List<String[]> orders = MetricDemoFilesTest.demoOrders();
        assertThat(orders).as("the demo's orders").hasSize(12);
        for (String[] o : orders)
            Jdbc.update(adminDs, "AcrossCitationIT.seed", "INSERT INTO connector." + TABLE
                + " (tenant_id, order_no, code, amount) VALUES (?, ?, ?, ?::numeric)", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, o[0]);
                    ps.setString(3, o[1]);
                    ps.setString(4, o[3]);
                });
        // through the door, as MetricCitationIT: it is what tells the entity registry
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY_YAML).post("/api/entities/apply").then().statusCode(200);
        assertThat(metrics.apply(new MetricManifestParser().parse(METRIC_YAML), METRIC_YAML, null, TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
        cards.save(TENANT, SCOPE, new SchemaCard(SCOPE, metricSchemas.resolve(TENANT, SCOPE)));
    }

    @AfterEach
    void clean() {
        sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(METRIC));
        sql("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        sql("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        sql("DROP VIEW IF EXISTS connector." + quoteIdent(ENTITY_VIEW));
        sql("DELETE FROM connector.entity_manifest WHERE name = 'acrossproducts2161'");
        sql("DELETE FROM connector.dynamic_table WHERE table_name = '" + TABLE + "'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.schema_card WHERE scope = '" + SCOPE + "'");
    }

    /**
     * The distribution read as the card says, its repeated columns once per class: each row sits on a row of its
     * class, so the class, its size and its two shares are cited, each by the cut's definition and its meaning.
     */
    @Test
    void theDistributionReadIsCited() {
        AskResult r = ask("SELECT DISTINCT abc_class, abc_class_count, abc_class_count_share, abc_class_share FROM "
            + VIEW, "Here they are.");

        assertThat(r.rows()).extracting(AcrossCitationIT::shown).containsExactlyInAnyOrder(
            List.of("A", "4", "36.36", "86.55"), List.of("B", "2", "18.18", "10.68"),
            List.of("C", "5", "45.45", "2.77"));
        assertThat(r.metrics()).as(r.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(METRIC);
            assertThat(m.measures()).extracting(CitedMeasure::column)
                .containsExactly("abc_class", "abc_class_count", "abc_class_count_share", "abc_class_share");
            assertThat(measure(m, "abc_class_count").definition()).endsWith(": groups in this class");
            assertThat(measure(m, "abc_class_share").unit()).isEqualTo("%");
        });
    }

    /** The class shown beside its products: each row's code and class sit on one row, cited for the class. */
    @Test
    void theClassShownBesideItsProductsIsCited() {
        AskResult r = ask("SELECT code, abc_class FROM " + VIEW + " WHERE abc_class = 'A'", "Here they are.");

        assertThat(r.rows()).extracting(row -> row.get("code"))
            .containsExactlyInAnyOrder("P-1008", "P-1006", "P-1002", "P-1000");
        assertThat(r.metrics()).as(r.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .extracting("column").containsExactly("abc_class");
    }

    /** The products of a class, their codes alone: a dimension holds them, no measure, so nothing is cited. */
    @Test
    void theKeyAloneIsNotCited() {
        AskResult r = ask("SELECT code FROM " + VIEW + " WHERE abc_class = 'A'", "Here they are.");

        assertThat(r.rowCount()).as(r.answer()).isEqualTo(4);
        assertThat(r.metrics()).as(r.sql()).isEmpty();
    }

    /**
     * Each product's order value under the name of its share: an alias swap, since the share is a column of the view,
     * so nothing is cited. The same value under its own name is.
     */
    @Test
    void aMeasureShownUnderAnAcrossNameIsNotCited() {
        AskResult swapped = ask("SELECT code, order_value AS weight FROM " + VIEW, "Here they are.");
        AskResult own = ask("SELECT code, order_value FROM " + VIEW, "Here they are.");

        assertThat(swapped.rowCount()).as(swapped.answer()).isEqualTo(11);
        assertThat(swapped.metrics()).as(swapped.sql()).isEmpty();
        assertThat(own.metrics()).as(own.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .extracting("column").containsExactly("order_value");
    }

    /**
     * A count of the view's rows by class counts its groups, never the class's size, though here it equals it on every
     * row: it runs and answers, and nothing is cited.
     */
    @Test
    void aCountByClassIsNeverCited() {
        AskResult r = ask("SELECT abc_class, count(*) FROM " + VIEW + " GROUP BY abc_class", "Here they are.");

        assertThat(r.abstained()).as(r.answer()).isFalse();
        assertThat(r.rows()).extracting(AcrossCitationIT::shown)
            .containsExactlyInAnyOrder(List.of("A", "4"), List.of("B", "2"), List.of("C", "5"));
        assertThat(r.metrics()).as(r.sql()).isEmpty();
    }

    /** A rank shown with its population, "3 of 11": both cited. */
    @Test
    void aRankIsCitedWithItsPopulation() {
        AskResult r = ask("SELECT code, position, position_population FROM " + VIEW + " WHERE code = 'P-1002'",
            "Here it is.");

        assertThat(r.rows()).singleElement().extracting(AcrossCitationIT::shown).isEqualTo(List.of("P-1002", "3", "11"));
        assertThat(r.metrics()).as(r.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .extracting("column").containsExactly("position", "position_population");
    }

    /**
     * #2187: a value computed under a name of its own sits in a declared measure only. The sum of the unclassified
     * products' order values is 0, an amount, which every row's count of unclassified groups also holds; the highest
     * rank is 11, which the population and the last rank hold: neither is cited, nor is it under the rank's own name,
     * which a computed value only borrows. The highest order value is a value of
     * the measure that states what it is: cited for it.
     */
    @Test
    void aComputedValueIsCitedByADeclaredMeasureOnly() {
        AskResult unclassified = ask("SELECT COALESCE(SUM(order_value), 0) AS total FROM " + VIEW
            + " WHERE abc_class IS NULL", "None.");
        AskResult lastRank = ask("SELECT max(position) AS last FROM " + VIEW, "Eleven.");
        AskResult namedRank = ask("SELECT max(position) AS position FROM " + VIEW, "Eleven.");
        AskResult top = ask("SELECT max(order_value) AS top FROM " + VIEW, "Here it is.");

        assertThat(unclassified.rows()).singleElement().extracting(AcrossCitationIT::shown).isEqualTo(List.of("0"));
        assertThat(unclassified.metrics()).as(unclassified.sql()).isEmpty();
        assertThat(lastRank.rows()).singleElement().extracting(AcrossCitationIT::shown).isEqualTo(List.of("11"));
        assertThat(lastRank.metrics()).as(lastRank.sql()).isEmpty();
        assertThat(namedRank.metrics()).as("named after the rank, still computed: " + namedRank.sql()).isEmpty();
        assertThat(top.metrics()).as(top.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .extracting("column").containsExactly("order_value");
    }

    /**
     * The head of the cut has nothing before it. Its prior mass is a numeric zero with the view's scale, and the answer
     * row holds a plain 0, never 0E-24: still the view's value, so it is cited.
     */
    @Test
    void theHeadsPriorMassReadsAPlainZeroAndIsCited() {
        AskResult r = ask("SELECT code, abc_class_before FROM " + VIEW + " WHERE code = 'P-1008'", "Here it is.");

        assertThat(r.rows()).singleElement().extracting(row -> row.get("abc_class_before")).hasToString("0");
        assertThat(r.metrics()).as(r.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .extracting("column").containsExactly("abc_class_before");
    }

    /**
     * A class filtered in the wrong case would answer "none": refused before it runs, naming the declared labels. The
     * model is asked once, for the SQL; nothing is phrased.
     */
    @Test
    void aLabelInTheWrongCaseIsRefusedBeforeItRuns() {
        AskResult r = ask("SELECT code, abc_class FROM " + VIEW + " WHERE abc_class = 'a'", "There are none.");

        assertThat(r.abstained()).isTrue();
        assertThat(r.answer()).isEqualTo(AskSentences.outOfDomainLabel("en", "abc_class", "a", List.of("A", "B", "C")));
        assertThat(r.rows()).isEmpty();
        assertThat(r.rowCount()).isZero();
        assertThat(r.metrics()).isEmpty();
        Mockito.verify(chatPort, Mockito.times(1)).chat(Mockito.anyString());
    }

    private AskResult ask(String sql, String answer) {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn(answer);
        return agent.ask(TENANT, SCOPE, "the ABC classes?", "en");
    }

    private static CitedMeasure measure(MetricCitation m, String column) {
        return m.measures().stream().filter(c -> c.column().equals(column)).findFirst().orElseThrow();
    }

    /** A row's cells as text, a number rounded to 2 decimals without trailing zeros: the % come at full scale. */
    private static List<String> shown(Map<String, Object> row) {
        return row.values().stream().map(cell -> cell instanceof Number n
            ? new BigDecimal(n.toString()).setScale(2, RoundingMode.HALF_EVEN).stripTrailingZeros().toPlainString()
            : String.valueOf(cell)).toList();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
