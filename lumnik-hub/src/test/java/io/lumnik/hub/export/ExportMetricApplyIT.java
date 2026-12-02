package io.lumnik.hub.export;

import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasKey;

/** #2242: the apply door of an Export of a materialised metric — what it accepts, and each refusal, named. */
@QuarkusTest
class ExportMetricApplyIT {

    @Inject MetricExportFixture fixture;

    static String export(String name, String scope, String metric, String columns) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: %s
            spec:
              scope: %s
              source:
                metric: %s
              columns: [%s]
              order: [article]
              format:
                kind: csv
              destination:
                kind: sftp
                host: sftp.supplier-a.example
                user: lumnik
                path: /inbound/coverage-${generation}.csv
                key_env: TEST_SFTP_KEY
                host_key_fingerprint: "SHA256:AAAA"
              mode: snapshot
            """.formatted(name, scope, metric, columns);
    }

    @BeforeEach
    void metric() throws Exception {
        fixture.create();
    }

    @AfterEach
    void clean() {
        fixture.clean();
    }

    static ValidatableResponse apply(String body) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(body).post("/api/exports/apply").then();
    }

    @Test
    void appliesAnExportOfAMaterialisedMetric() {
        apply(export("exp2242-a", "purchasing", MetricExportFixture.METRIC, "article, warehouse, stock"))
            .statusCode(200)
            .body("name", equalTo("exp2242-a"))
            .body("metric", equalTo(MetricExportFixture.METRIC))
            .body("$", not(hasKey("entity")));
        given().headers(TestIdentity.tenantAndUser(1)).get("/api/exports").then().statusCode(200)
            .body("findAll { it.name == 'exp2242-a' }.metric", hasItem(MetricExportFixture.METRIC))
            .body("findAll { it.name == 'exp2242-a' }.entityName", hasItem((Object) null));
    }

    @Test
    void aLiveMetricIsRefused() throws Exception {
        fixture.clean();
        fixture.createLive();
        apply(export("exp2242-b", "purchasing", MetricExportFixture.METRIC, "article, stock"))
            .statusCode(400)
            .body("error", equalTo("spec.source.metric: metric " + MetricExportFixture.METRIC
                + " is not materialised (materialize: true)"));
    }

    @Test
    void aLiveMetricOfAnotherScopeIsRefusedForItsScope() throws Exception {
        fixture.clean();
        fixture.createLive();
        apply(export("exp2242-b", "sales", MetricExportFixture.METRIC, "article, stock"))
            .statusCode(400)
            .body("error", equalTo("spec.scope 'sales' is not the scope of metric '" + MetricExportFixture.METRIC + "'"));
    }

    @Test
    void anUnknownMetricIsRefused() {
        apply(export("exp2242-c", "purchasing", "nope2242", "article"))
            .statusCode(400).body("error", equalTo("spec.source.metric: no metric named 'nope2242'"));
    }

    @Test
    void aScopeThatIsNotTheMetricsIsRefused() {
        apply(export("exp2242-d", "sales", MetricExportFixture.METRIC, "article"))
            .statusCode(400).body("error", equalTo("spec.scope 'sales' is not the scope of metric '"
                + MetricExportFixture.METRIC + "'"));
    }

    @Test
    void aColumnNotInTheViewIsRefused() {
        apply(export("exp2242-e", "purchasing", MetricExportFixture.METRIC, "article, nope"))
            .statusCode(400).body("error", equalTo("spec.columns: 'nope' is not a column of metric '"
                + MetricExportFixture.METRIC + "'"));
    }

    @Test
    void aFilterColumnNotInTheViewIsRefused() {
        apply(export("exp2242-f", "purchasing", MetricExportFixture.METRIC, "article")
                .replace("  mode: snapshot", "  filter: [{column: nope, equals: SUP-A}]\n  mode: snapshot"))
            .statusCode(400).body("error", equalTo("spec.filter[0].column: 'nope' is not a column of metric '"
                + MetricExportFixture.METRIC + "'"));
    }

    @Test
    void aKeyNotExportedFiltersTheRows() {
        apply(export("exp2242-g", "purchasing", MetricExportFixture.METRIC, "article, stock")
                .replace("  mode: snapshot", "  filter: [{column: supplier, equals: SUP-A}]\n  mode: snapshot"))
            .statusCode(200);
    }
}
