package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * #2243: an Export of a metric subscribed to its publication stores the subscription and the position from which a
 * publication is owed ({@code on_xact}, the apply's transaction), kept by an identical re-apply.
 */
@QuarkusTest
class ExportMetricOnApplyIT extends ExportMetricITSupport {

    static final String COLUMNS = "article, warehouse, stock";

    String applyOn() {
        apply(exportOn(path("coverage-${generation}.csv"), COLUMNS, "article")).statusCode(200);
        return subscription();
    }

    @Test
    void aSubscribedExportStoresItsSubscriptionAndBoundary() {
        String[] stored = applyOn().split(" ");
        assertThat(stored[0]).isEqualTo("exp2242_coverage");
        assertThat(stored[1]).isNotEqualTo("-");
    }

    @Test
    void anIdenticalReApplyKeepsTheBoundary() {
        assertThat(applyOn()).isEqualTo(applyOn());
    }

    @Test
    void addingTheSubscriptionMovesTheBoundary() {
        assertThat(subscription()).as("the hand-run Export the support applied").isEqualTo("- -");
        assertThat(applyOn()).doesNotContain("-");
        applyExport(path("coverage-${generation}.csv")).statusCode(200);
        assertThat(subscription()).as("the subscription removed").isEqualTo("- -");
    }

    @Test
    void onMetricNotTheSourceIs400() {
        apply(exportOn(path("coverage-${generation}.csv"), COLUMNS, "article")
                .replace("metric: exp2242_coverage}", "metric: other}"))
            .statusCode(400)
            .body("error", equalTo("spec.on.metric: 'other' must be spec.source.metric 'exp2242_coverage'"));
    }

    @Test
    void aMaterializeFalseMetricIsRefusedWithOn() {
        fixture.applyMetric(false, "stock: { sum: qty, unit: u }");
        apply(exportOn(path("coverage-${generation}.csv"), COLUMNS, "article")).statusCode(400)
            .body("error", equalTo("spec.source.metric: metric exp2242_coverage is not materialised (materialize: true)"));
    }

    // ── lm export list (#2243 §7): the subscription named, and why it cannot fire ──────────────────────────────────

    ValidatableResponse listed() {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports").then().statusCode(200);
    }

    @Test
    void theListNamesTheNewestResultOfTheMetric() {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        applyOn();
        fixture.publish(TENANT);
        listed().body("[0].on", equalTo("newest result of exp2242_coverage"))
            .body("[0].waiting", nullValue())
            .body("[0].metric", equalTo("exp2242_coverage"));
    }

    @Test
    void theListSaysTheMetricIsNotComputedYet() {
        applyOn();
        listed().body("[0].waiting", equalTo("metric exp2242_coverage is not computed yet"))
            .body("[0].waitingPasses", equalTo(true));
    }

    @Test
    void theListSaysTheMetricIsNotMaterialised() {
        applyOn();
        fixture.applyMetric(false, "stock: { sum: qty, unit: u }");
        listed().body("[0].waiting", equalTo("metric exp2242_coverage is not materialised"))
            .body("[0].waitingPasses", nullValue());
    }

    @Test
    void theListSaysTheMetricHasNoColumn() {
        applyOn();
        fixture.applyMetric("total: { sum: qty, unit: u }");
        listed().body("[0].waiting", equalTo("metric exp2242_coverage has no column stock"));
    }

    @Test
    void theListSaysTheScope() {
        applyOn();
        fixture.applyMetricInScope("sales", "stock: { sum: qty, unit: u }");
        listed().body("[0].waiting", equalTo("scope purchasing is not metric exp2242_coverage's"));
    }

    @Test
    void theListSaysTheMetricDoesNotExist() {
        applyOn();
        fixture.dropMetric();
        listed().body("[0].waiting", equalTo("metric exp2242_coverage does not exist"));
    }

    @Test
    void aHandRunMetricExportHasNoOnAndNoWaiting() {
        listed().body("[0].on", nullValue()).body("[0].waiting", nullValue())
            .body("[0].metric", equalTo("exp2242_coverage"));
    }

    /** M2: one stored manifest that no longer parses says so on its own row, never fails the whole list. */
    @Test
    void anUnparsableStoredManifestSaysSoAndTheListStands() {
        applyOn();
        Jdbc.update(adminDs, "break", "UPDATE connector.export_manifest SET yaml_text = 'kind: Export' "
            + "WHERE tenant_id = ? AND name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            });
        listed().body("[0].name", equalTo(EXPORT)).body("[0].waiting", startsWith("its stored manifest no longer reads: "));
    }
}
