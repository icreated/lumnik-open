package io.lumnik.hub.export.run;

import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.export.run.ExportRunLedger.DeliveryEnd;
import io.lumnik.hub.scheduler.TenantScope;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * #2234: a destination failure holds its Export's queue — paused while the destination cannot be reached, with the
 * metric's backoff; suspended while it refuses the configuration — and a document's failure lets it go on (spec
 * 2026-11-30 §10, §14 14b, 14c). The head stays at its turn; the other Exports go on.
 */
@QuarkusTest
class ExportQueueIT extends ExportEntryITSupport {

    private static final String COPY = "carrier-parcels-copy";
    private static final String WRONG_KEY = "SHA256:PnqbSTfTnUIsj9hthQnLoFIT3BRkCbegRFVt/1XwEqg";

    /** An Export's held queue as stored, with the next attempt measured from its start and from now. */
    record HoldRow(String state, int failures, UUID runId, Long nextAfterSince, Long nextAfterNow) {}

    Optional<HoldRow> hold(String export) {
        return Jdbc.queryOne(adminDs, "hold", "SELECT state, failures, run_id, "
                + "extract(epoch FROM next_attempt_at - since)::bigint, extract(epoch FROM next_attempt_at - now())::bigint "
                + "FROM connector.export_queue_hold WHERE tenant_id = ? AND export_name = ?", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, export);
                },
            rs -> new HoldRow(rs.getString(1), rs.getInt(2), rs.getObject(3, UUID.class),
                rs.getObject(4, Long.class), rs.getObject(5, Long.class)));
    }

    /** The time passed: the paused queue's next attempt is due. */
    void due(String export) {
        Jdbc.update(adminDs, "due", "UPDATE connector.export_queue_hold SET next_attempt_at = now() - interval '1 second' "
            + "WHERE tenant_id = ? AND export_name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, export);
            });
    }

    record Delivery(String status, UUID runId) {}

    Delivery delivery(String key) {
        return Jdbc.queryOne(adminDs, "delivery", "SELECT status, run_id FROM connector.export_obligation "
                + "WHERE tenant_id = ? AND export_name = ? AND doc_key = ?", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, EXPORT);
                    ps.setString(3, key);
                }, rs -> new Delivery(rs.getString(1), rs.getObject(2, UUID.class))).orElseThrow();
    }

    String loadings() {
        return path("loading-${doc_key}-${entry_seq}.csv");
    }

    @Test
    void anUnreachableDestinationPausesTheQueueWithTheHeadAtItsTurn() throws Exception {
        try (TogglePort down = TogglePort.to(port)) {
            applyExportAs(EXPORT, destination(loadings(), down.port(), fingerprint)).statusCode(200);
            parcel("42", "P-1", "1.5");
            parcel("43", "P-2", "2.5");
            enter("42", "43");

            drainAll();

            ExportRunView first = runs().getFirst();
            assertThat(runs()).hasSize(1);
            assertThat(first.docKey()).isEqualTo("42");
            assertThat(first.status()).isEqualTo(ExportRunStatus.FAILED);
            assertThat(first.failureCode()).isEqualTo(ExportFailureCode.PUBLICATION);
            assertThat(delivery("42")).as("the head waits at its turn").isEqualTo(new Delivery("Pending", first.id()));
            assertThat(delivery("43")).isEqualTo(new Delivery("Pending", null));
            assertThat(hold(EXPORT)).hasValueSatisfying(h -> {
                assertThat(h.state()).isEqualTo("Paused");
                assertThat(h.failures()).isEqualTo(1);
                assertThat(h.runId()).isEqualTo(first.id());
                assertThat(h.nextAfterSince()).as("1 minute after the first failure").isEqualTo(60L);
            });

            drainAll();
            assertThat(runs()).as("nothing is tried before the next attempt").hasSize(1);

            due(EXPORT);
            drainAll();

            List<ExportRunView> runs = runs();
            assertThat(runs).hasSize(2);
            assertThat(runs.get(1).docKey()).isEqualTo("42");
            assertThat(runs.get(1).attempt()).isEqualTo(2);
            assertThat(runs.get(1).retryOf()).isEqualTo(first.id());
            assertThat(hold(EXPORT)).hasValueSatisfying(h -> {
                assertThat(h.failures()).isEqualTo(2);
                assertThat(h.nextAfterNow()).as("twice as long after the second").isBetween(110L, 125L);
            });
        }
    }

    @Test
    void aRefusedConfigurationSuspendsTheQueue() throws Exception {
        applyExportAs(EXPORT, destination(loadings(), port, WRONG_KEY)).statusCode(200);
        parcel("42", "P-1", "1.5");
        parcel("43", "P-2", "2.5");
        enter("42", "43");

        drainAll();

        assertThat(runs()).singleElement().satisfies(r -> {
            assertThat(r.failureCode()).isEqualTo(ExportFailureCode.PUBLICATION);
            assertThat(r.failureReason()).contains("host key");
        });
        assertThat(hold(EXPORT)).hasValueSatisfying(h -> {
            assertThat(h.state()).isEqualTo("Suspended");
            assertThat(h.nextAfterSince()).isNull();
        });
        assertThat(delivery("42").status()).isEqualTo("Pending");
        for (int i = 0; i < 3; i++) drainAll();
        assertThat(runs()).as("nothing is tried while suspended").hasSize(1);
    }

    @Test
    void theServerDownForTenMinutesDeliversAllFiveInOrderWithNoGesture() throws Exception {
        List<String> keys = List.of("L1", "L2", "L3", "L4", "L5");
        try (TogglePort toggle = TogglePort.to(port)) {
            applyExportAs(EXPORT, destination(loadings(), toggle.port(), fingerprint)).statusCode(200);
            applyExportAs(COPY, destination(path("copy-${doc_key}-${entry_seq}.csv"), port, fingerprint)).statusCode(200);
            for (String key : keys) parcel(key, "P-" + key, "1.0");
            enter(keys.toArray(String[]::new));

            drainAll();

            for (String key : keys)
                assertThat(remote(path("copy-" + key + "-1.csv"))).as("another Export keeps delivering").isNotNull();
            assertThat(hold(EXPORT)).hasValueSatisfying(h -> assertThat(h.state()).isEqualTo("Paused"));
            assertThat(remote(path("loading-L1-1.csv"))).isNull();

            toggle.up();
            due(EXPORT);
            drainAll();

            List<ExportRunView> delivered = runs().stream()
                .filter(r -> r.status() == ExportRunStatus.COMPLETED).toList();
            assertThat(delivered).extracting(ExportRunView::docKey).as("in the order they entered")
                .containsExactlyElementsOf(keys);
            for (String key : keys) assertThat(remote(path("loading-" + key + "-1.csv"))).isNotNull();
            assertThat(hold(EXPORT)).as("the queue flows again").isEmpty();
            assertThat(pending()).isZero();
        }
    }

    @Test
    void aDocumentsFailureWhilePausedReleasesTheQueue() throws Exception {
        try (TogglePort toggle = TogglePort.to(port)) {
            applyExportAs(EXPORT, destination(loadings(), toggle.port(), fingerprint)).statusCode(200);
            parcel("E2", "P-E2", "1.0");   // E1 has no parcel
            enter("E1", "E2");
            drainAll();
            assertThat(hold(EXPORT)).isPresent();

            toggle.up();
            due(EXPORT);
            drainAll();

            assertThat(runs()).extracting(ExportRunView::docKey, ExportRunView::failureCode).containsExactly(
                tuple("E1", ExportFailureCode.PUBLICATION),
                tuple("E1", ExportFailureCode.EMPTY),
                tuple("E2", null));
            assertThat(hold(EXPORT)).as("the destination answered: the queue flows").isEmpty();
            assertThat(remote(path("loading-E2-1.csv"))).isNotNull();
        }
    }

    /**
     * Review Focus 1, end to end (final review): the Export is applied while its attempt hangs on a server that never
     * answers; that attempt then fails unreachable under the old definition, and the queue is not held — the new
     * definition is tried at once. The run records the SHA it claimed under, not the current one.
     */
    @Test
    void anApplyWhileTheAttemptHangsIsNotHeldByIt() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            List<Socket> accepted = new CopyOnWriteArrayList<>();
            Thread.startVirtualThread(() -> {
                try {
                    while (true) accepted.add(silent.accept());   // accepted, never answered
                } catch (IOException closedWithTheTest) {
                    // the test is over
                }
            });
            applyExportAs(EXPORT, destination(loadings(), silent.getLocalPort(), fingerprint)).statusCode(200);
            parcel("42", "P-1", "1.5");
            enter("42");

            List<CompletableFuture<?>> started = drainer.drain();
            assertThat(started).hasSize(1);
            await().atMost(Duration.ofSeconds(5)).until(() -> !accepted.isEmpty());   // the attempt is connecting
            applyExport(loadings()).statusCode(200);   // the fix lands while it hangs
            awaitWorker(started.getFirst());

            assertThat(runs()).singleElement().satisfies(r ->
                assertThat(r.failureCode()).isEqualTo(ExportFailureCode.PUBLICATION));
            assertThat(delivery("42").status()).as("back at its turn").isEqualTo("Pending");
            assertThat(hold(EXPORT)).as("the new definition is not held by the old one's attempt").isEmpty();
            for (Socket s : accepted) s.close();
        }
    }

    /** Review Focus 1: a fix applied while a doomed attempt ran is tried at once, never held by that attempt. */
    @Test
    void aDefinitionAppliedWhileTheAttemptRanIsTriedAtOnce() throws Exception {
        enter("42");   // no parcel: its run fails empty, and the delivery is Taken by it
        drainAll();
        ExportRunView failed = runs().getFirst();
        assertThat(delivery("42")).isEqualTo(new Delivery("Taken", failed.id()));
        RunCause.Entered cause = new RunCause.Entered(failed.eventId(), "42", 1, Instant.now());

        inTenant(() -> ledger.reacted(failed.id(), new DeliveryEnd(TENANT, EXPORT, cause, "not-the-current-sha",
            QueueReaction.SUSPEND)));

        assertThat(delivery("42").status()).as("back at its turn").isEqualTo("Pending");
        assertThat(hold(EXPORT)).as("under the new definition, not held").isEmpty();

        Jdbc.update(adminDs, "taken again", "UPDATE connector.export_obligation SET status = 'Taken' "
            + "WHERE tenant_id = ? AND doc_key = '42'", ps -> ps.setLong(1, TENANT));
        inTenant(() -> ledger.reacted(failed.id(), new DeliveryEnd(TENANT, EXPORT, cause, storedSha(),
            QueueReaction.SUSPEND)));
        assertThat(hold(EXPORT)).as("the same definition: held").hasValueSatisfying(
            h -> assertThat(h.state()).isEqualTo("Suspended"));
    }

    /** Review Focus 3: a run whose row already left Running (reaped) moves neither its delivery nor the queue. */
    @Test
    void aReapedRunMovesNeitherTheDeliveryNorTheQueue() throws Exception {
        enter("42");
        drainAll();
        ExportRunView run = runs().getFirst();
        Jdbc.update(adminDs, "reaped", "UPDATE connector.export_run SET failure_code = 'interrupted' "
            + "WHERE tenant_id = ? AND id = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setObject(2, run.id());
            });
        RunCause.Entered cause = new RunCause.Entered(run.eventId(), "42", 1, Instant.now());

        boolean recorded = TenantScope.get(TENANT, () -> QuarkusTransaction.requiringNew().call(() ->
            ledger.fail(run.id(), Instant.now(), ExportFailureCode.PUBLICATION, "unreachable",
                new DeliveryEnd(TENANT, EXPORT, cause, storedSha(), QueueReaction.PAUSE))));

        assertThat(recorded).isFalse();
        assertThat(delivery("42")).isEqualTo(new Delivery("Taken", run.id()));
        assertThat(hold(EXPORT)).isEmpty();
    }

    private void inTenant(Runnable work) {
        TenantScope.run(TENANT, () -> QuarkusTransaction.requiringNew().run(work));
    }

    private String storedSha() {
        return AuditRecorder.sha256(Jdbc.queryOne(adminDs, "yaml", "SELECT yaml_text FROM connector.export_manifest "
                + "WHERE tenant_id = ? AND name = ?", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, EXPORT);
                }, rs -> rs.getString(1)).orElseThrow());
    }
}
