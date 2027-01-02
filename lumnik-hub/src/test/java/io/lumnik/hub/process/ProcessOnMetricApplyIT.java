package io.lumnik.hub.process;

import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.lumnik.hub.process.MetricWatchFixture.METRIC;
import static io.lumnik.hub.process.MetricWatchFixture.PROCESS;
import static io.lumnik.hub.process.MetricWatchFixture.process;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * #2212, spec §6, §8, §12: the doors of a Process on a metric — apply (refusals, baseline, recheck), enable, disable,
 * rm, list — through {@code /api/processes}, on a real materialised metric ({@link MetricWatchFixture}).
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ProcessOnMetricApplyIT {

    @Inject ProcessManifestStore store;

    @Inject MetricWatchFixture f;

    @BeforeEach
    void setUp() throws Exception {
        f.setUp();
    }

    @AfterEach
    void clean() {
        f.clean();
        f.sql("DELETE FROM core.process_manifest WHERE tenant_id = 1 AND name = 'row-2212'");
    }

    private ValidatableResponse post(String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).when().post("/api/processes/apply").then();
    }

    private void enabled(boolean on) {
        given().headers(TestIdentity.tenantAndUser(1)).contentType("application/json")
            .body("{\"enabled\": " + on + "}").when().put("/api/processes/" + PROCESS + "/enabled")
            .then().statusCode(200);
    }

    /** The Process's watches that hold {@code predicate} ({@code true}: all of them). */
    private long watches(String predicate) {
        return f.scalar("SELECT count(*) FROM core.process_watch w JOIN core.process_manifest m ON m.id = w.process_id "
            + "WHERE m.tenant_id = 1 AND m.name = '" + PROCESS + "' AND " + predicate);
    }

    @Test
    void apply_baselines_silently() {
        f.publish(1, "A=8");
        post(process(PROCESS, "stock < 15")).statusCode(200)
            .body("name", equalTo(PROCESS)).body("metric", equalTo(METRIC)).body("emit", equalTo("decision.low-stock"))
            .body("table", nullValue());
        assertThat(f.decisions(1, PROCESS)).as("A was already inside: the baseline").isEmpty();
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);
        assertThat(watches("w.recheck_due_at IS NOT NULL")).as("the door's recheck ran after its commit").isZero();
    }

    /** #2889: as a Process on rows. */
    @Test
    void applying_a_disabled_process_says_that_it_is_still_disabled() {
        f.publish(1, "A=8");
        post(process(PROCESS, "stock < 15")).statusCode(200).body("warnings", nullValue());
        enabled(false);
        post(process(PROCESS, "stock < 15")).statusCode(200).body("warnings",
            equalTo(List.of("still disabled, as it was before this apply: lm process enable " + PROCESS + " turns it on")));
        enabled(true);
        post(process(PROCESS, "stock < 15")).statusCode(200).body("warnings", nullValue());
    }

    @Test
    void each_refusal_is_a_400() {
        post(process(PROCESS, "stock < 15").replace("metric: watch2212", "metric: nope")).statusCode(400)
            .body("error", equalTo("spec.on.metric: no metric named nope"));
        post(process(PROCESS, "stock < 15").replace("scope: supply", "scope: sales")).statusCode(400)
            .body("error", equalTo("spec.scope must be the scope of watch2212: a decision shows the metric's values"));
        post(process(PROCESS, "days < 3")).statusCode(400)
            .body("error", equalTo("spec.when: days is not a column of watch2212"));
        assertThat(f.scalar("SELECT count(*) FROM core.process_manifest WHERE tenant_id = 1 AND name = '" + PROCESS
            + "'")).as("nothing stored").isZero();
    }

    /** #2304: a Process that reads a periods column declares its roll, and is refused without one, nothing stored. */
    @Test
    void aMetricProcessWithoutRollOnAPeriodIsRefused() {
        f.applyEntity("{ code: code, stock: stock, qty: qty, seen: seen }");
        f.applyMetric(MetricWatchFixture.metric(MetricWatchFixture.STOCK).replace("  measures:",
            "  periods:\n    trimestre: { on: seen, period: quarter, compare: to_date, measures: [stock] }\n  measures:"));
        String periodic = process(PROCESS, "trimestre_days > 0");
        post(periodic).statusCode(400).body("error", equalTo("spec.roll is required: the Process reads trimestre_days, "
            + "a column of the periods entry trimestre; declare roll: rearm (a new period starts every subject outside) "
            + "or roll: continue (the state crosses the period)"));
        assertThat(f.scalar("SELECT count(*) FROM core.process_manifest WHERE tenant_id = 1 AND name = '" + PROCESS
            + "'")).as("nothing stored").isZero();
        post(periodic.replace("  when:", "  roll: continue\n  when:")).statusCode(200);
        post(process(PROCESS, "stock < 15").replace("  when:", "  roll: rearm\n  when:")).statusCode(400)
            .body("error", equalTo(MetricProcessFit.ROLL_DOES_NOTHING));
    }

    @Test
    void an_identical_re_apply_keeps_the_watch() {
        long g1 = f.publish(1, "A=18");
        post(process(PROCESS, "stock < 15")).statusCode(200);
        f.publish(1, "A=18");
        post(process(PROCESS, "stock < 15")).statusCode(200);
        assertThat(f.watch(1, PROCESS).baselineGeneration()).isEqualTo(g1);
        post(process(PROCESS, "stock < 10")).statusCode(200);
        assertThat(f.watch(1, PROCESS).baselineCause()).isEqualTo("the condition changed");
    }

    @Test
    void disable_keeps_enable_rebaselines() {
        f.publish(1, "A=18");
        post(process(PROCESS, "stock < 15")).statusCode(200);
        enabled(false);
        f.publish(1, "A=8");   // an entry while off: not observed, neither lost nor invented
        enabled(true);
        assertThat(f.decisions(1, PROCESS)).isEmpty();
        assertThat(f.watch(1, PROCESS).baselineCause()).isEqualTo("the process was enabled again");
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);
    }

    /** An enable of an enabled Process changes nothing: a new baseline would swallow an entry not yet evaluated (review). */
    @Test
    void enabling_an_enabled_process_keeps_its_watch() {
        f.publish(1, "A=18");
        post(process(PROCESS, "stock < 15")).statusCode(200);
        f.publish(1, "A=8");   // its event not swept yet
        enabled(true);
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).as("the entry is still news").hasSize(1);
    }

    /**
     * Enabled while it does not fit, a Process still forgets what it saw before: once the metric fits again, its first
     * generation is a new baseline, never a comparison with rows from before the disable (review).
     */
    @Test
    void enabling_an_unfit_process_forgets_what_it_saw() {
        f.publish(1, "A=18");
        post(process(PROCESS, "stock < 15")).statusCode(200);
        enabled(false);
        f.applyEntity("{ code: code, qty: qty }");   // the metric over it turns invalid
        enabled(true);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.SUSPENDED);
        f.applyEntity("{ code: code, stock: stock, qty: qty }");
        f.applyMetric(MetricWatchFixture.metric(MetricWatchFixture.STOCK));
        f.publish(1, "A=8");
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).baselineCause()).isEqualTo("the process was enabled again");
        assertThat(f.decisions(1, PROCESS)).as("a baseline, silent").isEmpty();
    }

    @Test
    void rm_drops_the_watch() {
        f.publish(1, "A=18");
        post(process(PROCESS, "stock < 15")).statusCode(200);
        assertThat(watches("true")).isEqualTo(1);
        given().headers(TestIdentity.tenantAndUser(1)).when().delete("/api/processes/" + PROCESS)
            .then().statusCode(204);
        assertThat(watches("true")).isZero();
    }

    @Test
    void list_shows_what_it_watches() {
        f.publish(1, "A=18");
        post(process(PROCESS, "stock < 15")).statusCode(200);
        String rowYaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: row-2212 }
            spec:
              scope: supply
              on: { event: data.row.changed, table: connector.t_watch2212 }
              when: [ code=A ]
              emit: { type: decision.row, message: "x" }
            """;
        store.upsert(1, new ProcessManifestParser().parse(rowYaml), rowYaml, null);
        String watching = "find { it.name == '" + PROCESS + "' }";
        String row = "find { it.name == 'row-2212' }";
        given().headers(TestIdentity.tenantAndUser(1)).when().get("/api/processes").then().statusCode(200)
            .body(watching + ".metric", equalTo(METRIC))
            .body(watching + ".state", equalTo("observing"))
            .body(watching + ".table", nullValue())
            .body(watching + ".reason", nullValue())
            .body(row + ".table", equalTo("connector.t_watch2212"))
            .body(row + ".metric", nullValue())
            .body(row + ".state", nullValue());

        f.applyMetric(MetricWatchFixture.metric("qty: { sum: qty, unit: u }"));
        f.build(1);
        f.evaluate(1, PROCESS);
        given().headers(TestIdentity.tenantAndUser(1)).when().get("/api/processes").then().statusCode(200)
            .body(watching + ".state", equalTo("suspended"))
            .body(watching + ".reason", equalTo("spec.when: stock is not a column of watch2212"));
    }
}
