package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.process.watch.PublishedPoints;
import io.lumnik.hub.process.watch.WatchTransition.Action;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.ScopeMove;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.process.MetricWatchFixture.METRIC;
import static io.lumnik.hub.process.MetricWatchFixture.OTHER_METRIC;
import static io.lumnik.hub.process.MetricWatchFixture.PROCESS;
import static io.lumnik.hub.process.MetricWatchFixture.STOCK;
import static io.lumnik.hub.process.MetricWatchFixture.metric;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2212, spec §9 and §14: a Process watching a real materialised metric ({@link MetricWatchFixture}), evaluated by
 * hand. RlsEnforcedProfile, an existing profile: the build runs as the hub's.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricWatchEvaluatorIT {

    @Inject MetricWatchFixture f;
    @Inject MetricWatchEvaluator evaluator;
    @Inject MetricRefreshStore refreshes;
    @Inject ProcessManifestStore store;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void anEntityAndAMetricOverIt() throws Exception {
        f.setUp();
    }

    @AfterEach
    void clean() {
        f.clean();
    }

    // ── the §14 story ──────────────────────────────────────────────────────────────────────────

    @Test
    void a_baseline_is_silent_then_an_entry_opens_once() {
        long g1 = f.publish(1, "A=18", "B=8");
        assertThat(f.apply(1, PROCESS, "stock < 15", null)).isTrue();
        assertThat(f.decisions(1, PROCESS)).as("the baseline").isEmpty();

        long g2 = f.publish(1, "A=8", "B=8");
        // how recent its data is, as an as_of advance stamps it (no run lands in this fixture)
        f.sql("UPDATE core.metric_generation SET as_of = '2026-11-28T09:00:00Z' WHERE id = " + g2);
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.COMPARE);
        assertThat(f.decisions(1, PROCESS)).singleElement().satisfies(d -> {
            assertThat(d.entity()).isEqualTo("connector.metric_watch2212");
            assertThat(d.entityKey()).isEqualTo("{\"code\":\"A\"}");
            assertThat(d.dedupKey()).contains(":metric-gen:" + g2 + ":");
            assertThat(d.payload().path("message").asText()).isEqualTo("A: 8");
            assertThat(d.payload().path("process").asText()).isEqualTo(PROCESS);
            f.assertEvidence(d, g2, g1, "8", "7");
        });

        f.publish(1, "A=8", "B=8");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).as("still inside").hasSize(1);

        f.publish(1, "A=20", "B=8");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).hasSize(1);
        assertThat(f.rows(1, PROCESS)).as("A left: only B is inside").hasSize(1);

        f.publish(1, "A=7", "B=8");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).as("a new entry").hasSize(2);
    }

    /**
     * #2400: the decision freezes the ids of the source holding its result's date, as its generation stored them —
     * never a name; the inbox names them when it is read. A generation that stored none freezes nothing.
     */
    @Test
    void a_decision_freezes_the_ids_of_the_source_holding_its_date() {
        f.publish(1, "A=18", "B=18");
        f.apply(1, PROCESS, "stock < 15", null);
        long g2 = f.publish(1, "A=8", "B=18");
        f.sql("UPDATE core.metric_generation SET as_of = '2026-11-28T09:00:00Z', as_of_held_by = "
            + "'{\"connector\": \"24000000-0000-0000-0000-0000000000d1\", "
            + "\"endpoint\": \"24000000-0000-0000-0000-0000000000d2\"}' WHERE id = " + g2);
        f.evaluate(1, PROCESS);
        long g3 = f.publish(1, "A=8", "B=8");
        f.sql("UPDATE core.metric_generation SET as_of = '2026-11-29T09:00:00Z' WHERE id = " + g3);
        f.evaluate(1, PROCESS);

        assertThat(f.decisions(1, PROCESS)).hasSize(2).anySatisfy(d -> {
            JsonNode head = d.payload().path("evidence").path("metric");
            assertThat(head.path("generation").asLong()).isEqualTo(g2);
            // the outbox's jsonb keeps no key order: each id by its key
            JsonNode held = head.path("as_of_held_by");
            assertThat(held.size()).isEqualTo(2);
            assertThat(held.path("connector").asText()).isEqualTo("24000000-0000-0000-0000-0000000000d1");
            assertThat(held.path("endpoint").asText()).isEqualTo("24000000-0000-0000-0000-0000000000d2");
        }).anySatisfy(d -> {
            JsonNode head = d.payload().path("evidence").path("metric");
            assertThat(head.path("generation").asLong()).isEqualTo(g3);
            assertThat(head.has("as_of_held_by")).as("its generation stored none").isFalse();
        });
    }

    @Test
    void a_null_between_is_bridged() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        long g4 = f.publish(1, "A=20");
        f.evaluate(1, PROCESS);
        f.publish(1, "A=null");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).isEmpty();
        long g5 = f.publish(1, "A=7");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).singleElement()
            .satisfies(d -> {
                assertThat(d.dedupKey()).contains(":metric-gen:" + g5 + ":");
                f.assertEvidence(d, g5, g4, "7", "8");   // entered since G4, never the null generation
            });
    }

    /**
     * #2213 code review: the evidence cites a number as the metric published it, every digit and its scale — the text
     * {@code lm metric get} shows. An average keeps sixteen decimals; a sum over the Entity's trimmed values keeps none.
     */
    @Test
    void the_evidence_cites_the_value_as_published() {
        f.applyMetric(MetricWatchFixture.metric("stock: { avg: stock, unit: u }"));
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        long g2 = f.publish(1, "A=8");
        f.evaluate(1, PROCESS);
        String published = Jdbc.queryOne(adminDs, "MetricWatchEvaluatorIT.published",
            "SELECT (measures->'stock')::text FROM core.metric_point WHERE generation_id = ?", ps -> ps.setLong(1, g2),
            rs -> rs.getString(1)).orElseThrow();
        assertThat(published).as("an average publishes decimals").contains(".");
        assertThat(f.decisions(1, PROCESS)).singleElement().satisfies(d -> {
            assertThat(d.payload().path("evidence").path("values").get(0).path("value").asText()).isEqualTo(published);
            assertThat(d.payload().path("evidence").path("margin").path("value").asText()).isEqualTo(published);
        });
    }

    @Test
    void applied_without_a_generation_the_first_one_is_the_baseline() {
        assertThat(f.apply(1, PROCESS, "stock < 15", null)).isTrue();
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.UNKNOWN);
        f.publish(1, "A=8");
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.BASELINE);
        f.publish(1, "A=20");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).isEmpty();
        f.publish(1, "A=7");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).hasSize(1);
    }

    @Test
    void a_duplicate_evaluation_does_nothing() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, "A=8");
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.COMPARE);
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.NONE);
        assertThat(f.decisions(1, PROCESS)).hasSize(1);
    }

    @Test
    void two_publications_are_evaluated_once() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, "A=8");
        long g7 = f.publish(1, "A=8");
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.COMPARE);
        assertThat(f.watch(1, PROCESS).lastGeneration()).isEqualTo(g7);
        assertThat(f.decisions(1, PROCESS)).singleElement()
            .satisfies(d -> assertThat(d.dedupKey()).contains(":metric-gen:" + g7 + ":"));
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.NONE);
    }

    @Test
    void an_identical_re_apply_keeps_the_watch() {
        long g1 = f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, "A=18");
        f.evaluate(1, PROCESS);
        assertThat(f.apply(1, PROCESS, "stock < 15", null)).isFalse();
        assertThat(f.watch(1, PROCESS).baselineGeneration()).isEqualTo(g1);
    }

    @Test
    void a_changed_condition_rebaselines_silently() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        long g2 = f.publish(1, "A=8");
        assertThat(f.apply(1, PROCESS, "stock < 10", null)).isTrue();
        assertThat(f.decisions(1, PROCESS)).isEmpty();
        assertThat(f.watch(1, PROCESS).baselineGeneration()).isEqualTo(g2);
        assertThat(f.watch(1, PROCESS).baselineCause()).isEqualTo("the condition changed");
    }

    @Test
    void a_metric_re_apply_or_a_purge_is_a_gap() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, "A=7");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).hasSize(1);

        f.applyMetric(metric(STOCK));   // identical: a new version, nothing withdrawn
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.NONE);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.UNKNOWN);
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);
        assertThat(f.decisions(1, PROCESS)).as("the gap is no exit").hasSize(1);

        int version = f.version();
        Jdbc.transaction(adminDs, "MetricWatchEvaluatorIT.withdraw",
            c -> {
                refreshes.withdraw(c, 1, METRIC, version, "purge");
            });
        f.evaluate(1, PROCESS);
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).as("a purge is no exit either").hasSize(1);
    }

    @Test
    void a_metric_without_the_column_suspends() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, "A=7");
        f.evaluate(1, PROCESS);
        int decided = f.decisions(1, PROCESS).size();

        f.applyMetric(metric("qty: { sum: qty, unit: u }"));   // the metric's door is never refused for a Process
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.SUSPENDED);
        assertThat(f.watch(1, PROCESS).reason()).isEqualTo("spec.when: stock is not a column of watch2212");
        assertThat(f.decisions(1, PROCESS)).hasSize(decided);
        assertThat(f.scalar("SELECT count(*) FROM core.event_dead_letter WHERE target_key = 'process:"
            + PROCESS + "'")).isZero();

        f.applyMetric(metric(STOCK));
        f.build(1);
        assertThat(f.evaluate(1, PROCESS)).as("the fingerprint is equal: compared, not a new baseline").isEqualTo(Action.COMPARE);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);
        assertThat(f.decisions(1, PROCESS)).as("A stayed inside").hasSize(decided);
    }

    /**
     * #2512: the threshold was written in the unit its measure held when the Process was applied. The metric applied
     * again in another unit — its door never refused for a Process — suspends it with why, until the Process is
     * applied again; another name of the same unit moves nothing.
     */
    @Test
    void a_measure_in_another_unit_suspends_until_the_process_is_applied_again() {
        f.publish(1, "A=18");
        applyByTheDoor();   // the door records the units its thresholds were written against
        f.publish(1, "A=7");
        f.evaluate(1, PROCESS);
        int decided = f.decisions(1, PROCESS).size();

        f.applyMetric(metric("stock: { sum: stock, unit: pcs }"));   // u and pcs: one unit
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);

        f.applyMetric(metric("stock: { sum: stock, unit: kg }"));
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.SUSPENDED);
        assertThat(f.watch(1, PROCESS).reason()).isEqualTo("spec.on.metric: watch2212 changed the unit of a column the "
            + "Process compares: stock: written against u, now kg — apply the Process again with its thresholds in the "
            + "new unit");
        assertThat(f.decisions(1, PROCESS)).hasSize(decided);

        applyByTheDoor();   // the same thresholds, judged right in kg: watched again at once, from a new baseline
        assertThat(f.watch(1, PROCESS).state()).as("no publish needed").isEqualTo(Watch.State.OBSERVING);
        f.publish(1, "A=7");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).as("a baseline, never a comparison across the unit").hasSize(decided);
    }

    /**
     * A measure with no unit — a count — records none; a unit given to it later moves no number and is filled in, so a
     * move of it afterwards is judged, as an Entity's apply fills a column's (#2484).
     */
    @Test
    void a_unit_given_to_a_measure_is_filled_in_and_its_move_is_judged() {
        f.applyMetric(metric("stock: { count: rows }"));
        f.publish(1, "A=18");
        applyByTheDoor();

        f.applyMetric(metric("stock: { max: stock, unit: kg }"));
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).state()).as("a unit given").isEqualTo(Watch.State.OBSERVING);

        f.applyMetric(metric("stock: { max: stock, unit: g }"));
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.SUSPENDED);
        assertThat(f.watch(1, PROCESS).reason()).contains("stock: written against kg, now g");
    }

    /**
     * #2514 review: an apply locks the Process's row, then its watch; an evaluation locks the watch, then reads the
     * Process. The unit it fills in never waits on the Process's row, so the two never wait on each other: held by an
     * apply, the row is left as it is — the apply records the units itself — and a later evaluation fills it in.
     */
    @Test
    void filling_a_unit_in_never_waits_on_an_apply_holding_the_process() throws Exception {
        f.applyMetric(metric("stock: { count: rows }"));
        f.publish(1, "A=18");
        applyByTheDoor();
        f.applyMetric(metric("stock: { max: stock, unit: kg }"));
        f.build(1);
        UUID id = f.id(1, PROCESS);
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            Jdbc.queryOne(holder, "MetricWatchEvaluatorIT.applyHolds", "SELECT 1 FROM core.process_manifest "
                + "WHERE tenant_id = 1 AND name = ? FOR UPDATE", ps -> ps.setString(1, PROCESS), rs -> rs.getInt(1));
            CompletableFuture<Action> evaluation = CompletableFuture.supplyAsync(() -> evaluator.evaluate(1, id),
                TestThreads.OWN);
            assertThat(evaluation.get(15, TimeUnit.SECONDS)).as("never waits on the row an apply holds").isNotNull();
            ProcessWatchStore.lock(holder, 1, id);   // the apply's next lock: free, no cycle
            holder.rollback();
        }
        assertThat(recordedUnit()).as("left to the apply, or to a later evaluation").isNull();
        f.evaluate(1, PROCESS);
        assertThat(recordedUnit()).isEqualTo("kg");
    }

    private String recordedUnit() {
        return Jdbc.queryOne(adminDs, "MetricWatchEvaluatorIT.recordedUnit", "SELECT read_units ->> 'stock' FROM "
            + "core.process_manifest WHERE tenant_id = 1 AND name = ?", ps -> ps.setString(1, PROCESS),
            rs -> rs.getString(1)).orElse(null);
    }

    /** A Process applied before this version recorded nothing of its metric's units ({@code {}}): not judged. */
    @Test
    void a_process_that_recorded_no_unit_is_not_judged() {
        f.publish(1, "A=18");
        applyByTheDoor();
        f.sql("UPDATE core.process_manifest SET read_units = '{}'::jsonb WHERE name = '" + PROCESS + "'");

        f.applyMetric(metric("stock: { sum: stock, unit: kg }"));
        f.build(1);
        f.evaluate(1, PROCESS);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);
    }

    private void applyByTheDoor() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(MetricWatchFixture.process(PROCESS, "stock < 15")).post("/api/processes/apply").then().statusCode(200);
    }

    @Test
    void an_empty_generation() {
        f.publish(1);
        f.apply(1, PROCESS, "stock < 15", null);
        assertThat(f.rows(1, PROCESS)).as("an empty baseline").isEmpty();
        f.publish(1, "A=8");
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).as("a new group straight inside enters").hasSize(1);
        f.publish(1);
        f.evaluate(1, PROCESS);
        assertThat(f.rows(1, PROCESS)).as("absent is outside").isEmpty();
        assertThat(f.decisions(1, PROCESS)).hasSize(1);
    }

    @Test
    void a_large_generation_is_written_in_chunks() {
        List<String> high = new ArrayList<>();
        List<String> low = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            high.add("G" + i + "=18");
            low.add("G" + i + "=8");
        }
        f.publish(1, high.toArray(String[]::new));
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, low.toArray(String[]::new));
        f.evaluate(1, PROCESS, 7);   // 50 changes, written 7 at a time
        assertThat(f.decisions(1, PROCESS)).hasSize(50);
        assertThat(f.rows(1, PROCESS)).hasSize(50).allSatisfy((d, r) -> assertThat(r.state()).isEqualTo(Row.State.INSIDE));
    }

    /** One statement, one snapshot: a publish that deletes the generation mid-read takes none of its points away. */
    @Test
    void a_publish_during_a_compare_is_not_seen() {
        List<String> groups = new ArrayList<>();
        int n = PublishedPoints.FETCH + 200;
        for (int i = 0; i < n; i++) groups.add("G" + i + "=8");
        long g = f.publish(1, groups.toArray(String[]::new));
        int version = f.version();
        int read = Jdbc.transaction(adminDs, "MetricWatchEvaluatorIT.snapshot", c -> {
            try (PublishedPoints points = PublishedPoints.open(c, 1, METRIC, version)) {
                assertThat(points.generation().id()).isEqualTo(g);
                points.next();
                f.publish(1, "A=1");   // promoted on another connection: g and its points are deleted
                assertThat(f.scalar("SELECT count(*) FROM core.metric_point WHERE generation_id = " + g))
                    .isZero();
                int count = 1;
                while (points.hasNext()) {
                    points.next();
                    count++;
                }
                return count;
            }
        });
        assertThat(read).isEqualTo(n);
    }

    @Test
    void another_tenant_never_reads_this_one() {
        f.publish(1, "A=18");
        long g1 = f.publish(2, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.apply(2, PROCESS, "stock < 15", null);
        f.publish(1, "A=8");
        long g2 = f.publish(2, "A=9");
        f.evaluate(2, PROCESS);
        assertThat(f.decisions(2, PROCESS)).singleElement()
            .satisfies(d -> {
                assertThat(d.dedupKey()).contains(":metric-gen:" + g2 + ":");
                f.assertEvidence(d, g2, g1, "9", "6");   // its own generation and value, never tenant 1's
            });
        assertThat(f.decisions(1, PROCESS)).as("tenant 1 not evaluated yet").isEmpty();
    }

    /**
     * The Process is read once its watch is locked: a disable (or a re-apply) committed while the evaluation waited for
     * the lock is what it evaluates by, never the manifest of before the wait (code review).
     */
    @Test
    void a_disable_while_the_watch_is_held_is_seen() throws Exception {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, "A=8");
        UUID id = f.id(1, PROCESS);
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            ProcessWatchStore.lock(holder, 1, id);   // as a door holds it
            CompletableFuture<Action> evaluation = CompletableFuture.supplyAsync(() -> evaluator.evaluate(1, id),
                TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, holder);
            store.setEnabled(1, PROCESS, false);
            holder.commit();
            assertThat(evaluation.get(30, TimeUnit.SECONDS)).isEqualTo(Action.NONE);
        }
        assertThat(f.decisions(1, PROCESS)).as("disabled before it was evaluated").isEmpty();
    }

    @Test
    void an_unreadable_manifest_throws() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        Watch before = f.watch(1, PROCESS);
        UUID id = f.watching(1, PROCESS).id();
        f.sql("UPDATE core.process_manifest SET yaml_text = 'kind: [' WHERE id = '" + id + "'");
        assertThatThrownBy(() -> evaluator.evaluate(1, id)).isInstanceOf(RuntimeException.class);
        Watch after = Jdbc.transaction(adminDs, "MetricWatchEvaluatorIT.after", c -> {
            return ProcessWatchStore.lock(c, 1, id).orElseThrow();
        });
        assertThat(after).isEqualTo(before);
    }

    /** #2761 review: a decision shows the metric's values: the metric does not change scope under it. */
    @Test
    void a_metric_moved_while_a_decision_is_written_waits_for_it() throws Exception {
        f.publish(1, "A=18", "B=8");
        f.apply(1, PROCESS, "stock < 15", null);
        f.publish(1, "A=8", "B=8");

        assertThat(ScopeMove.waits(adminDs, "SELECT 1 FROM core.process_watch w JOIN core.process_manifest p "
                + "ON p.id = w.process_id WHERE p.name = '" + PROCESS + "' FOR UPDATE OF w", () -> f.evaluate(1, PROCESS),
                c -> Jdbc.update(c, "move", "UPDATE core.metric_manifest SET scope = 'elsewhere' WHERE name = '" + METRIC + "'",
                    _ -> {}))).isTrue();

        assertThat(f.decisions(1, PROCESS)).as("decided before the move").hasSize(1);
    }

    /**
     * #2761 review: the Process is applied on another metric while its evaluation waits for the watch. The first metric
     * was the one held: evaluated all the same, the second could still change scope before the commit.
     */
    @Test
    void a_process_applied_on_another_metric_meanwhile_is_evaluated_with_that_one_held() throws Exception {
        f.applyMetric(MetricWatchFixture.metric(MetricWatchFixture.STOCK).replace("name: " + METRIC, "name: " + OTHER_METRIC));
        f.publish(1, "A=18", "B=8");
        f.build(1, OTHER_METRIC);
        f.apply(1, PROCESS, "stock < 15", null);
        UUID id = f.watching(1, PROCESS).id();
        String onOther = MetricWatchFixture.process(PROCESS, "stock < 15").replace("metric: " + METRIC, "metric: " + OTHER_METRIC);

        try (Connection door = adminDs.getConnection(); Connection writes = adminDs.getConnection()) {
            door.setAutoCommit(false);
            writes.setAutoCommit(false);
            ProcessWatchStore.lock(door, 1, id);
            try (Statement st = writes.createStatement()) {
                st.execute("LOCK TABLE core.process_watch_subject IN SHARE MODE");   // stops the evaluation at its first write
            }
            CompletableFuture<Action> evaluation = CompletableFuture.supplyAsync(() -> evaluator.evaluate(1, id),
                TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, door);   // the first metric held, the watch awaited
            store.upsert(1, new ProcessManifestParser().parse(onOther), onOther, null);
            door.commit();
            LockWaits.awaitBlockedBy(adminDs, writes);   // on the second metric now, before its commit

            assertThatThrownBy(() -> Jdbc.transaction(adminDs, "move", (Jdbc.TxBody) c -> {
                Jdbc.query(c, "timeout", "SELECT set_config('lock_timeout', '500ms', true)", _ -> {}, rs -> 1);
                Jdbc.update(c, "move", "UPDATE core.metric_manifest SET scope = 'elsewhere' WHERE name = '" + OTHER_METRIC + "'",
                    _ -> {});
            })).as("the metric evaluated is the one held").satisfies(e ->
                assertThat(Jdbc.sqlStateOf(e)).isEqualTo("55P03"));

            writes.commit();
            assertThat(evaluation.get(30, TimeUnit.SECONDS)).isEqualTo(Action.BASELINE);
        }
    }

    /**
     * #2711: a metric compiled by an earlier hub keeps its figures until it is applied again. Its watch goes on comparing
     * until then; the generation the new rules move is a silent baseline, never decisions on a change of hours.
     */
    @Test
    void a_metric_compiled_by_other_rules_is_a_new_baseline_when_it_is_applied_again_and_not_before() {
        f.applyEntity("{ code: code, stock: stock, qty: qty, at: at }", "Europe/Paris");
        String yaml = MetricWatchFixture.metric(MetricWatchFixture.STOCK).replace("  materialize: true",
            "  where: [\"at>=2026-08-01\"]\n  materialize: true");
        f.applyMetric(yaml);
        asCompiledByAnEarlierHub();
        f.publish(1, "A=18", "B=18");
        f.sql("UPDATE connector." + MetricWatchFixture.TABLE + " SET at = '2026-08-15T12:00:00Z'");
        f.build(1);
        f.apply(1, PROCESS, "stock < 15", null);

        f.sql("UPDATE connector." + MetricWatchFixture.TABLE + " SET stock = 8 WHERE code = 'A'");
        f.build(1);
        assertThat(f.evaluate(1, PROCESS)).as("the upgrade alone starts nothing again").isEqualTo(Action.COMPARE);
        assertThat(f.decisions(1, PROCESS)).hasSize(1);

        // at 00:30 in Paris on 1 August: the row the new rules bring in takes B under the bound
        f.sql("INSERT INTO connector." + MetricWatchFixture.TABLE + " (tenant_id, code, stock, at) VALUES (1, 'B', -10, "
            + "'2026-07-31T22:30:00Z')");
        f.applyMetric(yaml);
        f.build(1);
        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.BASELINE);
        assertThat(f.decisions(1, PROCESS)).as("no decision on the change of hours").hasSize(1);
        assertThat(f.watch(1, PROCESS).baselineCause()).contains("stock");
    }

    /** The filter's midnight moves with the zone: the figures of before and after do not compare. */
    @Test
    void an_entity_moved_to_another_zone_is_a_new_baseline_for_a_dated_filter() {
        String map = "{ code: code, stock: stock, qty: qty, at: at }";
        f.applyEntity(map, "Europe/Paris");
        f.applyMetric(MetricWatchFixture.metric(MetricWatchFixture.STOCK).replace("  materialize: true",
            "  where: [\"at>=2026-08-01\"]\n  materialize: true"));
        f.publish(1, "A=18", "A=-10");
        f.sql("UPDATE connector." + MetricWatchFixture.TABLE + " SET at = CASE WHEN stock > 0 THEN "
            + "'2026-08-15T12:00:00Z'::timestamptz ELSE '2026-07-31T23:00:00Z' END");
        f.applyEntity(map, "America/New_York");
        f.build(1);
        f.apply(1, PROCESS, "stock < 15", null);

        f.applyEntity(map, "Europe/Paris");   // the row of 01:00 in Paris on 1 August comes in: 8
        f.build(1);

        assertThat(f.evaluate(1, PROCESS)).isEqualTo(Action.BASELINE);
        assertThat(f.decisions(1, PROCESS)).isEmpty();
    }

    /** The definition as a hub before the rules wrote it. */
    private void asCompiledByAnEarlierHub() {
        f.sql("UPDATE core.metric_definition SET citation = citation - 'rules' WHERE name = '" + METRIC + "'");
    }
}
