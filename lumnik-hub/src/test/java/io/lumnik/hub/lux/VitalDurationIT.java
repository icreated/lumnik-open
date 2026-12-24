package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2578: a vital judges a punctuality share computed from the two dates a legacy export carries, through a duration
 * that leaves an open line empty. One that counts an open line to the sources' coverage moves the result each day with
 * the same content: a vital reads no such result yet, and Lux never reads a vital over it.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class VitalDurationIT {

    private static final String TABLE = "t_vital2578";
    private static final String ENTITY = "AcmeLate2578";
    private static final String METRIC = "late_share_2578";
    private static final String VITAL = "vt-late-2578";

    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /**
     * 20 orders, one a day from 2 March: order 1 delivered 3 days past its promise, order 3 two days early, order 20
     * not delivered yet, every other one on its day. One late out of 19 delivered: 0.0526, past watch (0.05), short of
     * critical (0.10). Counting the open order (1 of 20, 0.05) would read healthy; counting the early or the on-time
     * ones as late, critical.
     */
    @BeforeEach
    void orders() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, 1L, TABLE, "v_" + ENTITY.toLowerCase(), "order_no",
            "promised_on date", "delivered_on date");
        EntitySourceTableFixture.insertSeries(adminDs, 1L, TABLE, "order_no, promised_on, delivered_on",
            "'O-' || g, DATE '2026-03-01' + g::int, CASE g WHEN 1 THEN DATE '2026-03-01' + 4 "
                + "WHEN 3 THEN DATE '2026-03-01' + 1 WHEN 20 THEN NULL ELSE DATE '2026-03-01' + g::int END", 1, 20);
        admin().config(YamlBody.CONFIG).contentType("application/yaml").body("""
            kind: Entity
            name: %s
            scopes: [delivery]
            match: [order_no]
            sources:
              - table: %s
                map: { order_no: order_no, promised_on: promised_on, delivered_on: delivered_on }
            """.formatted(ENTITY, TABLE)).post("/api/entities/apply").then().statusCode(200);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.vital_manifest WHERE name = '" + VITAL + "'");
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector." + quoteIdent("v_" + ENTITY.toLowerCase()));
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '"
            + TABLE + "'");
    }

    @Test
    void aVitalJudgesTheShareOfOrdersDeliveredPastTheirPromise() {
        metric("empty");
        vital().then().statusCode(200);
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, METRIC);

        JsonNode rule = LuxContract.rule(integrator(), VITAL);

        assertThat(rule.at("/business/state").asText()).isEqualTo("watch");
        assertThat(Jdbc.queryOne(adminDs, "VitalDurationIT.cut", "SELECT coverage_fingerprint IS NULL FROM "
            + "core.metric_generation WHERE tenant_id = 1 AND metric = ? AND current", ps -> ps.setString(1, METRIC),
            rs -> rs.getBoolean(1))).as("a result cut at no coverage: its content alone says what it holds")
            .contains(true);
    }

    @Test
    void aDurationThatCountsAnOpenLineToTheCoverageIsNeverReadByLux() {
        metric("empty");
        vital().then().statusCode(200);

        metric("coverage");   // the same metric, its open order now counted to the sources' coverage

        assertThat(LuxContract.rule(integrator(), VITAL).at("/business/reason").asText()).isEqualTo("policy.invalid");
        vital().then().statusCode(400).body("error", equalTo("spec.metric: the metric's spec.durations.days_late.open "
            + "is coverage: its result is cut at the sources' coverage, which a vital does not read yet"));
    }

    /** The share of the orders delivered past their promise, from the two dates only, an open order as {@code open}. */
    private void metric(String open) {
        admin().config(YamlBody.CONFIG).contentType("application/yaml").body("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: delivery
              title: Late share
              source:
                entity: %s
              materialize: true
              durations:
                days_late: { from: promised_on, to: delivered_on, open: %s }
              measures:
                delivered: { count: days_late }
                late: { count: rows, where: [days_late>0] }
                share: { formula: "late / delivered", unit: ratio }
            """.formatted(METRIC, ENTITY, open)).post("/api/metrics/apply").then().statusCode(200);
    }

    private static Response vital() {
        return integrator().config(YamlBody.CONFIG).contentType("application/yaml").body("""
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: %s
            spec:
              metric: %s
              measure: share
              above: { watch: 0.05, critical: 0.10 }
            """.formatted(VITAL, METRIC)).post("/api/vitals/apply");
    }

    private static RequestSpecification integrator() {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_integrator"), null, 1L));
    }

    /** The Entity's and the metric's applies need both roles. */
    private static RequestSpecification admin() {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_integrator", "lm_admin"), null, 1L));
    }
}
