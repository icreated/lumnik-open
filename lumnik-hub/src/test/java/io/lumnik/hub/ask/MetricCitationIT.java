package io.lumnik.hub.ask;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.lumnik.extraction.spi.ask.MetricCitation;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricCitations;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MaterializeOutcome;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricObservation;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.lumnik.testkit.auth.TestIdentity;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * #2150: an answer whose every number is a value of the metric views it read cites them — the measures that hold those
 * numbers, their units and definitions, the version they came from, and whether a disputed row lies behind it. The
 * model is a mock: the SQL is seeded, and the agent runs it as an ask does.
 *
 * <p>Under {@link ReadonlyTransactionsProfile}, as {@code DisputedRowsSnapshotIT}: production enlists the Ask's
 * connection in the read's transaction, which is what the probe is claimed to run in; %test does not.
 */
@QuarkusTest
@TestProfile(ReadonlyTransactionsProfile.class)
class MetricCitationIT {

    private static final long TENANT = 1L;
    private static final long OTHER = 9L;
    private static final String SCOPE = "cite2150";
    private static final String TABLE = "t_cite2150";
    private static final String SECOND = "t_cite2150_b";
    private static final String PAYLOADS = "t_cite2150_payload";
    private static final String ENTITY_VIEW = "connector.v_acmecite2150";
    private static final String METRIC = "cite2150_open";
    private static final String NEIGHBOUR = "cite2150_more";
    private static final String CUSTOMERS = "cite2150_cust";
    private static final String WEIGHTS = "cite2150_weight";
    /** By segment and status (#2180): three claims, each two of them on some row. */
    private static final String PAIRS = "cite2150_pair";
    /** By month of a {@code timestamptz}, with its latest instant (#2180). */
    private static final String MONTHLY = "cite2150_month";
    /** A materialised metric (#2156), titled apart from the others so its sentence names it. */
    private static final String MAT = "cite2150_mat";
    private static final String MAT_VIEW = "connector.metric_" + MAT;
    private static final String VIEW = "connector.metric_" + METRIC;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000000002150");

    private static final String ENTITY_YAML = """
        kind: Entity
        name: AcmeCite2150
        scopes: [cite2150]
        match: [order_no]
        sources:
          - table: t_cite2150
            map: { order_no: order_no, status: status, amount: amount, segment: segment, customer_id: customer_id, weight: weight, seen_at: seen_at }
          - table: t_cite2150_b
            map: { order_no: order_no, amount: amount }
        """;

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore cards;
    @Inject EntitySchemaBuilder entitySchemas;
    @Inject MetricSchemaBuilder metricSchemas;
    @Inject MetricViewCompiler metrics;
    @Inject MetricCitations citations;
    @Inject MetricMaterializer materializer;
    @Inject MetricRefreshStore refreshes;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @InjectMock @Analytic ChatPort chatPort;

    private final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void aSharedEntityAMetricAndACard() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_acmecite2150", "order_no", "status", "amount numeric",
            "segment", "customer_id integer", "weight real", "seen_at timestamptz");
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmecite2150", "order_no", "amount numeric");
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O1', 'open', 10, 'retail'), (1, 'O2', 'open', 20, 'retail')");
        // through the door: it is what tells the entity registry, which the disputed-row plan reads
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY_YAML).post("/api/entities/apply").then().statusCode(200);
        apply(METRIC, "sum", TENANT);
        // the writer of the entity's two tables, with a landed run: what dates the answer (#2343: a table nobody writes
        // would leave it no date)
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + CONNECTOR + "', 1, 'cite2150', 'csv-file', '{}'::jsonb, true, ARRAY['cite2150'], "
            + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        sql("UPDATE connector.dynamic_table SET connector_id = '" + CONNECTOR + "' WHERE tenant_id = 1 "
            + "AND table_name IN ('" + TABLE + "', '" + SECOND + "')");
        landed("2026-11-20T08:00:00Z");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
    }

    @AfterEach
    void clean() {
        agent.betweenReadsForTest(null);
        agent.afterProbesForTest(null);
        for (String m : List.of(METRIC, NEIGHBOUR, CUSTOMERS, WEIGHTS, PAIRS, MONTHLY, MAT)) {
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(m));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(m));
            sql("DELETE FROM core.metric_manifest WHERE name = '" + m + "'");
            sql("DELETE FROM core.metric_definition WHERE name = '" + m + "'");
        }
        sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_acmecite2150"));
        sql("DELETE FROM connector.entity_manifest WHERE name = 'acmecite2150'");
        sql("DELETE FROM connector.connector_run WHERE connector_id = '" + CONNECTOR + "'");
        sql("DELETE FROM connector.dynamic_table WHERE table_name IN ('" + TABLE + "', '" + SECOND + "')");
        sql("DELETE FROM connector.connector WHERE id = '" + CONNECTOR + "'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DROP TABLE IF EXISTS connector." + SECOND);
        sql("DELETE FROM connector.dynamic_table WHERE table_name = '" + PAYLOADS + "'");
        sql("DROP TABLE IF EXISTS connector." + PAYLOADS);
        sql("DELETE FROM connector.schema_card WHERE scope = '" + SCOPE + "'");
    }

    @Test
    void askOverTheMetricCitesIt() {
        AtomicReference<String> after = afterProbes();

        AskResult r = ask("SELECT segment, total FROM " + VIEW, "Retail is open.");

        assertThat(after.get()).as("the read's own timeout, after a probe that succeeded").isEqualTo(USABLE);
        assertThat(r.answer()).isEqualTo("Retail is open.");
        assertThat(r.dataAsOf()).isEqualTo("2026-11-20T08:00:00Z");
        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(METRIC);
            assertThat(m.title()).isEqualTo("Open orders");
            assertThat(m.definitionVersion()).isEqualTo(1);
            assertThat(m.disputed()).isFalse();
            // only the measure read: orders is a measure of the metric too, and is not cited
            assertThat(m.measures()).containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment"));
        });
        assertThat(r.otherDoors()).doesNotContain(AskResult.DOOR_CONFLICTS);
    }

    @Test
    void aCountReadIsCitedWithoutAUnit() {
        AskResult r = ask("SELECT orders FROM " + VIEW, "Here they are.");

        assertThat(r.metrics()).singleElement().extracting(MetricCitation::measures).asList()
            .containsExactly(new CitedMeasure("orders", null, "count(rows), by segment"));
    }

    /**
     * Its dimension alone: a claim its row holds, but in no measure, so nothing is cited. A count of its groups is a
     * number the metric does not hold: probed, and not cited.
     */
    @Test
    void aReadOfNoneOfItsMeasuresIsNotCited() {
        List<Integer> probeRounds = new ArrayList<>();
        agent.betweenReadsForTest(() -> probeRounds.add(1));

        AskResult dimension = ask("SELECT segment FROM " + VIEW, "Retail.");
        // #2180: a text is a claim, so its row is looked for; a dimension alone still cites nothing
        assertThat(probeRounds).as("a text is a claim: probed").hasSize(1);
        AskResult groups = ask("SELECT count(*) FROM " + VIEW, "One segment.");

        assertThat(dimension.rowCount()).isEqualTo(1);
        assertThat(dimension.metrics()).isEmpty();
        assertThat(groups.abstained()).as(groups.answer()).isFalse();
        assertThat(groups.rows()).singleElement().satisfies(row -> assertThat(row.values()).containsExactly(1L));
        assertThat(groups.metrics()).isEmpty();
    }

    /**
     * Over a metric of two groups (retail: 30 EUR in 2 orders; wholesale: 7 EUR in 2 orders, whose amounts are no value
     * of the metric), a number the metric does not hold is computed, runs and answers, and is not cited: a mean, a
     * spread, a total over the groups, a total a join multiplies, an entity's own amount beside the metric. One of its
     * own values is cited: the highest, or the first by an order.
     */
    @Test
    void aNumberTheGroupedMetricDoesNotHoldIsNotCited() {
        twoGroups();

        AskResult mean = ask("SELECT avg(total) FROM " + VIEW, "18.5.");
        AskResult mixed = ask("SELECT total, avg(total) OVER () AS mean FROM " + VIEW, "30 and 7.");
        AskResult outside = ask("WITH t AS (SELECT total FROM " + VIEW + ") SELECT sum(total) FROM t", "37.");
        AskResult spread = ask("SELECT max(total) - min(total) AS spread FROM " + VIEW, "23.");
        AskResult inflated = ask("SELECT sum(m.total) FROM " + VIEW + " m JOIN " + ENTITY_VIEW + " o ON true", "148.");
        AskResult amounts = ask("SELECT o.amount FROM " + ENTITY_VIEW + " o JOIN " + VIEW + " m ON m.segment = o.segment",
            "Four amounts.");
        AskResult highest = ask("SELECT max(total) FROM " + VIEW, "30.");
        AskResult first = ask("SELECT segment, total FROM " + VIEW + " ORDER BY total DESC LIMIT 1", "Retail, 30.");

        assertThat(mean.abstained()).as(mean.answer()).isFalse();
        assertThat(mean.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("avg")).isEqualByComparingTo("18.5"));
        assertThat(spread.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("spread")).isEqualByComparingTo("23"));
        assertThat(inflated.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("sum")).isEqualByComparingTo("148"));
        assertThat(amounts.rowCount()).isEqualTo(4);
        for (AskResult r : List.of(mean, mixed, outside, spread, inflated, amounts))
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        for (AskResult r : List.of(highest, first))
            assertThat(r.metrics()).as(r.sql()).singleElement().extracting(MetricCitation::measures).asList()
                .containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment"));
    }

    /** Over a metric of one row, its sum is its own value: cited. */
    @Test
    void aSumOverAOneRowMetricIsCited() {
        twoGroups();
        apply(NEIGHBOUR, "sum", TENANT, "");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));

        AskResult r = ask("SELECT SUM(\"total\") AS \"open_amount\" FROM connector.metric_" + NEIGHBOUR, "37.");

        assertThat(r.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("open_amount")).isEqualByComparingTo("37"));
        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(NEIGHBOUR);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
    }

    /**
     * A disputed group is still the metric's figure: cited, said as disputed, whichever group the answer reads. The
     * dispute is the view's (a group of it counts a disputed row), as the disputed column says it.
     */
    @Test
    void aDisputedGroupIsStillCitedAsDisputed() {
        twoGroups();
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");   // retail's

        AskResult r = ask("SELECT total FROM " + VIEW + " WHERE segment = 'wholesale'", "7.");

        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.disputed()).isTrue();
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
        assertThat(r.otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /**
     * A metric of many groups is no limit (#2150 round 4): 12 000 customers, each its own total; the answer for
     * customer 42 is checked against the values the probe finds among its own cells, and cited.
     */
    @Test
    void aMetricOfManyGroupsIsCited() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, customer_id) SELECT 1, "
            + "'C' || g, 'open', g + 0.5, 'bulk', g FROM generate_series(1, 12000) AS g");
        apply(CUSTOMERS, "sum", TENANT, "by: [customer_id]");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));

        AskResult r = ask("SELECT customer_id, total FROM connector.metric_" + CUSTOMERS + " WHERE customer_id = 42",
            "42.5.");

        assertThat(r.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("42.5"));
        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(CUSTOMERS);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
    }

    /**
     * A metric grouped by a digit-only text code (an account): the code reaches the answer as text that reads as a
     * number, and the view's text column holds it as text. Cited. Cast to a number, it is a claim of another family,
     * which the text column never holds: not cited.
     */
    @Test
    void aMetricGroupedByADigitOnlyTextCodeIsCited() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O7', 'open', 6, '401000')");

        AskResult r = ask("SELECT segment AS account, total FROM " + VIEW + " WHERE segment = '401000'", "6.");
        AskResult cast = ask("SELECT segment::int AS account, total FROM " + VIEW + " WHERE segment = '401000'", "6.");

        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row.get("account")).isEqualTo("401000"));
        assertThat(r.metrics()).as(r.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment"));
        assertThat(cast.rows()).singleElement().satisfies(row -> assertThat(row.get("account")).isEqualTo(401000));
        assertThat(cast.metrics()).as(cast.sql()).isEmpty();
    }

    /**
     * A {@code real} measure is compared as PostgreSQL casts it to {@code numeric}, as the answer's {@code Float} is
     * read: 0.1 is cited. A number no {@code real} holds ({@code 1E+400}) beside it never fails the probe: it is not
     * the metric's, so nothing is cited, and nothing is said disputed. The compiler makes every measure a
     * {@code numeric} or a {@code bigint} (the entity's numbers are, #1338), so the view is rebuilt here by hand with a
     * {@code real} measure, its version and its dispute column, as a view made elsewhere would be.
     */
    @Test
    void aRealMeasureIsComparedAsItsPrintedValue() {
        sql("UPDATE connector." + TABLE + " SET weight = 0.1 WHERE order_no = 'O1'");
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: cite2150
              title: Weights
              source:
                entity: AcmeCite2150
              by: [segment]
              measures:
                weight: { sum: weight, unit: kg }
            """.formatted(WEIGHTS);
        assertThat(metrics.apply(parser.parse(yaml), yaml, null, TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        String view = "connector.metric_" + WEIGHTS;
        String compiled = MetricCompiler.viewName(WEIGHTS);
        sql("DROP VIEW " + compiled);
        sql("CREATE VIEW " + compiled + " WITH (security_invoker = true) AS SELECT segment, sum(weight)::real AS weight, "
            + "0::bigint AS \"_disputed\" FROM " + ENTITY_VIEW + " GROUP BY segment");
        sql("COMMENT ON VIEW " + compiled + " IS 'lumnik metric v1'");
        sql("GRANT SELECT ON " + compiled + " TO lumnik_app");
        sql("DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN "
            + "GRANT SELECT ON " + compiled + " TO lumnik_readonly; END IF; END $$");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));

        AskResult weight = ask("SELECT weight FROM " + view + " WHERE segment = 'retail'", "0.1.");
        AskResult huge = ask("SELECT weight, '1E+400' AS huge FROM " + view + " WHERE segment = 'retail'", "0.1.");

        assertThat(Jdbc.queryOne(adminDs, "MetricCitationIT.weightType", "SELECT format_type(atttypid, atttypmod) "
            + "FROM pg_attribute WHERE attrelid = to_regclass(?) AND attname = 'weight'", ps -> ps.setString(1, view),
            rs -> rs.getString(1))).as("the measure's type").contains("real");
        assertThat(weight.rows()).singleElement().satisfies(row -> assertThat(row.get("weight")).isEqualTo(0.1f));
        assertThat(weight.metrics()).as(weight.sql()).singleElement().satisfies(m ->
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("weight"));
        assertThat(huge.metrics()).as(huge.sql()).isEmpty();
        assertThat(huge.otherDoors()).doesNotContain(AskResult.DOOR_CONFLICTS);
    }

    /**
     * A count over a metric with groups counts its groups, never its figure: the query runs and answers, and the
     * metric is not cited, even when the count equals one of its values (2 groups, 2 orders each). A count of another
     * table beside the metric leaves the metric's witness as it is.
     */
    @Test
    void aCountOverAGroupedMetricIsNeverCited() {
        twoGroups();

        AskResult groups = ask("SELECT count(*) FROM " + VIEW, "2 segments.");
        AskResult other = ask("SELECT total, (SELECT count(*) FROM " + ENTITY_VIEW + " WHERE segment = 'retail') AS n FROM "
            + VIEW + " WHERE segment = 'retail'", "30, in 2 orders.");

        assertThat(groups.abstained()).as(groups.answer()).isFalse();
        assertThat(groups.rows()).singleElement().satisfies(row -> assertThat(row.values()).containsExactly(2L));
        assertThat(groups.metrics()).as(groups.sql()).isEmpty();
        assertThat(other.metrics()).as(other.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .extracting("column").containsExactly("total", "orders");
    }

    /**
     * A count over one metric beside another's figure: the count equals a value of the other metric (2 groups; 2
     * orders a group), and still nothing is cited: a count at a metric's depth cancels every witness of the answer.
     */
    @Test
    void aCountOverAMetricCancelsEveryWitnessOfTheAnswer() {
        twoGroups();
        apply(NEIGHBOUR, "sum", TENANT);
        saveCard(both());

        AskResult r = ask("SELECT (SELECT count(*) FROM " + VIEW + ") AS n, (SELECT total FROM connector.metric_"
            + NEIGHBOUR + " WHERE segment = 'retail') AS t", "2 segments, 30.");

        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row.values()).containsExactly(2L,
            new BigDecimal("30")));
        assertThat(r.metrics()).as(r.sql()).isEmpty();
    }

    /**
     * A cell no witness reads (a json beside the metric's figure) cancels the citation, never the dispute: the metric is
     * still probed for it, and named, disputed, with the conflicts door.
     */
    @Test
    void aVetoedCellLeavesTheDisputeSaid() throws Exception {
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");
        EntitySourceTableFixture.create(adminDs, PAYLOADS, "v_cite2150_payload", "payload jsonb");
        sql("INSERT INTO connector." + PAYLOADS + " (tenant_id, payload) VALUES (1, '{\"note\": \"due\"}')");
        List<SchemaCard.Table> tables = new ArrayList<>(both());
        tables.add(new SchemaCard.Table("connector." + PAYLOADS, "Payloads",
            List.of(new SchemaCard.Column("payload", "jsonb", "payload"))));
        saveCard(tables);

        AskResult r = ask("SELECT m.total, o.payload FROM " + VIEW + " m, connector." + PAYLOADS + " o LIMIT 1",
            "Here it is.");

        assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
        assertThat(r.metrics()).as(r.sql()).containsExactly(new MetricCitation(METRIC, METRIC, 1, true, List.of()));
        assertThat(r.otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /**
     * A disputed metric the answer does not cite (here one number is a scaled total) is still named, disputed, with no
     * measure, and the conflicts door opens: a disputed figure never reads as clean.
     */
    @Test
    void aDisputedMetricTheAnswerDoesNotCiteIsStillNamed() {
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");

        AskResult r = ask("SELECT total, total * 1.2 AS ttc FROM " + VIEW + " WHERE segment = 'retail'", "Here it is.");

        assertThat(r.metrics()).as(r.sql()).containsExactly(new MetricCitation(METRIC, METRIC, 1, true, List.of()));
        assertThat(r.otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /**
     * A number inside a text (a unit, a % sign, separators) is checked too: as no value of the metric nor any text it
     * holds, it cancels the metric line. A text code the view holds ({@code R2}) is witnessed as text.
     */
    @Test
    void aNumberInsideATextIsCheckedToo() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O8', 'open', 9, 'R2')");

        AskResult formatted = ask("SELECT to_char(total * 1.2, 'FM9G999D00') || ' EUR' AS ttc, total FROM " + VIEW
            + " WHERE segment = 'retail'", "36.00 EUR, 30.");
        AskResult percent = ask("SELECT round(total * 100 / 39) || ' %' AS share, total FROM " + VIEW
            + " WHERE segment = 'retail'", "77 %, 30.");
        AskResult code = ask("SELECT segment, total FROM " + VIEW + " WHERE segment = 'R2'", "R2: 9.");

        for (AskResult r : List.of(formatted, percent)) {
            assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        }
        assertThat(code.metrics()).as(code.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment"));
    }

    /** An xml cell is not read: it cancels every citation. */
    @Test
    void anXmlCellCancelsEveryCitation() {
        AskResult r = ask("SELECT xmlelement(name total, total) AS x, total FROM " + VIEW, "30.");

        assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
        assertThat(r.metrics()).as(r.sql()).isEmpty();
    }

    /**
     * A number returned as text is checked too: a scaled measure cast to text, a mean formatted by {@code to_char}.
     * A json cell is never checked: it cancels every citation. A text that is no number (a constant status) is a claim
     * as well, which no row of the metric holds.
     */
    @Test
    void aNumberReturnedAsTextIsCheckedToo() {
        twoGroups();

        AskResult scaled = ask("SELECT (total * 1.2)::text AS scaled, total FROM " + VIEW + " WHERE segment = 'retail'",
            "36.0 and 30.");
        AskResult formatted = ask("SELECT to_char(avg(total), 'FM999D0') AS mean, max(total) FROM " + VIEW,
            "18.5, at most 30.");
        AskResult json = ask("SELECT to_jsonb(avg(total)) AS mean, max(total) FROM " + VIEW, "18.5, at most 30.");
        AskResult status = ask("SELECT 'En cours' AS status, total FROM " + VIEW + " WHERE segment = 'retail'",
            "En cours, 30.");

        for (AskResult r : List.of(scaled, formatted, json)) {
            assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        }
        // #2180: 'En cours' sits on no row of the metric beside 30, so the row is not the metric's
        assertThat(status.rowCount()).as(status.answer()).isEqualTo(1);
        assertThat(status.metrics()).as(status.sql()).isEmpty();
    }

    /**
     * An answer that returned no claim of the metric (no row, or a row of NULLs: one that counted nothing) cites it
     * not, and its dispute opens no door.
     */
    @Test
    void anAnswerWithNoNumberCitesNoMetric() {
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");   // disputed

        AskResult none = ask("SELECT total FROM " + VIEW + " WHERE segment = 'wholesale'", "None.");
        // #2180: still nothing: a NULL is no claim, and a row of NULLs is skipped, so nothing is probed
        AskResult nothing = ask("SELECT max(total) FROM " + VIEW + " WHERE segment = 'wholesale'", "None.");

        assertThat(none.abstained()).isTrue();
        assertThat(none.rowCount()).isZero();
        assertThat(nothing.abstained()).isTrue();
        assertThat(nothing.rows()).singleElement().satisfies(row -> assertThat(row.get("max")).isNull());
        for (AskResult r : List.of(none, nothing)) {
            assertThat(r.metrics()).as(r.sql()).isEmpty();
            assertThat(r.otherDoors()).as(r.sql()).doesNotContain(AskResult.DOOR_CONFLICTS);
        }
    }

    /**
     * A metric with no groups is one row: a count of it is refused before it runs, naming the measures to ask for. The
     * model is asked once, for the SQL; nothing is phrased.
     */
    @Test
    void anAggregateOverAOneRowMetricAbstainsBeforeItRuns() {
        apply(NEIGHBOUR, "sum", TENANT, "");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));

        AskResult r = ask("SELECT count(*) FROM (SELECT total, orders FROM connector.metric_" + NEIGHBOUR + ") AS m",
            "There is 1 open order.");

        assertThat(r.abstained()).isTrue();
        assertThat(r.answer()).isEqualTo(AskSentences.metricAlreadyAggregated("en", "Open orders",
            List.of("total", "orders")));
        assertThat(r.rowCount()).isZero();
        assertThat(r.metrics()).isEmpty();
        Mockito.verify(chatPort, Mockito.times(1)).chat(Mockito.anyString());
    }

    @Test
    void askNotReadingAMetricHasEmptyMetrics() {
        saveCard(entitySchemas.resolve(TENANT, SCOPE));

        AskResult r = ask("SELECT order_no FROM " + ENTITY_VIEW, "Two orders.");

        assertThat(r.rowCount()).isEqualTo(2);
        assertThat(r.metrics()).isEmpty();
    }

    /** Two sources disagree on the measured amount of O1: the plain read says so, and opens the conflicts door. */
    @Test
    void disputedMeasuredColumnSetsTheFlagAndTheDoor() {
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");

        AskResult r = ask("SELECT total FROM " + VIEW, "Here it is.");

        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.disputed()).isTrue();
            assertThat(m.definitionVersion()).isEqualTo(1);
        });
        assertThat(r.otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /**
     * The same dispute through the {@code REPEATABLE READ} read: no single-relation query both reads a metric view and
     * makes a disputed-row plan (the plan wants one {@code SELECT} over an entity view), so the read is driven here
     * with the plan of an entity question and a query reading both. Its transaction probes the entity's disputed rows
     * AND the metric. It shows the metric's segment beside its total, both read from the metric, which one row of it
     * holds together: a status or an order number ('O1') is a text the metric does not hold, and the entity's own
     * segment is a column read from elsewhere; either would cancel the citation.
     */
    @Test
    void disputedMeasuredColumnThroughTheRepeatableRead() {
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");
        saveCard(both());
        SchemaCard card = cards.load(TENANT, SCOPE).orElseThrow();
        String planned = "SELECT count(*) FROM " + ENTITY_VIEW + " WHERE amount = 10";
        // #2180: the metric's segment, not the entity's: a column read from another relation is never the metric's
        String run = "SELECT m.segment, m.total FROM " + VIEW + " m JOIN " + ENTITY_VIEW
            + " o ON o.segment = m.segment WHERE o.amount = 10";
        List<Integer> probeRounds = new ArrayList<>();
        agent.betweenReadsForTest(() -> probeRounds.add(1));

        AskToSqlAgent.Read read = repeatableRead(planned, run, card);

        assertThat(probeRounds).as("the REPEATABLE READ read ran").hasSize(1);
        assertThat(read.disputed().disputed()).isNotEmpty();
        assertThat(read.metrics()).singleElement().satisfies(o -> {
            assertThat(o.version()).isEqualTo(1);
            assertThat(o.disputed()).isTrue();
            assertThat(o.measures()).containsExactly("total");
        });
        assertThat(new AskResult("a", run, read.rows(), 1).withMetrics(citations.of(TENANT, read.metrics(), Map.of())).otherDoors())
            .containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /**
     * The metric is re-applied with another formula and committed after the read, before the phrasing (the model's
     * second call, held by the mock): the number, the version, the definition and the dispute all belong to the
     * compilation the number was read from.
     */
    @Test
    void reapplyBetweenReadAndSynthesisStaysCoherent() {
        Mockito.when(chatPort.chat(Mockito.anyString()))
            .thenReturn("SELECT total FROM " + VIEW)
            .thenAnswer(phrasing -> {
                apply(METRIC, "max", TENANT);   // committed: version 2, max(amount) = 20
                sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");
                return "Here it is.";
            });

        AskResult r = agent.ask(TENANT, SCOPE, "open total?", "en");

        assertThat(r.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("30"));   // sum, version 1
        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.definitionVersion()).isEqualTo(1);
            assertThat(m.measures()).extracting(CitedMeasure::definition).containsExactly("sum(amount), by segment");
            assertThat(m.disputed()).as("no dispute when the number was read").isFalse();
        });
        assertThat(currentVersion()).as("the metric did move on").isEqualTo(2);
    }

    /**
     * The view's comment carries no version: its values still witness the number, which is cited by the newest
     * definition, said as possibly disputed.
     */
    @Test
    void anUnknownVersionCitesTheNewestDefinitionAsDisputed() {
        sql("COMMENT ON VIEW connector.\"metric_cite2150_open\" IS NULL");

        AskResult r = ask("SELECT total FROM " + VIEW, "Here it is.");

        assertThat(r.answer()).isEqualTo("Here it is.");
        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.disputed()).isTrue();
            assertThat(m.definitionVersion()).as("the newest definition").isEqualTo(1);
            assertThat(m.measures()).extracting(CitedMeasure::unit).containsExactly("EUR");
        });
        assertThat(r.otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /**
     * The probe fails (no dispute column to read): the hub could not check. The answer stands, and the metric is named,
     * disputed, at version 0, with no measure; the conflicts door opens: an unknown is said as possible.
     */
    @Test
    void aFailedProbeNamesTheMetricAsDisputed() {
        sql("ALTER VIEW connector.\"metric_cite2150_open\" RENAME COLUMN \"_disputed\" TO \"_gone\"");

        AskResult r = ask("SELECT total FROM " + VIEW, "Here it is.");

        assertThat(r.abstained()).as(r.answer()).isFalse();
        assertThat(r.answer()).isEqualTo("Here it is.");
        assertThat(r.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("30"));
        assertThat(r.metrics()).containsExactly(new MetricCitation(METRIC, METRIC, 0, true, List.of()));
        assertThat(r.otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /** A failed metric probe is rolled back alone: the disputed-row probe of the same transaction still runs. */
    @Test
    void failedProbeLeavesTheDisputedRowsOfTheSameTransaction() {
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)");
        sql("ALTER VIEW connector.\"metric_cite2150_open\" RENAME COLUMN \"_disputed\" TO \"_gone\"");
        saveCard(both());
        String planned = "SELECT count(*) FROM " + ENTITY_VIEW + " WHERE amount = 10";
        String run = "SELECT order_no, (SELECT total FROM " + VIEW + " WHERE segment = 'retail') AS total FROM " + ENTITY_VIEW
            + " WHERE amount = 10";

        AskToSqlAgent.Read read = repeatableRead(planned, run, cards.load(TENANT, SCOPE).orElseThrow());

        assertThat(read.metrics()).as("the failed view could not tell").singleElement().satisfies(o -> {
            assertThat(o.measures()).isEmpty();
            assertThat(o.version()).isNull();
            assertThat(o.disputed()).isTrue();
        });
        assertThat(read.disputed().disputed()).isNotEmpty();
    }

    /**
     * A probe that fails on the server (a stale card naming a view that is gone) is rolled back with its savepoint,
     * never the read's: that view could not tell, the other candidate is still probed and witnessed, and the read's
     * transaction goes on.
     */
    @Test
    void aFailedProbeLeavesTheOthersAndTheTransaction() {
        SchemaCard card = cards.load(TENANT, SCOPE).orElseThrow();
        SchemaCard.Table open = card.tables().get(0);
        String gone = "connector.metric_cite2150_gone";
        List<SchemaCard.Table> tables = new ArrayList<>(List.of(new SchemaCard.Table(gone, open.label(), open.columns(),
            open.description(), open.points(), open.oneRow(), open.measures())));
        tables.addAll(card.tables());
        AtomicReference<String> after = afterProbes();

        AskToSqlAgent.Read read = agent.read(TENANT, Optional.empty(), "SELECT total FROM " + VIEW,
            new SchemaCard(SCOPE, tables), new LinkedHashSet<>(List.of(gone, VIEW)), Set.of());

        assertThat(read.rows()).hasSize(1);
        assertThat(read.metrics()).containsExactly(MetricObservation.unknown(gone),
            new MetricObservation(VIEW, Set.of("total"), 1, false));
        assertThat(after.get()).as("the read's transaction after the failed probe").isEqualTo(USABLE);
    }

    /**
     * The name passed to another owner since this tenant's card was built (its history stays with the tenant that
     * wrote it): the stale card is the one path to another owner's metric view, LeakGuard refusing any the card does
     * not list. Read, never cited — neither the version observed nor the newest one.
     */
    @Test
    void anotherOwnersMetricIsNeverCited() {
        sql("UPDATE core.metric_manifest SET owner_tenant_id = " + OTHER + " WHERE name = '" + METRIC + "'");

        AskResult r = ask("SELECT total FROM " + VIEW, "Here it is.");

        assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
        assertThat(r.metrics()).isEmpty();
        assertThat(citations.of(TENANT, List.of(new MetricObservation(VIEW, Set.of("total"), null, true)), Map.of())).isEmpty();
        assertThat(citations.of(OTHER, List.of(new MetricObservation(VIEW, Set.of("total"), 1, false)), Map.of()))
            .as("nor to its new owner: version 1 is the old owner's words").isEmpty();
        assertThat(citations.of(TENANT, List.of(new MetricObservation(VIEW, Set.of(), 1, true)), Map.of()))
            .as("a disputed view that witnessed nothing: its name is another owner's").isEmpty();
        assertThat(citations.of(TENANT, List.of(MetricObservation.unknown(VIEW)), Map.of()))
            .as("a probe that could not tell: its name is another owner's").isEmpty();
    }

    /**
     * The words of one metric cannot be read (its stored citation is not one): the answer stands, that metric is cited
     * by its name as possibly disputed, and its neighbour's citation is whole. One metric per row (#2180): retail's
     * total from each, 30 and 20, each row held by its own metric alone.
     */
    @Test
    void citationWordsThatCannotBeReadNeverFailTheAnswer() {
        apply(NEIGHBOUR, "max", TENANT);
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
        sql("UPDATE core.metric_definition SET citation = '[]'::jsonb WHERE name = '" + METRIC + "'");

        AskResult r = ask("SELECT segment, total FROM " + VIEW + " WHERE segment = 'retail' UNION ALL SELECT segment, "
            + "total FROM connector.metric_" + NEIGHBOUR + " WHERE segment = 'retail'", "Here it is.");

        assertThat(r.answer()).isEqualTo("Here it is.");
        assertThat(r.rows()).extracting(row -> ((BigDecimal) row.get("total")).intValueExact()).containsExactly(30, 20);
        assertThat(r.metrics()).containsExactlyInAnyOrder(
            new MetricCitation(METRIC, METRIC, 1, true, List.of()),
            new MetricCitation(NEIGHBOUR, "Open orders", 1, false,
                List.of(new CitedMeasure("total", "EUR", "max(amount), by segment"))));
        assertThat(r.otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }

    /**
     * Two metrics side by side on one row are neither's (#2180), whatever their values: retail's total from each, 30
     * beside 30, though each view holds 30 on its retail row (one cell holds one claim); retail's beside wholesale's,
     * 30 beside 7.
     */
    @Test
    void twoMetricsSideBySideAreNotCited() {
        apply(NEIGHBOUR, "sum", TENANT);
        twoGroups();
        String theirs = " FROM connector.metric_" + NEIGHBOUR + " WHERE segment = ";

        AskResult equal = ask("SELECT (SELECT total FROM " + VIEW + " WHERE segment = 'retail') AS mine, (SELECT total"
            + theirs + "'retail') AS theirs", "30 and 30.");
        AskResult distinct = ask("SELECT (SELECT total FROM " + VIEW + " WHERE segment = 'retail') AS mine, (SELECT "
            + "total" + theirs + "'wholesale') AS theirs", "30 and 7.");

        for (AskResult r : List.of(equal, distinct)) {
            assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        }
    }

    /**
     * One claim, one cell (#2180): a row of the metric holding 2 in two columns (2 EUR in 2 orders) holds an answer row
     * showing 2 twice, each in a cell of its own, and both measures are cited. Retail's row holds 30 once: its total
     * shown twice is not cited.
     */
    @Test
    void aValueShownTwiceNeedsTwoCellsHoldingIt() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O13', 'open', 1, 'twin'), (1, 'O14', 'open', 1, 'twin')");

        AskResult twin = ask("SELECT segment, total, orders FROM " + VIEW + " WHERE segment = 'twin'", "2 in 2 orders.");
        AskResult twice = ask("SELECT segment, total, total AS again FROM " + VIEW + " WHERE segment = 'retail'",
            "30, 30.");

        assertThat(twin.metrics()).as(twin.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .containsExactlyInAnyOrder(new CitedMeasure("total", "EUR", "sum(amount), by segment"),
                new CitedMeasure("orders", null, "count(rows), by segment"));
        assertThat(twice.rowCount()).as(twice.answer()).isEqualTo(1);
        assertThat(twice.metrics()).as(twice.sql()).isEmpty();
    }

    /**
     * One metric's stored citation is not one: a rediscovery leaves that metric off the card and saves the rest — the
     * scope's entity and its neighbouring metric — instead of failing and leaving the card frozen; the door answers 200.
     */
    @Test
    void aMetricWhoseCitationCannotBeReadIsLeftOffTheCardNeverFreezingIt() {
        apply(NEIGHBOUR, "sum", TENANT);
        sql("UPDATE core.metric_definition SET citation = '{}'::jsonb WHERE name = '" + METRIC + "'");
        assertThat(cards.load(TENANT, SCOPE).orElseThrow().tables()).extracting(SchemaCard.Table::name).contains(VIEW);

        given().headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/json")
            .post("/api/platform/rag/rediscover?scope=" + SCOPE).then().statusCode(200);

        assertThat(cards.load(TENANT, SCOPE).orElseThrow().tables()).extracting(SchemaCard.Table::name)
            .contains(ENTITY_VIEW, "connector.metric_" + NEIGHBOUR).doesNotContain(VIEW);
    }

    /** A dispute committed after the number was read, before its probe, is not said: one snapshot for both. */
    @Test
    void aDisputeCommittedBetweenTheNumberAndItsProbeIsNotSaid() {
        agent.betweenReadsForTest(() ->
            sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12)"));

        AskResult r = ask("SELECT total FROM " + VIEW, "Here it is.");

        assertThat(r.metrics()).singleElement().satisfies(m ->
            assertThat(m.disputed()).as("the number was read before the dispute").isFalse());
    }

    /** Between the Ask's SELECT and its probe, the view is locked: a re-apply's DROP VIEW waits (here: times out). */
    @Test
    void aReapplyWaitsForTheAsksLockBetweenItsReadAndItsProbe() {
        AtomicReference<String> drop = new AtomicReference<>();
        agent.betweenReadsForTest(() -> drop.set(dropUnderLockTimeout()));

        AskResult r = ask("SELECT total FROM " + VIEW, "Here it is.");

        assertThat(drop.get()).as("lock_not_available").isEqualTo("55P03");
        assertThat(r.metrics()).singleElement().extracting(MetricCitation::definitionVersion).isEqualTo(1);
    }

    // ── a row, whole (#2180) ──────────────────────────────────────────────────────────────────────

    /**
     * A view cites an answer row only when one of its rows holds all of its claims (#2180). Retail's key beside
     * wholesale's total: both are the metric's, never on one row, so nothing is cited. Over a metric by segment and
     * status, (retail, open, 7) is three claims each two of which sit on some row (retail open 30, retail closed 7,
     * wholesale open 7), never the three: not cited. The honest rows are.
     */
    @Test
    void aRowIsMatchedOnlyWhereEveryClaimSits() {
        twoGroups();
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O5', 'closed', 7, 'retail')");
        apply(PAIRS, "sum", TENANT, "by: [segment, status]");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
        String pairs = "connector.metric_" + PAIRS;

        AskResult swapped = ask("SELECT 'retail' AS segment, (SELECT total FROM " + VIEW
            + " WHERE segment = 'wholesale') AS total", "Retail: 7.");
        AskResult honest = ask("SELECT segment, total FROM " + VIEW + " WHERE segment = 'wholesale'", "Wholesale: 7.");
        AskResult apart = ask("SELECT 'retail' AS segment, status, total FROM " + pairs
            + " WHERE segment = 'wholesale'", "Retail, open: 7.");
        AskResult together = ask("SELECT segment, status, total FROM " + pairs
            + " WHERE segment = 'retail' AND status = 'closed'", "Retail, closed: 7.");

        for (AskResult r : List.of(swapped, apart)) {
            assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        }
        assertThat(honest.metrics()).as(honest.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(METRIC);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
        assertThat(together.metrics()).as(together.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(PAIRS);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
    }

    /**
     * A metric by month of a {@code timestamptz}, with its latest instant: the month (a wall clock) and the instant
     * (a {@code timestamptz}) are claims of their own row, whatever the JVM's zone; one month beside another month's
     * instant is not the metric's. The row of NULLs (the orders never seen) holds no claim and is skipped.
     */
    @Test
    void aGrainMonthAndAZonedMaxAreClaimsOfTheirRow() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, seen_at) VALUES "
            + "(1, 'O9', 'open', 1, 'retail', '2026-01-31 23:30:00.123456+00'), "
            + "(1, 'O10', 'open', 1, 'retail', '2026-02-14 09:00:00.654321+00')");
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: cite2150
              title: Last seen
              source:
                entity: AcmeCite2150
              by: [{month: seen_at}]
              measures:
                last_seen: { max: seen_at }
            """.formatted(MONTHLY);
        assertThat(metrics.apply(parser.parse(yaml), yaml, null, TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
        String view = "connector.metric_" + MONTHLY;

        AskResult own = ask("SELECT month, last_seen FROM " + view + " ORDER BY month", "January and February.");
        AskResult crossed = ask("SELECT a.month, b.last_seen FROM " + view + " a, " + view
            + " b WHERE a.month < b.month", "January, last seen in February.");

        assertThat(own.rowCount()).as(own.answer()).isEqualTo(3);
        assertThat(own.metrics()).as(own.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(MONTHLY);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("last_seen");
        });
        assertThat(crossed.rowCount()).as(crossed.answer()).isEqualTo(1);
        assertThat(crossed.metrics()).as(crossed.sql()).isEmpty();
    }

    /**
     * A key holding a quote, {@code %}, {@code _} and a letter outside ASCII is matched exactly, as a bound value: its
     * row is cited; a prefix of it (which {@code LIKE} would match) or its letter unaccented is not.
     */
    @Test
    void aTextWithSqlCharactersMatchesExactly() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O11', 'open', 5, 'O''Brien 50%_é')");
        String where = " FROM " + VIEW + " WHERE segment = 'O''Brien 50%_é'";

        AskResult exact = ask("SELECT segment, total" + where, "5.");
        AskResult prefix = ask("SELECT 'O''Brien 50%' AS segment, total" + where, "5.");
        AskResult unaccented = ask("SELECT 'O''Brien 50%_e' AS segment, total" + where, "5.");

        assertThat(exact.rows()).singleElement().satisfies(row ->
            assertThat(row.get("segment")).isEqualTo("O'Brien 50%_é"));
        assertThat(exact.metrics()).as(exact.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment"));
        for (AskResult r : List.of(prefix, unaccented)) {
            assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        }
    }

    /** {@code 'a'} from {@code lower(segment)} is not the row of {@code 'A'}: a text is compared as it is, unfolded. */
    @Test
    void aFoldedTextIsNotItsRow() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O12', 'open', 9, 'A')");

        AskResult folded = ask("SELECT lower(segment) AS segment, total FROM " + VIEW + " WHERE segment = 'A'",
            "a: 9.");
        AskResult own = ask("SELECT segment, total FROM " + VIEW + " WHERE segment = 'A'", "A: 9.");

        assertThat(folded.rows()).singleElement().satisfies(row -> assertThat(row.get("segment")).isEqualTo("a"));
        assertThat(folded.metrics()).as(folded.sql()).isEmpty();
        assertThat(own.metrics()).as(own.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment"));
    }

    /**
     * Five hundred answer rows over a metric of 5 000 groups stay inside the probe's budget, cited: their keys and
     * totals; a count every group shares, then their keys (each row anchored on its rarest claim, never on its first,
     * which 5 000 rows hold); that one count alone, 500 times (one question, asked once); the count and the key of one
     * of two such metrics joined on their key, whose two probes share the Ask's one budget (#2180: only the metric
     * they are read from is cited); and the count and the key of each, one after the other, which both probes look for
     * in the same budget. Each is cited, and the Ask answers before its timeout.
     */
    @Test
    void fiveHundredRowsOverFiveThousandGroupsStayInsideTheBudget() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) SELECT 1, 'G' || g, "
            + "'open', g + 0.5, 'g' || g FROM generate_series(1, 5000) AS g");
        apply(NEIGHBOUR, "sum", TENANT);
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
        String first500 = " FROM " + VIEW + " ORDER BY segment LIMIT 500";
        String neighbour = "connector.metric_" + NEIGHBOUR;
        record Listing(String sql, String measure, List<String> metrics) {}

        for (Listing listing : List.of(new Listing("SELECT segment, total" + first500, "total", List.of(METRIC)),
                new Listing("SELECT orders, segment" + first500, "orders", List.of(METRIC)),
                new Listing("SELECT orders" + first500, "orders", List.of(METRIC)),
                // #2180: n's columns are not shown, so the neighbour holds none of the rows: probed, never cited
                new Listing("SELECT m.orders, m.segment FROM " + VIEW + " m JOIN " + neighbour
                    + " n ON n.segment = m.segment ORDER BY m.segment LIMIT 500", "orders", List.of(METRIC)),
                // #2180: a UNION's columns come from no relation, named after the columns of both: each holds each
                // row; distinct, so each probe looks for 500 rows
                new Listing("SELECT orders, segment FROM " + VIEW + " UNION SELECT orders, segment FROM " + neighbour
                    + " ORDER BY segment LIMIT 500", "orders", List.of(METRIC, NEIGHBOUR)))) {
            long start = System.nanoTime();
            AskResult r = ask(listing.sql(), "Here they are.");
            Duration took = Duration.ofNanos(System.nanoTime() - start);

            assertThat(r.rowCount()).as(r.answer()).isEqualTo(500);
            assertThat(r.metrics()).as(r.sql()).extracting(MetricCitation::name)
                .containsExactlyInAnyOrderElementsOf(listing.metrics());
            assertThat(r.metrics()).as(r.sql()).allSatisfy(m ->
                assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly(listing.measure()));
            assertThat(took).as(r.sql()).isLessThan(Duration.ofSeconds(AskToSqlAgent.TIMEOUT_S));
        }
    }

    /**
     * The metric joined to its entity for a label the metric does not hold (an order's status beside its segment's
     * total): the rows are answered as they are, and nothing is cited, since no row of the metric holds the label.
     */
    @Test
    void aJoinedLabelLosesTheCitation() {
        saveCard(both());

        AskResult r = ask("SELECT o.status, m.total FROM " + VIEW + " m JOIN " + ENTITY_VIEW
            + " o ON o.segment = m.segment ORDER BY o.order_no", "Open, 30.");

        assertThat(r.abstained()).as(r.answer()).isFalse();
        assertThat(r.rows()).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("open");
            assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("30");
        });
        assertThat(r.metrics()).as(r.sql()).isEmpty();
    }

    /**
     * A row showing a number shows a measure (#2180): over a metric by segment and customer, (vis, 7) is vis's total,
     * and (ecrou, 503) is ecrou's customer number, a dimension, read as a total. Not cited: no measure holds the 503,
     * and vis's total never covers it. Both rows shown with their totals are cited.
     */
    @Test
    void aNumberOnlyADimensionHoldsIsNotCited() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, customer_id) VALUES "
            + "(1, 'O21', 'open', 7, 'vis', 501), (1, 'O22', 'open', 5, 'ecrou', 503)");
        apply(CUSTOMERS, "sum", TENANT, "by: [segment, customer_id]");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
        String of = " FROM connector.metric_" + CUSTOMERS + " WHERE segment = ";

        AskResult dimension = ask("SELECT segment, total" + of + "'vis' UNION ALL SELECT segment, customer_id" + of
            + "'ecrou'", "vis: 7, ecrou: 503.");
        AskResult totals = ask("SELECT segment, total" + of + "'vis' UNION ALL SELECT segment, total" + of + "'ecrou'",
            "vis: 7, ecrou: 5.");

        assertThat(dimension.rowCount()).as(dimension.answer()).isEqualTo(2);
        assertThat(dimension.metrics()).as(dimension.sql()).isEmpty();
        assertThat(totals.metrics()).as(totals.sql()).singleElement().extracting(MetricCitation::measures).asList()
            .containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment, customer_id"));
    }

    // ── a column, its own (#2180) ─────────────────────────────────────────────────────────────────

    /**
     * A metric by segment and customer whose row for vis holds four values apart: vis, customer 3, 7 EUR in 1 order.
     * The {@code FROM} and {@code WHERE} of that row.
     */
    private String visOfCustomer3() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, customer_id) VALUES "
            + "(1, 'O31', 'open', 7, 'vis', 3)");
        apply(CUSTOMERS, "sum", TENANT, "by: [segment, customer_id]");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
        return " FROM connector.metric_" + CUSTOMERS + " WHERE segment = 'vis'";
    }

    /**
     * A column read as it is from the metric is checked in its own column (#2180). Vis's row shown as it is is cited,
     * and so is its total under a name of its own (the amount due: the value is the total's). Its total and its
     * customer swapped by their aliases state customer 7 and a total of 3: not cited, though both values sit on the
     * row.
     */
    @Test
    void anAliasSwapBetweenTwoColumnsOfOneRowIsNotCited() {
        String vis = visOfCustomer3();

        AskResult own = ask("SELECT segment, customer_id, total" + vis, "Vis, customer 3: 7.");
        AskResult due = ask("SELECT segment, customer_id, total AS amount_due" + vis, "Vis, customer 3: 7 due.");
        AskResult swapped = ask("SELECT segment, total AS customer_id, customer_id AS total" + vis,
            "Vis, customer 7: 3.");

        for (AskResult r : List.of(own, due))
            assertThat(r.metrics()).as(r.sql()).singleElement().extracting(MetricCitation::measures).asList()
                .containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment, customer_id"));
        assertThat(swapped.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("customer_id")).isEqualByComparingTo("7"));
        assertThat(swapped.metrics()).as(swapped.sql()).isEmpty();
    }

    /**
     * A computed column is checked in the column it is named after; under a name of its own, it must be a measure's
     * value (#2180). The same swap through expressions named like the two columns: not cited. Vis's customer number
     * computed under a name of its own is a dimension's value: not cited. A sum named after the total, by segment, over
     * a metric of one row per segment, is each segment's total: cited. A sum under PostgreSQL's own name
     * ({@code sum}) over a metric of one row is its total: cited.
     */
    @Test
    void aComputedColumnIsCheckedInTheColumnItIsNamedAfter() {
        String vis = visOfCustomer3();
        apply(NEIGHBOUR, "sum", TENANT, "");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));

        AskResult swapped = ask("SELECT segment, total + 0 AS customer_id, customer_id + 0 AS total" + vis,
            "Vis, customer 7: 3.");
        AskResult dimension = ask("SELECT segment, customer_id + 0 AS n, total" + vis, "Vis: 3, then 7.");
        AskResult regrouped = ask("SELECT segment, sum(total) AS total FROM " + VIEW + " GROUP BY segment",
            "Retail: 30, vis: 7.");
        AskResult unnamed = ask("SELECT SUM(total) FROM connector.metric_" + NEIGHBOUR, "37.");

        for (AskResult r : List.of(swapped, dimension)) {
            assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        }
        assertThat(regrouped.rowCount()).as(regrouped.answer()).isEqualTo(2);
        assertThat(regrouped.metrics()).as(regrouped.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(METRIC);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
        assertThat(unnamed.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("sum")).isEqualByComparingTo("37"));
        assertThat(unnamed.metrics()).as(unnamed.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(NEIGHBOUR);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
    }

    /**
     * A label is read as the SQL wrote it (#2180), never as the answer's key, which numbers a repeated name
     * ({@code customer_id_2}). Vis's total shown under the customer column's name, beside that column: an alias swap,
     * not cited. A customer number computed under the total's name, beside the total: two claims for the total's one
     * cell, not cited, though nut's count of orders equals its customer number. Two sums under PostgreSQL's one name
     * ({@code sum}) over a metric of one row are each a name of its own: both measures are cited.
     */
    @Test
    void aRepeatedLabelIsReadAsTheSqlWroteIt() {
        String vis = visOfCustomer3();
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, customer_id) VALUES "
            + "(1, 'O32', 'open', 5, 'nut', 1)");
        apply(NEIGHBOUR, "sum", TENANT, "");
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
        String nut = " FROM connector.metric_" + CUSTOMERS + " WHERE segment = 'nut'";

        AskResult swapped = ask("SELECT segment, customer_id, total AS customer_id" + vis, "Vis, customer 3, then 7.");
        AskResult twice = ask("SELECT segment, total, customer_id + 0 AS total" + nut, "Nut: 5, then 1.");
        AskResult sums = ask("SELECT sum(total), sum(orders) FROM connector.metric_" + NEIGHBOUR, "42 in 4 orders.");

        assertThat(List.of(swapped, twice)).allSatisfy(r -> {
            assertThat(r.rowCount()).as(r.answer()).isEqualTo(1);
            assertThat(r.metrics()).as(r.sql()).isEmpty();
        });
        assertThat(sums.rows()).singleElement().satisfies(row -> assertThat(row).containsOnlyKeys("sum", "sum_2"));
        assertThat(sums.metrics()).as(sums.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(NEIGHBOUR);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactlyInAnyOrder("total", "orders");
        });
    }

    /**
     * An alias swap is the column's, not a value's (#2180): retail's customer number is NULL, and shown under the name
     * of the count of orders beside retail's total, it still misreads the metric: nothing is cited. A NULL from another
     * relation's side of an outer join claims nothing: the metric's own row is cited.
     */
    @Test
    void anAliasSwapIsTheColumnsEvenWhereItsValueIsNull() {
        visOfCustomer3();
        saveCard(both());

        AskResult swapped = ask("SELECT segment, total, customer_id AS orders FROM connector.metric_" + CUSTOMERS
            + " WHERE segment = 'retail'", "Retail: 30.");
        AskResult outer = ask("SELECT m.segment, m.total, o.order_no FROM " + VIEW + " m LEFT JOIN " + ENTITY_VIEW
            + " o ON o.segment = m.segment AND o.order_no = 'none' WHERE m.segment = 'retail'", "Retail: 30.");

        assertThat(swapped.rows()).singleElement().satisfies(row -> assertThat(row.get("orders")).isNull());
        assertThat(swapped.metrics()).as(swapped.sql()).isEmpty();
        assertThat(outer.rows()).singleElement().satisfies(row -> assertThat(row.get("order_no")).isNull());
        assertThat(outer.metrics()).as(outer.sql()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(METRIC);
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("total");
        });
    }

    /**
     * A column read from another relation is not the metric's (#2180): an order's customer number from the entity,
     * beside its segment from the metric, is not cited, though retail's row of the metric holds that number as its
     * count of orders. ({@link #aJoinedLabelLosesTheCitation} loses on a value the metric does not hold; this one on
     * where the value comes from.)
     */
    @Test
    void aColumnReadFromAnotherRelationIsNotTheMetrics() {
        sql("UPDATE connector." + TABLE + " SET customer_id = 2 WHERE order_no = 'O1'");
        saveCard(both());

        AskResult r = ask("SELECT m.segment, o.customer_id FROM " + VIEW + " m JOIN " + ENTITY_VIEW
            + " o ON o.segment = m.segment WHERE o.order_no = 'O1'", "Retail, customer 2.");

        assertThat(r.rows()).singleElement().satisfies(row ->
            assertThat(((Number) row.get("customer_id")).intValue()).isEqualTo(2));
        assertThat(r.metrics()).as(r.sql()).isEmpty();
    }

    // ── a materialised metric (#2156) ─────────────────────────────────────────────────────────────

    /**
     * No current generation at its version for this tenant: whatever the rows (none here), the answer abstains and
     * says the metric is being computed, since its obligation was requested. With no obligation yet (a tenant created
     * after the apply, before the sweep), no date is invented.
     */
    @Test
    void computing_abstains_naming_the_metric_and_since() {
        applyMaterialised();
        Instant since = requestedAt();

        AskResult r = ask("SELECT segment, total FROM " + MAT_VIEW, "Nothing is open.");

        assertThat(r.abstained()).isTrue();
        assertThat(r.answer()).isEqualTo("The metric 'Booked orders' is being computed since " + since
            + "; ask again in a moment.");
        assertThat(r.rows()).isEmpty();
        assertThat(r.metrics()).isEmpty();

        sql("DELETE FROM core.metric_refresh WHERE metric = '" + MAT + "'");
        AskResult undated = ask("SELECT segment, total FROM " + MAT_VIEW, "Nothing is open.");
        assertThat(undated.abstained()).isTrue();
        assertThat(undated.answer()).isEqualTo("The metric 'Booked orders' is being computed; ask again in a moment.");
    }

    /**
     * Refreshing answers from the current generation as a current one does: the same citation, and the data-as-of the
     * generation's {@code as_of}, not a run landed since nor nothing (the published view reads no connector table).
     */
    @Test
    void refreshing_cites_as_today() {
        applyMaterialised();
        built();
        AskResult today = ask("SELECT segment, total FROM " + MAT_VIEW, "Retail is open.");
        request();
        landed("2026-11-22T08:00:00Z");

        AskResult refreshing = ask("SELECT segment, total FROM " + MAT_VIEW, "Retail is open.");

        assertThat(today.dataAsOf()).isEqualTo("2026-11-20T08:00:00Z");
        assertThat(refreshing.abstained()).as(refreshing.answer()).isFalse();
        assertThat(refreshing.answer()).isEqualTo("Retail is open.");
        assertThat(refreshing.metrics()).isNotEmpty().isEqualTo(today.metrics());
        assertThat(refreshing.dataAsOf()).isEqualTo("2026-11-20T08:00:00Z");
    }

    /**
     * #2343: an answer over a generation and the live rows of its entity is as recent as its oldest source: the
     * generation's date, older than a run landed since on the entity's table.
     */
    @Test
    void an_answer_over_a_generation_and_live_rows_is_dated_by_the_older() {
        applyMaterialised();
        built();
        landed("2026-11-22T08:00:00Z");
        saveCard(both());

        AskResult r = ask("SELECT o.status, m.total FROM " + MAT_VIEW + " m JOIN " + ENTITY_VIEW
            + " o ON o.segment = m.segment ORDER BY o.order_no", "Open, 30.");

        assertThat(r.abstained()).as(r.answer()).isFalse();
        assertThat(r.dataAsOf()).as("the generation's date, not the run landed since").isEqualTo("2026-11-20T08:00:00Z");
    }

    /**
     * #2400 round 2: an answer over a materialised metric's view names what {@code lm metric get} names for the same
     * generation — the source its build stored with its date — never the metric itself. The same date, the same holder,
     * on both doors (%test is dev-bypass: every door is open, the connector's too).
     */
    @Test
    void an_answer_over_a_materialised_metric_names_the_holder_its_metric_door_names() {
        applyMaterialised();
        built();

        AskResult r = ask("SELECT segment, total FROM " + MAT_VIEW, "Retail is open.");
        var door = given().header("X-Tenant-Id", "1").get("/api/metrics/" + MAT).then().statusCode(200)
            .extract().jsonPath();

        assertThat(r.dataAsOfHeldBy()).isEqualTo(DataAsOfHeldBy.stream("cite2150", null));
        assertThat(door.getString("dataAsOfHeldBy.connector")).isEqualTo(r.dataAsOfHeldBy().connector());
        assertThat(door.getString("dataAsOf")).isEqualTo(r.dataAsOf());
    }

    /** The probe reads the published view as it reads a live one: version, measures, dispute. */
    @Test
    void the_citation_probe_reads_a_materialised_view() {
        applyMaterialised();
        built();

        AskResult r = ask("SELECT segment, total FROM " + MAT_VIEW, "Retail is open.");

        assertThat(r.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("30"));
        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(MAT);
            assertThat(m.title()).isEqualTo("Booked orders");
            assertThat(m.definitionVersion()).isEqualTo(1);
            assertThat(m.disputed()).isFalse();
            assertThat(m.measures()).containsExactly(new CitedMeasure("total", "EUR", "sum(amount), by segment"));
        });
    }

    /**
     * A withdrawal committed between the Ask's SELECT and the check of its state: one snapshot, so the figure and the
     * state agree (the generation the rows came from is the one said current). Once the withdrawal is read, an
     * aggregate that would say 0 over the empty view abstains instead, naming the metric.
     */
    @Test
    void a_withdrawal_mid_read_never_answers_zero() {
        applyMaterialised();
        built();
        String sumOrZero = "SELECT coalesce(sum(total), 0) AS total FROM " + MAT_VIEW;
        agent.betweenReadsForTest(this::withdraw);

        AskResult mid = ask(sumOrZero, "30.");

        assertThat(mid.abstained()).as(mid.answer()).isFalse();
        assertThat(mid.rows()).singleElement().satisfies(row ->
            assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("30"));

        agent.betweenReadsForTest(null);
        AskResult after = ask(sumOrZero, "0.");
        assertThat(after.abstained()).as(after.answer()).isTrue();
        assertThat(after.answer()).isEqualTo("The metric 'Booked orders' is being computed since " + requestedAt()
            + "; ask again in a moment.");
        assertThat(after.rows()).isEmpty();
    }

    /**
     * A re-apply committing while the Ask waits for the view: the Ask's snapshot is taken once its lock is granted, so
     * it reads the new version's state (no generation yet: computing), never the new view through an older snapshot,
     * which would see no point at all and answer 0. Deterministic: the re-apply queues for the view first, the Ask
     * behind it.
     */
    @Test
    void a_reapply_landing_while_the_ask_waits_is_read_after_it() throws Exception {
        applyMaterialised();
        built();
        String yaml = materialisedYaml();
        Mockito.when(chatPort.chat(Mockito.anyString()))
            .thenReturn("SELECT coalesce(sum(total), 0) AS total FROM " + MAT_VIEW).thenReturn("0.");
        CompletableFuture<MetricApplyResult> reapply;
        CompletableFuture<AskResult> asked;
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("LOCK TABLE " + MetricCompiler.viewName(MAT) + " IN ACCESS EXCLUSIVE MODE");
            reapply = CompletableFuture.supplyAsync(() -> metrics.apply(parser.parse(yaml), yaml, null, TENANT),
                TestThreads.OWN);
            awaitWaiters(c, 1);
            asked = CompletableFuture.supplyAsync(() -> agent.ask(TENANT, SCOPE, "open orders?", "en"),
                TestThreads.OWN);
            awaitWaiters(c, 2);
            c.rollback();
        }
        assertThat(reapply.get(30, TimeUnit.SECONDS)).isInstanceOf(MetricApplyResult.Applied.class);
        AskResult r = asked.get(30, TimeUnit.SECONDS);
        assertThat(r.abstained()).as(r.answer()).isTrue();
        assertThat(r.answer()).startsWith("The metric 'Booked orders' is being computed since ");
    }

    /**
     * A re-apply holding the view past the Ask's statement timeout: the Ask's lock times out, and the read fails, an
     * abstention. Never a figure: a timed-out lock passed over would leave the SELECT to take its snapshot before
     * waiting on the same lock, then read the recompiled view through it (no comment, no point: "0."). Here the
     * recompilation commits as soon as such a SELECT waits; with the lock's failure kept, no SELECT ever runs, and the
     * holder rolls back once the Ask has answered. About the Ask's 5 s timeout: no seam lowers it.
     */
    @Test
    void a_lock_that_times_out_abstains_never_a_figure() throws Exception {
        applyMaterialised();
        built();
        String sumOrZero = "SELECT coalesce(sum(total), 0) AS total FROM " + MAT_VIEW;
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sumOrZero).thenReturn("0.");
        CompletableFuture<AskResult> asked;
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("LOCK TABLE " + MetricCompiler.viewName(MAT) + " IN ACCESS EXCLUSIVE MODE");
            asked = CompletableFuture.supplyAsync(() -> agent.ask(TENANT, SCOPE, "open orders?", "en"),
                TestThreads.OWN);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            boolean recompiled = false;
            while (!asked.isDone()) {
                if (System.nanoTime() > deadline) throw new AssertionError("the Ask never answered");
                if (Jdbc.exists(adminDs, "MetricCitationIT.selectWaits", "SELECT 1 FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND query LIKE 'SELECT coalesce(sum(total), 0)%'", ps -> {})) {
                    String yaml = materialisedYaml();
                    metrics.compileOn(c, MetricValidator.validate(parser.parse(yaml),
                        metrics.columnsOf(c, TENANT, "AcmeCite2150")), 2);
                    c.commit();
                    recompiled = true;
                    break;
                }
                Thread.sleep(50);
            }
            if (!recompiled) c.rollback();
        }
        AskResult r = asked.get(30, TimeUnit.SECONDS);
        assertThat(r.abstained()).as(r.answer()).isTrue();
        assertThat(r.rows()).isEmpty();
        assertThat(r.answer()).isNotEqualTo("0.");
        // the lock's own timeout, said as the database's refusal: an abstention for another reason fails here
        assertThat(r.answer()).startsWith("I couldn't run that query — the database refused it: ")
            .contains("canceling statement due to statement timeout");
    }

    private String materialisedYaml() {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: cite2150
              title: Booked orders
              source:
                entity: AcmeCite2150
              materialize: true
              by: [segment]
              measures:
                total:  { sum: amount, unit: EUR }
                orders: { count: rows }
            """.formatted(MAT);
    }

    /** {@link #MAT}, applied for tenant 1 (its obligation written, no generation yet), on the scope's card. */
    private void applyMaterialised() {
        String yaml = materialisedYaml();
        assertThat(metrics.apply(parser.parse(yaml), yaml, null, TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        saveCard(metricSchemas.resolve(TENANT, SCOPE));
    }

    /** Tenant 1's generation of {@link #MAT}, built and published from its pending obligation. */
    private void built() {
        MetricRefreshStore.Due due = Jdbc.queryOne(adminDs, "MetricCitationIT.due", "SELECT tenant_id, metric, "
            + "request_seq, definition_version, attempts FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?",
            ps -> ps.setString(1, MAT),
            rs -> new MetricRefreshStore.Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5)))
            .orElseThrow();
        assertThat(materializer.materialize(due)).isEqualTo(MaterializeOutcome.PUBLISHED);
    }

    /** A run's event for tenant 1: an obligation pending over the current generation. */
    private void request() {
        try (Connection c = adminDs.getConnection()) {
            refreshes.request(c, TENANT, MAT, 1, "run", null);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An endpoint purge's withdrawal for tenant 1, committed on the admin pool. */
    private void withdraw() {
        Jdbc.transaction(adminDs, "MetricCitationIT.withdraw", c -> {
            refreshes.withdraw(c, TENANT, MAT, 1, "purge");
        });
    }

    private Instant requestedAt() {
        return Jdbc.queryOne(adminDs, "MetricCitationIT.requestedAt", "SELECT requested_at FROM core.metric_refresh "
            + "WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, MAT), rs -> Jdbc.instant(rs, 1)).orElseThrow();
    }

    /** Until {@code n} sessions wait on {@code holder}'s locks; 30 seconds at most. */
    private void awaitWaiters(Connection holder, int n) throws InterruptedException {
        int pid = Jdbc.queryOne(holder, "pid", "SELECT pg_backend_pid()", ps -> {}, rs -> rs.getInt(1)).orElseThrow();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (Jdbc.queryOne(adminDs, "waiters", "SELECT count(DISTINCT pid) FROM pg_locks "
            + "WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid))", ps -> ps.setInt(1, pid), rs -> rs.getLong(1))
            .orElseThrow() < n) {
            if (System.nanoTime() > deadline) throw new AssertionError(n + " session(s) never waited on the holder");
            Thread.sleep(20);
        }
    }

    /** DROP VIEW on another connection, in a transaction rolled back whatever happens: its SQLSTATE, or "dropped". */
    private String dropUnderLockTimeout() {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                st.execute("SET LOCAL lock_timeout = '200ms'");
                st.execute("DROP VIEW " + MetricCompiler.viewName(METRIC));
                return "dropped";
            } catch (SQLException e) {
                return e.getSQLState();
            } finally {
                c.rollback();
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The read's own statement timeout ({@code AskToSqlAgent.STATEMENT_TIMEOUT}): what the probes leave behind. */
    private static final String USABLE = "5s";

    /**
     * What a statement after the probes, in the read's transaction, says: the statement timeout in force (the read's
     * own, never what a probe's budget left), or its SQLSTATE.
     */
    private AtomicReference<String> afterProbes() {
        AtomicReference<String> after = new AtomicReference<>();
        agent.afterProbesForTest(c -> {
            try {
                after.set(Jdbc.queryOne(c, "MetricCitationIT.after", "SELECT current_setting('statement_timeout')",
                    ps -> {}, rs -> rs.getString(1)).orElseThrow());
            } catch (RuntimeException e) {
                after.set(Jdbc.sqlStateOf(e));
            }
        });
        return after;
    }

    /**
     * #2186: with the orders and their metric on the card, "orders of more than 15 EUR" read as the segments whose total is
     * over 15 is refused before it runs, naming both readings; asked "in total", the same SQL runs and is cited.
     */
    @Test
    void theOrdersOverAnAmountAreNeverReadFromTheSegmentsTotal() {
        saveCard(both());
        String sql = "SELECT segment FROM " + VIEW + " WHERE total > 15";

        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn("Retail.");
        AskResult rows = agent.ask(TENANT, SCOPE, "Which segments have orders of more than 15 EUR?", "en");
        assertThat(rows.abstained()).isTrue();
        assertThat(rows.answer()).isEqualTo(AskSentences.totalForRows("en", "Open orders", "total", "amount",
            "acmecite2150"));
        assertThat(rows.rowCount()).isZero();
        Mockito.verify(chatPort, Mockito.times(1)).chat(Mockito.anyString());

        Mockito.reset(chatPort);
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn("Retail.");
        AskResult total = agent.ask(TENANT, SCOPE, "Which segments have orders of more than 15 EUR in total?", "en");
        assertThat(total.abstained()).as(total.answer()).isFalse();
        assertThat(total.rows()).extracting(r -> r.get("segment")).containsExactly("retail");
    }

    private AskResult ask(String sql, String answer) {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn(answer);
        return agent.ask(TENANT, SCOPE, "open orders?", "en");
    }

    /** The read as an ask takes it, with the disputed-row plan of {@code planned} and the metrics {@code run} names. */
    private AskToSqlAgent.Read repeatableRead(String planned, String run, SchemaCard card) {
        var plan = agent.probePlan(TENANT, planned, planned, card);
        assertThat(plan).as("a disputed-row plan").isPresent();
        return agent.read(TENANT, plan, run, card, MetricReads.viewsRead(run, card), Set.of());
    }

    /** Wholesale beside retail: 7 EUR in 2 orders, 4 and 3, which are no value of the metric. */
    private void twoGroups() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES "
            + "(1, 'O3', 'open', 4, 'wholesale'), (1, 'O4', 'open', 3, 'wholesale')");
        saveCard(both());
    }

    private void apply(String name, String fn, long tenant) {
        apply(name, fn, tenant, "by: [segment]");
    }

    /** {@code by} is the spec's line of groups, blank for a metric of one row. */
    private void apply(String name, String fn, long tenant, String by) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: cite2150
              title: Open orders
              source:
                entity: AcmeCite2150
              %s
              measures:
                total:  { %s: amount, unit: EUR }
                orders: { count: rows }
            """.formatted(name, by, fn);
        assertThat(metrics.apply(parser.parse(yaml), yaml, null, tenant)).isInstanceOf(MetricApplyResult.Applied.class);
    }

    private List<SchemaCard.Table> both() {
        List<SchemaCard.Table> tables = new ArrayList<>(entitySchemas.resolve(TENANT, SCOPE));
        tables.addAll(metricSchemas.resolve(TENANT, SCOPE));
        return tables;
    }

    /** A completed run of the entity's writer, started and ended at {@code at}, that read a file written then. */
    private void landed(String at) {
        sql("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, "
            + "ended_at, source_coverage_at) VALUES (1, '" + CONNECTOR + "', 'Completed', 'Incremental', 'test', '" + at
            + "', '" + at + "', '" + at + "')");
    }

    private void saveCard(List<SchemaCard.Table> tables) {
        cards.save(TENANT, SCOPE, new SchemaCard(SCOPE, tables));
    }

    private int currentVersion() {
        return Jdbc.queryOne(adminDs, "MetricCitationIT.version",
            "SELECT definition_version FROM core.metric_manifest WHERE name = ?", ps -> ps.setString(1, METRIC),
            rs -> rs.getInt(1)).orElseThrow();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
