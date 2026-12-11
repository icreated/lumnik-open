package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.MetricWatchEvaluator;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.process.watch.WatchTransition.Action;
import io.lumnik.hub.process.watch.WatchTransition.Anchor;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;

/**
 * #2304: a Process watching a metric's {@code periods} entry rolls its watch when the entry's anchor (its current
 * window's first day) moves forward — {@code rearm} starts every subject outside, {@code continue} lets the state
 * cross — and starts again silently when it moves back. The decline rule is the spec's: the quarter to date behind the
 * same days of the last quarter, once it counts 20 days. One writer of the sales table, its {@code Completed} runs
 * driving the coverage; each is attested at 10:00 UTC, the same day in Paris.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricProcessRollIT extends MetricOverTimeITSupport {

    static final String PROCESS = "roll2304";

    static final String QUARTER = """
        materialize: true
        by: [article]
        measures:
          ca: { sum: quantite, unit: EUR }
        periods:
          trimestre: { on: ordered_on, period: quarter, compare: to_date, measures: [ca] }""";

    static final String DECLINE = "[ \"trimestre_ca_current<{trimestre_ca_previous}\", \"trimestre_days>=20\" ]";

    static final LocalDate OCTOBER = LocalDate.parse("2026-10-01");

    /** The rule of {@code trimestre}, as its watch keeps it beside its anchor: never a date. */
    static final String QUARTERLY = "over ordered_on, the quarter to date against the previous quarter to the same "
        + "day (Europe/Paris)";

    @Inject MetricWatchEvaluator evaluator;

    UUID writer;

    /** Q2 sells 100 on 04-05 and 100 on 05-05, Q3 150 on 07-05: on 25 July, 150 against 100, outside. */
    @BeforeEach
    void salesAndAWriter() {
        processes();
        rows("'L1', 'A', '2026-04-05', 100", "'L2', 'A', '2026-05-05', 100", "'L3', 'A', '2026-07-05', 150");
        writer = writer("c2248_roll", TABLE);
    }

    @AfterEach
    void processes() {
        sql("DELETE FROM core.process_manifest WHERE tenant_id = 1 AND name = '" + PROCESS + "'");   // its watch too
        sql("DELETE FROM core.event_outbox WHERE tenant_id = 1 AND source = 'process:" + PROCESS + "'");
    }

    @Test
    void aDeclineDecidesOnceInAQuarter() {
        watched(QUARTER, "2026-07-25", "rearm", DECLINE);
        long g = coveredTo("2026-08-10");   // 150 against 200 (04-01 to 05-11): inside
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(decisions()).singleElement().asString().contains(":metric-gen:" + g + ":");
        coveredTo("2026-08-20");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(decisions()).as("still inside: once in the quarter").hasSize(1);
    }

    @Test
    void aNewQuarterRearmsAndDecidesAgainWhileTheFirstStaysOpen() {
        long baseline = watched(QUARTER, "2026-07-25", "rearm", DECLINE);
        long t3 = coveredTo("2026-08-10");
        evaluate();
        rows("'L4', 'A', '2026-10-05', 100");
        long t4 = coveredTo("2026-10-25");   // 100 against Q3's first 24 days, 150: still inside
        assertThat(evaluate()).isEqualTo(Action.REARM);
        List<String> keys = decisions();
        assertThat(keys).hasSize(2);
        assertThat(keys.get(0)).contains(":metric-gen:" + t3 + ":");
        assertThat(keys.get(1)).contains(":metric-gen:" + t4 + ":");
        // a roll closes and acks nothing: the inbox is human work, and both obligations are in it
        given().headers(TestIdentity.tenantAndUser(1)).queryParam("process", PROCESS).when().get("/api/inbox")
            .then().statusCode(200).body("size()", is(2)).body("acked", everyItem(is(false)));
        assertThat(watch().periodGeneration()).isEqualTo(t4);
        assertThat(watch().periodStarted()).isEqualTo(Map.of("trimestre", OCTOBER));
        // the first entered from outside, at the generation before; the second at the new quarter's first result
        assertThat(evidence("'entered_since'")).containsExactly("{\"last_outside_generation\": " + baseline + "}",
            "{\"period_started\": [{\"entry\": \"trimestre\", \"start\": \"2026-10-01\"}]}");
        assertThat(evidence("'values'->0->>'definition'").getLast()).isEqualTo("sum(quantite), by article; over "
            + "ordered_on, the quarter to date (Europe/Paris): ca over the current window; current [2026-10-01, "
            + "2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T10:00:00Z");
        assertThat(evidence("'values'->0->'window'").getLast()).isEqualTo("{\"days\": 24, \"entry\": \"trimestre\", "
            + "\"current_end\": \"2026-10-25\", \"previous_end\": \"2026-07-25\", \"current_start\": \"2026-10-01\", "
            + "\"coverage_as_of\": \"2026-10-25T10:00:00Z\", \"previous_start\": \"2026-07-01\"}");
    }

    /**
     * #2301 PR 2, Review Focus 3: a table of bands under {@code rearm}. A new quarter starts every group in no band,
     * so each one in a band rises from the default once, citing the period it entered in; the next result is quiet.
     */
    @Test
    void aRollUnderRearmDecidesEachBandedGroupOnce() {
        applied(metric(QUARTER));
        rows("'L5', 'B', '2026-07-06', 60");
        coveredTo("2026-07-25");   // A 150, B 60
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata:
              name: %s
            spec:
              scope: desk
              on: { event: metric.published, metric: %s }
              roll: rearm
              bands:
                - name: palier-2
                  when: [ "trimestre_ca_current>=140" ]
                  message: "{article} au palier 2"
                - name: palier-1
                  when: [ "trimestre_ca_current>=50" ]
                  message: "{article} au palier 1"
              default: { name: hors-palier }
              emit: { type: decision.bands2301 }
            """.formatted(PROCESS, METRIC);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).when().post("/api/processes/apply").then().statusCode(200);
        coveredTo("2026-08-10");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(decisions()).as("each group kept its band: silent").isEmpty();

        rows("'L4', 'A', '2026-10-05', 150", "'L6', 'B', '2026-10-06', 60");
        long t4 = coveredTo("2026-10-25");
        assertThat(evaluate()).isEqualTo(Action.REARM);
        assertThat(decisions()).hasSize(2).allSatisfy(k -> assertThat(k).contains(":metric-gen:" + t4 + ":"));
        assertThat(admin("SELECT payload->'band'->>'name', payload->'band'->>'from', payload->'band'->>'move' FROM "
            + "core.event_outbox WHERE tenant_id = " + TENANT + " AND source = 'process:" + PROCESS + "' ORDER BY "
            + "payload->'band'->>'name'")).containsExactly(List.of("palier-1", "hors-palier", "rise"),
            List.of("palier-2", "hors-palier", "rise"));
        assertThat(evidence("'entered_since'")).containsOnly(
            "{\"period_started\": [{\"entry\": \"trimestre\", \"start\": \"2026-10-01\"}]}");

        coveredTo("2026-11-05");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(decisions()).as("once in the quarter").hasSize(2);
    }

    @Test
    void aRuleSilentOnTheQuartersFirstDays() {
        watched(QUARTER, "2026-07-25", "rearm", DECLINE);
        coveredTo("2026-08-10");
        evaluate();
        rows("'L4', 'A', '2026-10-05', 100");
        coveredTo("2026-10-10");   // 100 against 150 already, on 9 days
        assertThat(evaluate()).as("the quarter rolls").isEqualTo(Action.REARM);
        assertThat(decisions()).as("below 20 days the rule is false: outside").hasSize(1);
        long g = coveredTo("2026-10-25");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(decisions()).hasSize(2).last().asString().contains(":metric-gen:" + g + ":");
    }

    /** Review Focus 2: a coverage on the quarter's first day writes its bounds and no value; the watch rolls on it. */
    @Test
    void aRollOnTheFirstDayDecidesNothingYet() {
        watched(QUARTER, "2026-07-25", "rearm", DECLINE);
        coveredTo("2026-08-10");
        evaluate();
        rows("'L4', 'A', '2026-10-05', 100");
        long first = coveredTo("2026-10-01");
        assertThat(published("trimestre_current_start::text, trimestre_days::text, trimestre_ca_current::text, "
            + "trimestre_ca_previous::text")).containsExactly("2026-10-01", "0", null, null);
        assertThat(evaluate()).isEqualTo(Action.REARM);
        assertThat(decisions()).hasSize(1);
        assertThat(watch().periodGeneration()).isEqualTo(first);
        assertThat(watch().periodStarted()).isEqualTo(Map.of("trimestre", OCTOBER));
        coveredTo("2026-10-25");
        evaluate();
        assertThat(decisions()).as("the quarter's first result where the rule holds").hasSize(2);
    }

    @Test
    void continueLetsTheStateCrossTheQuarter() {
        watched(QUARTER, "2026-07-25", "continue", DECLINE);
        coveredTo("2026-08-10");
        evaluate();
        coveredTo("2026-09-30");   // inside at T3's end: 150 against the whole Q2, 200
        evaluate();
        rows("'L4', 'A', '2026-10-05', 100");
        long t4 = coveredTo("2026-10-25");   // inside at T4's first result
        assertThat(evaluate()).as("rolled, the state crossing it").isEqualTo(Action.COMPARE);
        assertThat(decisions()).as("still inside: no new decision").hasSize(1);
        assertThat(watch().periodGeneration()).isEqualTo(t4);
        assertThat(watch().periodStarted()).isEqualTo(Map.of("trimestre", OCTOBER));
    }

    @Test
    void anAnchorMovingBackDecidesNothing() {
        rows("'L4', 'A', '2026-10-05', 500");   // T4 well ahead of T3: outside
        watched(QUARTER, "2026-07-25", "rearm", DECLINE);
        coveredTo("2026-10-25");
        assertThat(evaluate()).isEqualTo(Action.REARM);
        // the sources reset: a new feed attests up to 20 September only, back in T3, where A is inside (150 vs 200)
        run(writer("c2248_roll_new", TABLE), null, "Completed", Instant.parse("2026-09-20T10:00:00Z"));
        long back = build();
        assertThat(evaluate()).isEqualTo(Action.BASELINE);
        assertThat(decisions()).as("a silent start, never a decision").isEmpty();
        assertThat(admin("SELECT w.baseline_cause, w.baseline_generation::text, w.anchors::text, "
            + "w.period_started::text FROM core.process_watch w JOIN core.process_manifest m ON m.id = w.process_id "
            + "WHERE m.tenant_id = 1 AND m.name = '" + PROCESS + "'")).containsExactly(Arrays.asList(
                "the period of trimestre moved back", String.valueOf(back), "[{\"rule\": \"" + QUARTERLY + "\", "
                + "\"entry\": \"trimestre\", \"start\": \"2026-07-01\"}]", null));
    }

    /** Review Focus 5: a generation without a group keeps the anchors; the next one with points rolls. */
    @Test
    void aGenerationWithNoPointKeepsTheAnchors() {
        watched(QUARTER, "2026-07-25", "rearm", DECLINE);
        sql("DELETE FROM connector." + TABLE + " WHERE tenant_id = " + TENANT);
        coveredTo("2026-10-10");   // in T4, but no point: no anchor
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(watch().anchors())
            .isEqualTo(Map.of("trimestre", new Anchor(QUARTERLY, LocalDate.parse("2026-07-01"))));
        rows("'L1', 'A', '2026-04-05', 100", "'L2', 'A', '2026-05-05', 100", "'L3', 'A', '2026-07-05', 150",
            "'L4', 'A', '2026-10-05', 100");
        long t4 = coveredTo("2026-10-25");
        assertThat(evaluate()).as("rolled against the anchor kept").isEqualTo(Action.REARM);
        assertThat(watch().periodGeneration()).isEqualTo(t4);
        assertThat(decisions()).hasSize(1);
    }

    /**
     * Two entries in one metric, read through its published view; only the month rolls on 1 November. The month's
     * first day has no value: A is unknown there, bridged outside, and enters once the rule holds (no November sale
     * against October's 100).
     */
    @Test
    void aMonthRollingAloneStartsOnlyTheMonth() {
        String twoEntries = QUARTER + "\n  mois: { on: ordered_on, period: month, compare: to_date, measures: [ca] }";
        String both = "mois_current_start::text, mois_days::text, trimestre_current_start::text, trimestre_days::text";
        rows("'L4', 'A', '2026-10-05', 100");
        long october = watched(twoEntries, "2026-10-31", "rearm",
            "[ \"mois_ca_current<{mois_ca_previous}\", \"trimestre_days>=20\" ]");
        assertThat(published(both)).containsExactly("2026-10-01", "30", "2026-10-01", "30");
        long november = coveredTo("2026-11-01");
        assertThat(published(both)).containsExactly("2026-11-01", "0", "2026-10-01", "31");
        assertThat(evaluate()).isEqualTo(Action.REARM);
        Watch w = watch();
        assertThat(w.anchors()).isEqualTo(Map.of("mois", new Anchor(QUARTERLY.replace("quarter", "month"),
            LocalDate.parse("2026-11-01")), "trimestre", new Anchor(QUARTERLY, OCTOBER)));
        assertThat(w.anchors().sequencedKeySet()).as("the Process's order").containsExactly("mois", "trimestre");
        assertThat(w.periodGeneration()).isEqualTo(november);
        assertThat(w.periodStarted()).isEqualTo(Map.of("mois", LocalDate.parse("2026-11-01")));
        assertThat(admin("SELECT w.period_started::text FROM core.process_watch w JOIN core.process_manifest m "
            + "ON m.id = w.process_id WHERE m.tenant_id = 1 AND m.name = '" + PROCESS + "'"))
            .containsExactly(List.of("[{\"entry\": \"mois\", \"start\": \"2026-11-01\"}]"));
        assertThat(decisions()).as("unknown at the roll: no decision").isEmpty();
        assertThat(admin("SELECT s.state, s.last_outside_generation::text FROM core.process_watch_subject s "
            + "JOIN core.process_manifest m ON m.id = s.process_id WHERE m.tenant_id = 1 AND m.name = '" + PROCESS
            + "'"))
            .as("a bridge from the last generation").containsExactly(List.of("OUTSIDE", String.valueOf(october)));

        long entered = coveredTo("2026-11-10");   // 0 against 100 over the month's first 9 days
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        coveredTo("2026-11-12");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(decisions()).as("A enters once").singleElement().asString()
            .contains(":metric-gen:" + entered + ":");
        assertThat(evidence("'entered_since'")).as("never seen outside since the month started; the quarter did not "
            + "roll").containsExactly("{\"period_started\": [{\"entry\": \"mois\", \"start\": \"2026-11-01\"}]}");
    }

    /**
     * The entry read by the message alone: the metric re-applied from the quarter to the month in November moves the
     * anchor from 2026-10-01 to 2026-11-01 — a new definition, never a new period: a silent baseline that names it, and
     * no group decides again.
     */
    @Test
    void aNewRuleOfAnEntryReadByTheMessageIsABaselineNeverARoll() {
        rows("'L4', 'A', '2026-10-05', 100");
        watched(QUARTER, "2026-10-25", "rearm", "[ \"ca>100\" ]");   // A inside (450), silently
        assertThat(watch().anchors()).isEqualTo(Map.of("trimestre", new Anchor(QUARTERLY, OCTOBER)));
        applied(metric(QUARTER.replace("period: quarter", "period: month")));
        long november = coveredTo("2026-11-10");
        assertThat(published("trimestre_current_start::text")).containsExactly("2026-11-01");
        assertThat(evaluate()).isEqualTo(Action.BASELINE);
        assertThat(decisions()).as("a new rule decides nothing").isEmpty();
        assertThat(admin("SELECT w.baseline_cause, w.baseline_generation::text, w.anchors::text, "
            + "w.period_started::text FROM core.process_watch w JOIN core.process_manifest m ON m.id = w.process_id "
            + "WHERE m.tenant_id = 1 AND m.name = '" + PROCESS + "'")).containsExactly(Arrays.asList(
                "the definition of the periods entry trimestre changed", String.valueOf(november),
                "[{\"rule\": \"" + QUARTERLY.replace("quarter", "month") + "\", \"entry\": \"trimestre\", "
                + "\"start\": \"2026-11-01\"}]", null));
        coveredTo("2026-11-12");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(decisions()).as("still inside: never news").isEmpty();
    }

    /**
     * The final review's residual: a message that starts reading an entry on a re-apply is no baseline (the message is
     * not in the fingerprint), so the entry is recorded with its rule at the next generation; the metric re-applied
     * from the quarter to the month in November is then a new rule — a silent baseline naming the entry, never a roll
     * that decides again for a group inside.
     */
    @Test
    void anEntryTheMessageStartsReadingKeepsItsRuleForTheWatch() {
        rows("'L4', 'A', '2026-10-05', 1000");   // A: 1350 in all, inside ca>1000
        applied(metric(QUARTER));
        long baseline = coveredTo("2026-10-25");
        process(null, "[ \"ca>1000\" ]", "{article}: {ca}");
        assertThat(watch().baselineGeneration()).isEqualTo(baseline);
        process("rearm", "[ \"ca>1000\" ]", "{article}: {trimestre_ca_current}");
        assertThat(watch().baselineGeneration()).as("a new message is no baseline").isEqualTo(baseline);
        assertThat(watch().anchors()).as("nothing read yet").isEmpty();
        coveredTo("2026-10-26");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(watch().anchors()).as("recorded with its rule, never a roll")
            .isEqualTo(Map.of("trimestre", new Anchor(QUARTERLY, OCTOBER)));
        applied(metric(QUARTER.replace("period: quarter", "period: month")));
        long november = coveredTo("2026-11-10");
        assertThat(evaluate()).as("a new rule, never a new period").isEqualTo(Action.BASELINE);
        assertThat(decisions()).as("A stayed inside: no group decides again").isEmpty();
        assertThat(watch().baselineCause()).isEqualTo("the definition of the periods entry trimestre changed");
        assertThat(watch().baselineGeneration()).isEqualTo(november);
        assertThat(watch().anchors()).isEqualTo(Map.of("trimestre",
            new Anchor(QUARTERLY.replace("quarter", "month"), LocalDate.parse("2026-11-01"))));
    }

    // --- helpers ---

    /** The metric applied and built on the sources attested to {@code day}, then the Process applied: its baseline. */
    long watched(String spec, String day, String roll, String when) {
        applied(metric(spec));
        long baseline = coveredTo(day);
        process(roll, when, "{article}: {trimestre_ca_current}");
        return baseline;
    }

    /** The Process applied (again) over the metric; {@code roll} null: none declared. Its baseline is silent. */
    void process(String roll, String when, String message) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata:
              name: %s
            spec:
              scope: desk
              on: { event: metric.published, metric: %s }
            %s  when: %s
              emit: { type: decision.decline2304, message: "%s" }
            """.formatted(PROCESS, METRIC, roll == null ? "" : "  roll: " + roll + "\n", when, message);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).when().post("/api/processes/apply").then().statusCode(200);
        assertThat(decisions()).as("the door's baseline is silent").isEmpty();
    }

    /** The writer attests its source up to {@code day}, then one build: its generation. */
    long coveredTo(String day) {
        run(writer, null, "Completed", Instant.parse(day + "T10:00:00Z"));
        return build();
    }

    Action evaluate() {
        return evaluator.evaluate(TENANT, id());
    }

    UUID id() {
        return UUID.fromString(admin("SELECT id::text FROM core.process_manifest WHERE tenant_id = " + TENANT
            + " AND name = '" + PROCESS + "'").getFirst().getFirst());
    }

    Watch watch() {
        UUID id = id();
        return Jdbc.transaction(adminDs, "MetricProcessRollIT.watch", c -> {
            return ProcessWatchStore.lock(c, TENANT, id).orElseThrow();
        });
    }

    /** The decisions' dedup keys, oldest first. */
    List<String> decisions() {
        return admin("SELECT dedup_key FROM core.event_outbox WHERE tenant_id = " + TENANT + " AND source = 'process:"
            + PROCESS + "' ORDER BY id").stream().map(List::getFirst).toList();
    }

    /** {@code path} of each decision's evidence ({@code payload->'evidence'->…}, as jsonb writes it), oldest first. */
    List<String> evidence(String path) {
        return admin("SELECT payload->'evidence'->" + path + " FROM core.event_outbox WHERE tenant_id = " + TENANT
            + " AND source = 'process:" + PROCESS + "' ORDER BY id").stream().map(List::getFirst).toList();
    }

    /** A's {@code columns}, as the published view reads them. */
    List<String> published(String columns) {
        return admin("SELECT " + columns + " FROM " + MetricCompiler.viewName(METRIC) + " WHERE article = 'A'")
            .getFirst();
    }
}
