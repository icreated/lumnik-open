package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventDeadLetters.Replay;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import java.util.stream.Stream;

import static io.lumnik.hub.process.MetricWatchFixture.METRIC;
import static io.lumnik.hub.process.MetricWatchFixture.PROCESS;
import static io.lumnik.hub.process.MetricWatchFixture.STOCK;
import static io.lumnik.hub.process.MetricWatchFixture.metric;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/**
 * #2212, spec §8, §9, §13: the consumer of {@code metric.published}, its per-Process dead letters and replay, and the
 * sweep of the recheck obligations — those a door leaves, and those a metric change that publishes nothing writes.
 * The ticks are off in {@code %test}: each test drives the consumer and the sweep itself.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricProcessConsumerIT {

    private static final String BROKEN = PROCESS + "-b";

    @Inject MetricViewCompiler compiler;
    @Inject ProcessManifestStore store;
    @Inject MetricProcessConsumer consumer;
    @InjectSpy MetricWatchEvaluator evaluator;
    @Inject OutboxSweeper sweeper;
    @Inject EventDeadLetters deadLetters;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Inject MetricWatchFixture f;

    @BeforeEach
    void setUp() throws Exception {
        f.setUp();
        // this consumer reads from here on: what other tests left in the outbox is not its business
        f.sql("INSERT INTO core.event_consumer (consumer_name, last_xact_id, last_event_id, updated_at) "
            + "SELECT '" + MetricProcessConsumer.CONSUMER_NAME + "', xact_id, id, now() FROM core.event_outbox "
            + "ORDER BY xact_id DESC, id DESC LIMIT 1 ON CONFLICT (consumer_name) DO UPDATE SET "
            + "last_xact_id = EXCLUDED.last_xact_id, last_event_id = EXCLUDED.last_event_id");
    }

    @AfterEach
    void clean() {
        f.clean();
    }

    /**
     * Sweeps until the cursor has passed the last outbox event: an event is read only once every older transaction has
     * ended, and another test's may still be open, so one sweep could leave the last publication for the next.
     */
    private void drain() {
        long last = f.scalar("SELECT max(id) FROM core.event_outbox");
        await().atMost(30, SECONDS).until(() -> {
            TenantContext.runAsSystem(() -> sweeper.drain(MetricProcessConsumer.CONSUMER_NAME, 100,
                consumer::batchProcessor));
            return f.scalar("SELECT last_event_id FROM core.event_consumer WHERE consumer_name = '"
                + MetricProcessConsumer.CONSUMER_NAME + "'") >= last;
        });
    }

    /** The cursor set back just before the tenant's last {@code metric.published}: it is swept again. */
    private void rewind() {
        f.sql("UPDATE core.event_consumer SET (last_xact_id, last_event_id) = (SELECT xact_id, id - 1 FROM "
            + "core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:" + METRIC
            + "' AND tenant_id = 1 ORDER BY id DESC LIMIT 1) WHERE consumer_name = '"
            + MetricProcessConsumer.CONSUMER_NAME + "'");
    }

    /** The tenant's last {@code metric.published}. */
    private long lastPublished() {
        return f.scalar("SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:"
            + METRIC + "' AND tenant_id = 1");
    }

    /** The letters {@code target} has for the last publication (a Process that fails on every event has one each). */
    private long letters(String target) {
        return f.scalar("SELECT count(*) FROM core.event_dead_letter WHERE consumer_name = '"
            + MetricProcessConsumer.CONSUMER_NAME + "' AND target_key = '" + target + "' AND event_id = "
            + lastPublished());
    }

    private long anyLetter() {
        return f.scalar("SELECT count(*) FROM core.event_dead_letter WHERE target_key LIKE 'process:" + PROCESS + "%'");
    }

    private void breakManifest(String name) {
        f.sql("UPDATE core.process_manifest SET yaml_text = 'kind: [' WHERE tenant_id = 1 AND name = '" + name + "'");
    }

    /** Whether the watch's recheck obligation is open, and how far ahead it is due, in seconds. */
    private Long dueIn(String name) {
        UUID id = f.id(1, name);
        return Jdbc.queryOne(adminDs, "MetricProcessConsumerIT.due", "SELECT CAST(extract(epoch FROM recheck_due_at - "
            + "now()) AS bigint) FROM core.process_watch WHERE tenant_id = 1 AND process_id = ?",
            ps -> ps.setObject(1, id), rs -> rs.getObject(1, Long.class)).orElse(null);
    }

    /** The door's baseline, then its recheck answered, as the door does after its commit. */
    private void applied(String name) {
        f.apply(1, name, "stock < 15", null);
        f.evaluate(1, name);
    }

    @Test
    void a_publication_reaches_its_processes() {
        f.publish(1, "A=18");
        applied(PROCESS);
        f.publish(1, "A=8");
        drain();
        assertThat(f.decisions(1, PROCESS)).hasSize(1);
    }

    @Test
    void a_duplicate_event_does_nothing() {
        f.publish(1, "A=18");
        applied(PROCESS);
        f.publish(1, "A=8");
        drain();
        rewind();
        drain();
        assertThat(f.decisions(1, PROCESS)).hasSize(1);
    }

    @Test
    void a_broken_process_is_its_own_dead_letter() {
        f.publish(1, "A=18");
        applied(PROCESS);
        applied(BROKEN);
        breakManifest(BROKEN);
        f.publish(1, "A=8");
        drain();
        assertThat(letters("process:" + BROKEN)).isEqualTo(1);
        assertThat(letters("process:" + PROCESS)).isZero();
        assertThat(f.decisions(1, PROCESS)).as("the other Process goes on").hasSize(1);
    }

    @Test
    void a_replay_redoes_one_process() throws Exception {
        f.publish(1, "A=18");
        applied(PROCESS);
        applied(BROKEN);
        breakManifest(BROKEN);
        f.publish(1, "A=8");
        drain();
        f.declare(1, BROKEN, "stock < 15");   // fixed
        long letter = f.scalar("SELECT id FROM core.event_dead_letter WHERE consumer_name = '"
            + MetricProcessConsumer.CONSUMER_NAME + "' AND target_key = 'process:" + BROKEN + "' AND event_id = "
            + lastPublished());
        Replay first = TenantContext.callAs(1L, () -> deadLetters.replay(letter));
        assertThat(first.status()).isEqualTo(EventDeadLetters.Status.DONE);
        assertThat(f.decisions(1, BROKEN)).hasSize(1);
        assertThat(f.decisions(1, PROCESS)).as("the other Process is not redone").hasSize(1);
        Replay again = TenantContext.callAs(1L, () -> deadLetters.replay(letter));
        assertThat(again.status()).isEqualTo(EventDeadLetters.Status.ALREADY_REPLAYED);
        assertThat(f.decisions(1, BROKEN)).hasSize(1);
    }

    @Test
    void the_sweep_takes_an_open_obligation() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        assertThat(dueIn(PROCESS)).as("the door's obligation").isNotNull();
        consumer.sweep(Duration.ofSeconds(30));
        assertThat(dueIn(PROCESS)).as("left for the door's own recheck").isNotNull();
        consumer.sweep(Duration.ZERO);
        assertThat(dueIn(PROCESS)).isNull();
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);
    }

    /** #2869: the pause comes between two obligations of one pass: the second waits for the tenant's return. */
    @Test
    void a_pause_between_two_obligations_leaves_the_second() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.apply(1, BROKEN, "stock < 15", null);
        doAnswer(first -> {
            Object done = first.callRealMethod();
            TenantPause.pause(adminDs, 1);
            return done;
        }).when(evaluator).evaluate(eq(1L), any());
        try {
            consumer.sweep(Duration.ZERO);
            assertThat(Stream.of(PROCESS, BROKEN).filter(p -> dueIn(p) != null)).hasSize(1);

            TenantPause.resume(adminDs, 1);
            consumer.sweep(Duration.ZERO);
            assertThat(Stream.of(PROCESS, BROKEN).filter(p -> dueIn(p) != null)).isEmpty();
        } finally {
            TenantPause.forget(adminDs, 1);
        }
    }

    @Test
    void the_sweep_leaves_a_disabled_process() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        store.setEnabled(1, PROCESS, false);
        Watch before = f.watch(1, PROCESS);
        consumer.sweep(Duration.ZERO);
        assertThat(dueIn(PROCESS)).isNotNull();
        assertThat(f.watch(1, PROCESS)).isEqualTo(before);
    }

    /** A watch whose Process no longer watches a metric is no obligation of this sweep (code review). */
    @Test
    void the_sweep_leaves_a_process_that_watches_no_metric() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        Watch before = f.watch(1, PROCESS);
        String onTable = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: low-stock }
            spec:
              scope: supply
              on: { event: data.row.changed, table: connector.t_watch2212 }
              when: [ code=A ]
              emit: { type: decision.low-stock, message: "x" }
            """;
        store.upsert(1, new ProcessManifestParser().parse(onTable), onTable, null);   // the store, not the door
        consumer.sweep(Duration.ZERO);
        assertThat(f.watch(1, PROCESS)).as("never suspended as 'no metric named null'").isEqualTo(before);
    }

    @Test
    void a_failing_recheck_waits() {
        f.publish(1, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        breakManifest(PROCESS);
        consumer.sweep(Duration.ZERO);
        assertThat(dueIn(PROCESS)).isGreaterThan(4 * 60L);
    }

    // ── a metric change that publishes nothing (Codex review) ─────────────────────────────────────

    private void observing() {
        f.publish(1, "A=18");
        applied(PROCESS);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.OBSERVING);
    }

    private void suspendedWith(String reason) {
        consumer.sweep(Duration.ZERO);
        Watch w = f.watch(1, PROCESS);
        assertThat(w.state()).isEqualTo(Watch.State.SUSPENDED);
        assertThat(w.reason()).isEqualTo(reason);
        assertThat(anyLetter()).as("a suspension is no failure").isZero();
    }

    @Test
    void a_deleted_metric_suspends() {
        observing();
        compiler.delete(DeploymentTenancy.HUBADMIN_TENANT, METRIC, null);
        suspendedWith("spec.on.metric: no metric named watch2212");
    }

    @Test
    void a_metric_made_live_suspends() {
        observing();
        f.applyMetric(metric(STOCK).replace("  materialize: true\n", ""));
        suspendedWith("spec.on.metric: watch2212 is not materialised; a Process watches what a metric publishes "
            + "(materialize: true)");
    }

    @Test
    void an_entity_apply_that_invalidates_suspends() {
        observing();
        f.applyEntity("{ code: code, qty: qty }");
        suspendedWith("spec.on.metric: watch2212 is invalid; a Process watches a valid metric");
    }

    @Test
    void restored_it_resumes() {
        observing();
        compiler.delete(DeploymentTenancy.HUBADMIN_TENANT, METRIC, null);
        consumer.sweep(Duration.ZERO);
        f.applyMetric(metric(STOCK));
        f.publish(1, "A=18");
        drain();
        Watch back = f.watch(1, PROCESS);
        assertThat(back.state()).isEqualTo(Watch.State.OBSERVING);
        assertThat(back.baselineCause()).as("compared: the fingerprint is equal").isNull();

        f.applyMetric(metric(STOCK).replace("  materialize: true\n", ""));
        consumer.sweep(Duration.ZERO);
        assertThat(f.watch(1, PROCESS).state()).isEqualTo(Watch.State.SUSPENDED);
        f.applyMetric(metric(STOCK).replace("  materialize: true\n", "  materialize: true\n  where: [code=A]\n"));
        f.publish(1, "A=18");
        drain();
        Watch rebased = f.watch(1, PROCESS);
        assertThat(rebased.state()).isEqualTo(Watch.State.OBSERVING);
        assertThat(rebased.baselineCause()).isEqualTo("the definition of stock changed");
        assertThat(f.decisions(1, PROCESS)).isEmpty();
    }

    @Test
    void a_row_event_is_not_this_consumers() {
        f.sql("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
            + "created_at) VALUES (1, 'data.row.changed', 'it-2212', 'connector." + MetricWatchFixture.TABLE
            + "', 'h1', '{}'::jsonb, now(), now())");
        drain();
        assertThat(f.scalar("SELECT count(*) FROM core.event_dead_letter WHERE consumer_name = '"
            + MetricProcessConsumer.CONSUMER_NAME + "' AND tenant_id = 1")).isZero();
        f.sql("DELETE FROM core.event_outbox WHERE source = 'it-2212'");
    }
}
