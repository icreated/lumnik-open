package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.MetricExportFixture;
import io.lumnik.hub.export.MetricSnapshotReader;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2243 (spec 2026-12-01 §6 Reserving, §10): {@code export-metrics} reserves, for each publication of a metric, one
 * delivery of its newest result per Export subscribed to it, unless one already waits; the drainer of #2242 takes it.
 * The consumer's tick and the drainer's wake are off in {@code %test}: each test consumes and drains by itself.
 */
@QuarkusTest
class ExportMetricConsumerIT extends ExportMetricITSupport {

    static final String COLUMNS = "article, warehouse, stock";
    static final String HEADER = "\"article\",\"warehouse\",\"stock\"\r\n";
    static final String B = EXPORT + "-b";

    @Inject MetricSnapshotReader reader;
    @Inject ExportRunner runner;

    @BeforeEach
    void subscribe() {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        apply(exportOn(path("coverage-${generation}.csv"), COLUMNS, "article")).statusCode(200);
    }

    @AfterEach
    void seams() {
        ClientProxy.unwrap(reader).beforeRead(c -> {});
        ClientProxy.unwrap(runner).beforeCommit(() -> {});
        ClientProxy.unwrap(consumer).beforeReserve(s -> {});
        ClientProxy.unwrap(drainer).beforeClose(() -> {});
    }

    String file(long generation) {
        return path("coverage-" + generation + ".csv");
    }

    long publishAndConsume() {
        long g = fixture.publish(TENANT);
        consumePast(lastPublication());
        return g;
    }

    /** Every run of the Export, oldest first. */
    List<ExportRunView> oldestFirst() {
        return runs().stream().sorted(Comparator.comparing(ExportRunView::startedAt)).toList();
    }

    @Test
    void aPublicationDeliversTheNewestResult() throws Exception {
        long g = publishAndConsume();
        drainAll();
        List<ExportRunView> runs = runs();
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(runs.get(0).trigger()).isEqualTo(ExportTrigger.METRIC);
        assertThat(runs.get(0).generation()).isEqualTo(g);
        assertThat(remote(file(g))).isEqualTo(HEADER + "\"A-1\",\"LYON\",\"10\"\r\n");
    }

    @Test
    void aPublicationAtOrBeforeTheApplyReservesNothing() {
        fixture.publish(TENANT);
        long event = lastPublication();
        // the Export re-applied with another column order: a new subscription position, after the publication
        applyExport(path("coverage-${generation}.csv")).statusCode(200);
        apply(exportOn(path("coverage-${generation}.csv"), COLUMNS, "article")).statusCode(200);
        consumePast(event);
        assertThat(obligations(EXPORT)).isEmpty();
    }

    @Test
    void aMetricExportWithoutOnReservesNothing() throws Exception {
        applyExport(path("coverage-${generation}.csv")).statusCode(200);
        long g = publishAndConsume();
        assertThat(obligations(EXPORT)).isEmpty();
        given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/runs").then()
            .statusCode(202);
        drainAll();
        assertThat(runs()).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(r.generation()).isEqualTo(g);
        });
    }

    @Test
    void twoPublicationsWhilePausedAreOneDeliveryThatReadsTheNewest() throws Exception {
        hold(QueueReaction.PAUSE);
        long g1 = fixture.publish(TENANT);
        fixture.rows(TENANT, "('2', 'SUP-A', 'A-1', 'LYON', 5)");
        long g2 = publishAndConsume();
        assertThat(obligations(EXPORT)).singleElement().satisfies(o -> assertThat(o).startsWith("Pending "));
        given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/resume").then()
            .statusCode(202);
        drainAll();
        assertThat(runs()).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(r.generation()).isEqualTo(g2);
        });
        assertThat(remote(file(g1))).as("the older result never leaves").isNull();
        assertThat(remote(file(g2))).isEqualTo(HEADER + "\"A-1\",\"LYON\",\"15\"\r\n");
    }

    @Test
    void aPublicationBetweenTheClaimAndTheReadIsTheFileRead() throws Exception {
        publishAndConsume();
        long[] g2 = new long[1];
        ClientProxy.unwrap(reader).beforeRead(c -> {
            if (g2[0] != 0) return;
            fixture.rows(TENANT, "('2', 'SUP-A', 'A-1', 'LYON', 5)");
            g2[0] = fixture.publish(TENANT);
        });
        drainAll();
        ExportRunView run = runs().get(0);
        assertThat(run.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(run.generation()).isEqualTo(g2[0]);
        assertThat(run.location()).isEqualTo(file(g2[0]));
        assertThat(remote(file(g2[0]))).as("its name and its rows are one result")
            .isEqualTo(HEADER + "\"A-1\",\"LYON\",\"15\"\r\n");
    }

    @Test
    void aPublicationDuringTheTransferLeavesNext() throws Exception {
        long g4 = publishAndConsume();
        CountDownLatch atCommit = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ClientProxy.unwrap(runner).beforeCommit(() -> {
            atCommit.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        List<CompletableFuture<?>> first = drainer.drain();
        try {
            assertThat(atCommit.await(30, TimeUnit.SECONDS)).as("G4's file is written, not yet committed").isTrue();
            UUID g4Run = runs().get(0).id();
            assertThat(view(g4Run).status()).isEqualTo(ExportRunStatus.RUNNING);

            fixture.rows(TENANT, "('2', 'SUP-A', 'A-1', 'LYON', 5)");
            long g5 = fixture.publish(TENANT);
            long g5Event = lastPublication();
            consumePast(g5Event);   // consumed while G4 runs
            assertThat(obligations(EXPORT)).as("G4's taken, G5's waiting")
                .containsExactlyInAnyOrder("Taken " + eventOf(g4) + " " + g4Run, "Pending " + g5Event + " -");

            ClientProxy.unwrap(runner).beforeCommit(() -> {});
            release.countDown();
            CompletableFuture.allOf(first.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
            drainAll();

            List<ExportRunView> runs = oldestFirst();
            assertThat(runs).hasSize(2);
            assertThat(runs.get(0).generation()).isEqualTo(g4);
            assertThat(runs.get(0).status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(runs.get(1).generation()).isEqualTo(g5);
            assertThat(runs.get(1).status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(runs.get(1).startedAt()).isAfterOrEqualTo(runs.get(0).endedAt());
            assertThat(remote(file(g4))).isEqualTo(HEADER + "\"A-1\",\"LYON\",\"10\"\r\n");
            assertThat(remote(file(g5))).isEqualTo(HEADER + "\"A-1\",\"LYON\",\"15\"\r\n");
        } finally {
            release.countDown();
        }
    }

    /** The {@code metric.published} event of generation {@code g}. */
    long eventOf(long g) {
        return Jdbc.queryOne(adminDs, "eventOf", "SELECT id FROM core.event_outbox WHERE event_type = 'metric.published' "
            + "AND tenant_id = ? AND (payload->>'generation')::bigint = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setLong(2, g);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    @Test
    void aLaggingConsumerOnAnAlreadyHandledResultRunsNothing() throws Exception {
        long g = fixture.publish(TENANT);
        given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/runs").then()
            .statusCode(202);
        drainAll();
        UUID byHand = runs().get(0).id();
        consumePast(lastPublication());   // the publication's event arrives after the hand run delivered it
        drainAll();
        assertThat(runs()).singleElement().satisfies(r -> assertThat(r.generation()).isEqualTo(g));
        assertThat(obligations(EXPORT)).contains("Closed " + eventOf(g) + " " + byHand);
    }

    @Test
    void theScopeIsRecheckedWhenADeliveryIsReserved() {
        fixture.applyMetricInScope("sales", "stock: { sum: qty, unit: u }");
        publishAndConsume();
        assertThat(runs()).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo(ExportRunStatus.FAILED);
            assertThat(r.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
            assertThat(r.failureReason())
                .isEqualTo("spec.scope 'purchasing' is not the scope of metric 'exp2242_coverage'");
        });
        assertThat(obligations(EXPORT)).noneMatch(o -> o.startsWith("Pending"));
    }

    @Test
    void theScopeIsRecheckedWhenADeliveryIsTaken() throws Exception {
        long g = publishAndConsume();
        assertThat(obligations(EXPORT)).singleElement().satisfies(o -> assertThat(o).startsWith("Pending "));
        fixture.applyMetricInScope("sales", "stock: { sum: qty, unit: u }");
        drainAll();
        assertThat(runs()).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo(ExportRunStatus.FAILED);
            assertThat(r.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
            assertThat(r.failureReason()).contains("scope");
        });
        assertThat(remote(file(g))).isNull();
    }

    /** #2394: a consumer that read the subscribers before an Export's removal reserves nothing for it after. */
    @Test
    void anExportRemovedAfterTheSubscribersWereReadGetsNothing() {
        ClientProxy.unwrap(consumer).beforeReserve(s ->
            given().headers(TestIdentity.tenantAndUser(TENANT)).delete("/api/exports/{name}", s.name()));
        try {
            fixture.publish(TENANT);
            consumePast(lastPublication());
        } finally {
            ClientProxy.unwrap(consumer).beforeReserve(s -> {});
        }

        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/{name}", EXPORT).then().statusCode(404);
        assertThat(obligations(EXPORT)).as("nothing reserved").isEmpty();
        assertThat(Jdbc.queryOne(adminDs, "runs", "SELECT count(*) FROM connector.export_run WHERE tenant_id = ? "
            + "AND export_name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getLong(1)).orElseThrow()).as("nor any run").isZero();
    }

    @Test
    void oneExportFailingIsADeadLetterAndTheOthersGoOn() {
        apply(exportOn(path("b-coverage-${generation}.csv"), COLUMNS, "article").replace("name: " + EXPORT,
            "name: " + B)).statusCode(200);
        ClientProxy.unwrap(consumer).beforeReserve(s -> {
            if (s.name().equals(EXPORT)) throw new IllegalStateException("boom");
        });
        fixture.publish(TENANT);
        long event = lastPublication();
        consumePast(event);

        assertThat(letters(event)).containsExactly("export:" + EXPORT);
        assertThat(obligations(EXPORT)).isEmpty();
        List<String> b = obligations(B);
        assertThat(b).containsExactly("Pending " + event + " -");
        UUID bId = obligationId(B);

        ClientProxy.unwrap(consumer).beforeReserve(s -> {});
        consumer.replay(event(event), ExportMetricConsumer.TARGET_PREFIX + EXPORT);
        assertThat(obligations(EXPORT)).containsExactly("Pending " + event + " -");
        assertThat(obligations(B)).containsExactly("Pending " + event + " -");
        assertThat(obligationId(B)).as("the same delivery, not a second").isEqualTo(bId);
    }

    @Test
    void aReplayReservesNoSecondDelivery() throws Exception {
        fixture.publish(TENANT);
        long event = lastPublication();
        consumePast(event);
        UUID id = obligationId(EXPORT);
        consumer.replay(event(event), ExportMetricConsumer.TARGET_PREFIX + EXPORT);
        assertThat(obligations(EXPORT)).singleElement().satisfies(o -> assertThat(o).startsWith("Pending "));
        assertThat(obligationId(EXPORT)).isEqualTo(id);

        drainAll();
        consumer.replay(event(event), ExportMetricConsumer.TARGET_PREFIX + EXPORT);
        assertThat(obligations(EXPORT)).as("one delivery per event, even once it was taken")
            .singleElement().satisfies(o -> assertThat(o).startsWith("Taken "));
    }

    List<String> letters(long event) {
        return Jdbc.query(adminDs, "letters", "SELECT target_key FROM core.event_dead_letter WHERE consumer_name = ? "
            + "AND event_id = ? ORDER BY target_key", ps -> {
                ps.setString(1, ExportMetricConsumer.CONSUMER_NAME);
                ps.setLong(2, event);
            }, rs -> rs.getString(1));
    }

    UUID obligationId(String export) {
        return Jdbc.queryOne(adminDs, "obligationId", "SELECT id FROM connector.export_obligation WHERE tenant_id = ? "
            + "AND export_name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, export);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    // ── final review (#2243) ─────────────────────────────────────────────────────────────────────────────────────

    /** I1: a delivery a publication reserved is the subscription's; once the Export no longer subscribes, it ends. */
    @Test
    void aPublicationsDeliveryEndsWhenTheSubscriptionIsRemoved() throws Exception {
        long g = publishAndConsume();
        assertThat(obligations(EXPORT)).singleElement().satisfies(o -> assertThat(o).startsWith("Pending "));
        applyExport(path("coverage-${generation}.csv")).statusCode(200);   // sent by hand only from now on
        drainAll();
        assertThat(runs()).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo(ExportRunStatus.FAILED);
            assertThat(r.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
            assertThat(r.failureReason()).isEqualTo(ExportEntryDrainer.SUBSCRIPTION_CHANGED);
        });
        assertThat(remote(file(g))).isNull();
    }

    /**
     * M1: a result published while the drainer closes a delivery whose result was already handled. Its event met the
     * delivery still waiting and added nothing (at most one waits); the delivery must then stay to carry it.
     */
    @Test
    void aResultPublishedWhileADeliveryClosesIsNotLost() throws Exception {
        fixture.publish(TENANT);
        given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/runs").then()
            .statusCode(202);
        drainAll();   // the current result is handled at this address
        UUID late = reserve(null, 0).orElseThrow();   // a delivery whose result, when taken, is already handled
        long[] g2 = new long[1];
        ClientProxy.unwrap(drainer).beforeClose(() -> {
            if (g2[0] != 0) return;
            fixture.rows(TENANT, "('2', 'SUP-A', 'A-1', 'LYON', 5)");
            g2[0] = fixture.publish(TENANT);
            // what export-metrics does with that publication now: one delivery already waits, so it adds nothing
            assertThat(Jdbc.transaction(adminDs, "consumer", (Jdbc.TxFunction<Optional<UUID>>) c ->
                ExportObligations.reservePublished(c, TENANT, EXPORT, ExportManifestStore.idOf(c, TENANT, EXPORT)
                    .orElseThrow(), MetricExportFixture.METRIC, MetricExportFixture.SCOPE, Long.MAX_VALUE,
                    Long.MAX_VALUE))).isEmpty();
        });
        drainAll();
        ClientProxy.unwrap(drainer).beforeClose(() -> {});
        drainAll();
        assertThat(runs()).anySatisfy(r -> {
            assertThat(r.generation()).isEqualTo(g2[0]);
            assertThat(r.status()).isEqualTo(ExportRunStatus.COMPLETED);
        });
        assertThat(delivery(late)).as("the delivery carried the newer result").startsWith("Taken ");
        assertThat(remote(file(g2[0]))).isEqualTo(HEADER + "\"A-1\",\"LYON\",\"15\"\r\n");
    }
}
