package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.ExportManifestStore.Row;
import io.lumnik.hub.export.run.ExportObligations.Obligation;
import io.lumnik.hub.export.run.ExportRunLedger.NewRun;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.export.ExportOnEntryFixture.ENTITY_NAME;
import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/**
 * #2394: {@code lm export rm} removes an Export — its definition (and with it its schedule or its subscription), its
 * deliveries still waiting and its held queue — and keeps its runs and their receipts in the table, served by no door:
 * an Export applied again under the name starts with no history. A run in flight refuses it; a run is never claimed,
 * nor a delivery reserved or delivered, for an Export removed since it was read.
 */
@QuarkusTest
class ExportRemoveIT extends ExportEntryITSupport {

    @Inject ExportManifestStore store;

    private static ValidatableResponse remove(String name) {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).delete("/api/exports/{name}", name).then();
    }

    private static ValidatableResponse read(String path, String name) {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).get(path, name).then();
    }

    /** The Export as stored, as a door reads it. */
    private Row stored() {
        return TenantScope.get(TENANT, () -> QuarkusTransaction.requiringNew()
            .call(() -> store.find(TENANT, EXPORT))).orElseThrow();
    }

    private long count(String sql) {
        return Jdbc.queryOne(adminDs, "count", sql, ps -> {
            ps.setLong(1, TENANT);
            ps.setString(2, EXPORT);
        }, rs -> rs.getLong(1)).orElseThrow();
    }

    private long deletions() {
        return count("SELECT count(*) FROM core.audit_outbox WHERE tenant_id = ? AND entity_type = 'Export' "
            + "AND entity_key = ? AND operation = 'DELETE'");
    }

    /** The runs kept in the table under the name, whichever Export made them, oldest first: {@code doc:status}. */
    private List<String> kept() {
        return Jdbc.query(adminDs, "kept", "SELECT coalesce(doc_key, '-') || ':' || status FROM connector.export_run "
            + "WHERE tenant_id = ? AND export_name = ? ORDER BY started_at, id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getString(1));
    }

    /** A run of the stored Export by hand, as the runner claims one. */
    private static NewRun manual(Row row) {
        return new NewRun(TENANT, row.id(), row.name(), row.scope(), row.entityName(), row.destinationKind(), "sha",
            new RunCause.Manual(), null, Instant.now(), 1, null, null);
    }

    private long xactOf(long event) {
        return Jdbc.queryOne(adminDs, "xact", "SELECT xact_id FROM core.event_outbox WHERE id = ?",
            ps -> ps.setLong(1, event), rs -> rs.getLong(1)).orElseThrow();
    }

    /** The delivery of loading L-1's {@code event}, reserved for the Export {@code export}: its id, empty when taken. */
    private Optional<UUID> reserve(UUID export, long event) {
        return Jdbc.transaction(adminDs, "reserve", (Jdbc.TxFunction<Optional<UUID>>) c -> ExportObligations.reserve(c,
            new Obligation(null, TENANT, EXPORT, event, xactOf(event), "L-1", 1, Instant.now(), "loading",
                "ready-to-ship", ENTITY_NAME, "logistics", 0, null, export)));
    }

    /** On {@code holder}: the Export removed, and another applied under its name — neither committed. */
    private static void removedAndAppliedAgain(Connection holder, Row row) {
        assertThat(ExportManifestStore.lockForRemoval(holder, TENANT, EXPORT)).isPresent();
        ExportManifestStore.delete(holder, TENANT, row.id());
        Jdbc.update(holder, "again", "INSERT INTO connector.export_manifest (tenant_id, name, scope, entity_name, "
            + "destination_kind, yaml_text) VALUES (?, ?, 'logistics', ?, 'sftp', 'kind: Export')", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
                ps.setString(3, ENTITY_NAME);
            });
    }

    /** {@code holding} runs on a connection whose transaction stays open until {@code then} has seen a session wait. */
    private void holding(HeldWork holding, HeldCheck then) throws Exception {
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            boolean committed = false;
            try {
                CompletableFuture<?> waiting = holding.start(holder);
                LockWaits.awaitBlockedBy(adminDs, holder);
                holder.commit();
                committed = true;
                then.check(waiting);
            } finally {
                if (!committed) holder.rollback();
                holder.setAutoCommit(true);
            }
        }
    }

    @FunctionalInterface
    private interface HeldWork {
        CompletableFuture<?> start(Connection holder) throws Exception;
    }

    @FunctionalInterface
    private interface HeldCheck {
        void check(CompletableFuture<?> waiting) throws Exception;
    }

    @Test
    void removing_takes_the_definition_its_waiting_deliveries_and_its_hold_and_keeps_its_runs() throws Exception {
        parcel("L-1", "P1", "1");
        enter("L-1");
        drainAll();
        enter("L-2", "L-3");
        UUID delivered = runs().getFirst().id();
        Jdbc.update(adminDs, "hold", "INSERT INTO connector.export_queue_hold (tenant_id, export_name, state, run_id, "
            + "failures) VALUES (?, ?, 'Suspended', ?, 1)", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
                ps.setObject(3, delivered);
            });
        assertThat(pending()).isEqualTo(2);
        long before = deletions();

        remove(EXPORT).statusCode(204);

        read("/api/exports/{name}", EXPORT).statusCode(404);
        read("/api/exports/{name}/runs", EXPORT).statusCode(404);
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports").then().statusCode(200)
            .body("name", not(hasItem(EXPORT)));
        assertThat(pending()).as("its waiting deliveries go").isZero();
        assertThat(count("SELECT count(*) FROM connector.export_queue_hold WHERE tenant_id = ? AND export_name = ?"))
            .as("its held queue goes").isZero();
        assertThat(kept()).as("its runs stay in the table").containsExactly("L-1:Completed");
        assertThat(count("SELECT count(*) FROM connector.export_run WHERE tenant_id = ? AND export_name = ? "
            + "AND location IS NOT NULL")).as("with their receipts").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ? "
            + "AND status = 'Taken'")).as("the delivery its run took stays").isEqualTo(1);
        assertThat(deletions()).as("audited").isEqualTo(before + 1);
    }

    @Test
    void a_name_it_does_not_hold_is_not_found_and_removes_nothing() {
        for (String name : List.of("no-such-export", "   ", " " + EXPORT, EXPORT + " "))
            remove(name).statusCode(404).body("error", equalTo("no export named '" + name + "'"));
        remove(EXPORT.toUpperCase()).statusCode(204);   // the store's names are case-insensitive, as every door's
        read("/api/exports/{name}", EXPORT).statusCode(404);
    }

    @Test
    void an_empty_name_reaches_no_export() {
        remove("").statusCode(405);
        read("/api/exports/{name}", EXPORT).statusCode(200);
    }

    @Test
    void a_run_in_flight_refuses_the_removal() {
        Row row = stored();
        for (boolean queued : List.of(true, false)) {
            UUID run = ((ExportRunLedger.Claimed) Jdbc.transaction(adminDs, "claim",
                (Jdbc.TxFunction<ExportRunLedger.Claim>) c -> ExportRunLedger.claim(c, manual(row), queued))).runId();

            remove(EXPORT).statusCode(409)
                .body("error", equalTo("export '" + EXPORT + "' has a run in flight: wait for it to end, then remove it"))
                .body("runId", equalTo(run.toString()));
            read("/api/exports/{name}", EXPORT).statusCode(200);

            Jdbc.update(adminDs, "end", "UPDATE connector.export_run SET status = 'Failed', "
                + "started_at = coalesce(started_at, now()), ended_at = now(), failure_code = 'interrupted', "
                + "failure_reason = 'ended by the test' WHERE id = ?", ps -> ps.setObject(1, run));
        }
        remove(EXPORT).statusCode(204);
    }

    /**
     * An Export applied again after {@code lm export rm} is a new Export: it starts with no history, and a fact from
     * before its apply is not owed to it — replayed, it reserves nothing and sends nothing.
     */
    @Test
    void applied_again_after_removal_it_starts_with_no_history_and_owes_no_fact_from_before_its_apply()
            throws Exception {
        parcel("L-1", "P1", "1");
        long fact = emit("L-1", 1);
        tickPast(fact);
        drainAll();
        UUID old = runs().getFirst().id();
        remove(EXPORT).statusCode(204);

        applyExport(path("loading-${doc_key}-${entry_seq}.csv")).statusCode(200);

        read("/api/exports/{name}/runs", EXPORT).statusCode(200).body("size()", equalTo(0));
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/{name}/runs/{id}", EXPORT, old)
            .then().statusCode(404);
        assertThat(kept()).as("kept in the table, served by no door").containsExactly("L-1:Completed");
        consumer.replay(Jdbc.queryOne(adminDs, "event", "SELECT to_jsonb(o)::text FROM core.event_outbox o WHERE id = ?",
            ps -> ps.setLong(1, fact), rs -> EventOutboxRow.restored(rs.getString(1))).orElseThrow(),
            ExportEntryConsumer.TARGET_PREFIX + EXPORT);
        assertThat(pending()).as("not owed: it came before the apply").isZero();
        drainAll();
        assertThat(kept()).containsExactly("L-1:Completed");
    }

    /** V140: a waiting delivery always names the Export that owes it; an insert path that forgets it fails loudly. */
    @Test
    void a_waiting_delivery_without_its_export_is_refused_by_the_database() {
        assertThatThrownBy(() -> Jdbc.update(adminDs, "orphan", "INSERT INTO connector.export_obligation (tenant_id, "
                + "export_name, event_id, event_xact, doc_key, entry_seq, observed_at, workflow, entry, entity_name, "
                + "scope, status) VALUES (?, ?, 1, 1, 'L-1', 1, now(), 'loading', 'ready-to-ship', ?, 'logistics', "
                + "'Pending')", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, EXPORT);
                    ps.setString(3, ENTITY_NAME);
                }))
            .hasMessageContaining("SQLSTATE 23514");
    }

    @Test
    void a_delivery_waiting_for_a_removed_export_is_dropped_and_the_others_go_on() throws Exception {
        String other = EXPORT + "-b";
        applyExportAs(other, destinationAt(path("b-loading-${doc_key}-${entry_seq}.csv"))).statusCode(200);
        UUID removed = stored().id();
        remove(EXPORT).statusCode(204);
        parcel("L-1", "P1", "1");
        long fact = emit("L-1", 1);
        // a delivery the removal skipped while a drainer held it: it heads the queue
        reserve(removed, fact);
        tickPast(fact);

        drainAll();

        assertThat(count("SELECT count(*) FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ?"))
            .as("dropped").isZero();
        assertThat(kept()).as("no run of an Export that is gone").isEmpty();
        assertThat(remote(path("b-loading-L-1-1.csv"))).as("the other Export delivered").isNotNull();
    }

    /** A delivery the old Export owed is never delivered by the Export applied again under its name. */
    @Test
    void a_delivery_of_a_removed_export_is_dropped_by_the_export_applied_again_under_its_name() throws Exception {
        UUID removed = stored().id();
        remove(EXPORT).statusCode(204);
        applyExport(path("loading-${doc_key}-${entry_seq}.csv")).statusCode(200);
        parcel("L-1", "P1", "1");
        long fact = emit("L-1", 1);   // after the apply: only the delivery's Export tells it is not owed
        reserve(removed, fact);

        drainAll();

        assertThat(count("SELECT count(*) FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ?"))
            .as("dropped").isZero();
        assertThat(kept()).as("no run").isEmpty();
        assertThat(remote(path("loading-L-1-1.csv"))).as("nothing sent").isNull();
    }

    /** A consumer that read the subscribers before the removal reserves nothing, and fails nothing, after it. */
    @Test
    void a_consumer_that_read_a_removed_export_writes_nothing_for_it() throws Exception {
        declareWorkflow("""
                  entries:
                    - { name: shipped, states: [SHIPPED] }
                """);   // its entry is gone: the consumer would fail the delivery at once
        long fact = emit("L-1", 1);
        ClientProxy.unwrap(consumer).beforeReserve(s -> remove(EXPORT));
        try {
            tickPast(fact);
        } finally {
            ClientProxy.unwrap(consumer).beforeReserve(s -> {});
        }
        read("/api/exports/{name}", EXPORT).statusCode(404);

        assertThat(count("SELECT count(*) FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ?"))
            .as("nothing reserved").isZero();
        assertThat(kept()).as("no failed run under a removed name").isEmpty();
    }

    /** The claim reads the Export's row under a share lock: it waits for the removal, then claims nothing. */
    @Test
    void a_run_started_while_a_removal_holds_the_export_waits_and_then_starts_nothing() throws Exception {
        Row row = stored();
        holding(holder -> {
            assertThat(ExportManifestStore.lockForRemoval(holder, TENANT, EXPORT)).isPresent();
            ExportManifestStore.delete(holder, TENANT, row.id());
            return CompletableFuture.supplyAsync(() -> runner.start(ExportRunRequest.manual(TENANT, EXPORT, null), row), TestThreads.OWN);
        }, start -> assertThat(start.get(30, TimeUnit.SECONDS)).isInstanceOf(StartResult.NotFound.class));
        assertThat(kept()).isEmpty();
    }

    /** Removed and applied again while the run was starting: another Export holds the name, and the run says so. */
    @Test
    void a_run_started_while_the_export_is_removed_and_applied_again_is_told_it_changed() throws Exception {
        Row row = stored();
        holding(holder -> {
            removedAndAppliedAgain(holder, row);
            return CompletableFuture.supplyAsync(() -> runner.start(ExportRunRequest.manual(TENANT, EXPORT, null), row), TestThreads.OWN);
        }, start -> assertThat(start.get(30, TimeUnit.SECONDS)).isInstanceOf(StartResult.Changed.class));
        assertThat(kept()).isEmpty();
    }

    /** Loading 42 entered with no parcel: its delivery failed empty, the queue went on. The failed run's id. */
    private UUID failedFortyTwo() throws Exception {
        enter("L-42");
        drainAll();
        ExportRunView failed = runs().getFirst();
        assertThat(failed.failureCode()).isEqualTo(ExportFailureCode.EMPTY);
        return failed.id();
    }

    /** {@code lm export retry} of {@code run}, started now on another thread: its answer. */
    private static CompletableFuture<ExtractableResponse<?>> retrying(UUID run) {
        return CompletableFuture.supplyAsync(() -> given().headers(TestIdentity.tenantAndUser(TENANT))
            .post("/api/exports/{name}/runs/{id}/retry", EXPORT, run).then().extract(), TestThreads.OWN);
    }

    private long waiting() {
        return count("SELECT count(*) FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ? "
            + "AND status = 'Pending'");
    }

    /** A retry that read the Export before its removal waits for it, then finds it gone: nothing is put back. */
    @Test
    void a_retry_started_while_a_removal_holds_the_export_waits_and_then_puts_nothing_back() throws Exception {
        UUID failed = failedFortyTwo();
        Row row = stored();
        holding(holder -> {
            assertThat(ExportManifestStore.lockForRemoval(holder, TENANT, EXPORT)).isPresent();
            ExportManifestStore.delete(holder, TENANT, row.id());
            return retrying(failed);
        }, retry -> {
            var answer = (ExtractableResponse<?>) retry.get(30, TimeUnit.SECONDS);
            assertThat(answer.statusCode()).isEqualTo(404);
            assertThat(answer.<String>path("error")).isEqualTo("no export named '" + EXPORT + "'");
        });
        assertThat(waiting()).as("the failed delivery stays taken by its run").isZero();
    }

    /** Removed and applied again while the retry was starting: the run is the old Export's, and is not redone. */
    @Test
    void a_retry_started_while_the_export_is_removed_and_applied_again_is_refused() throws Exception {
        UUID failed = failedFortyTwo();
        Row row = stored();
        holding(holder -> {
            removedAndAppliedAgain(holder, row);
            return retrying(failed);
        }, retry -> {
            var answer = (ExtractableResponse<?>) retry.get(30, TimeUnit.SECONDS);
            assertThat(answer.statusCode()).isEqualTo(409);
            assertThat(answer.<String>path("error"))
                .isEqualTo("export '" + EXPORT + "' was removed and applied again: this run cannot be redone");
        });
        assertThat(waiting()).isZero();
    }

    /** The removal holds the Export's row before it asks for a run: one being claimed is waited for, then refuses it. */
    @Test
    void a_removal_while_a_run_is_being_claimed_waits_for_it_and_then_refuses() throws Exception {
        Row row = stored();
        holding(holder -> {
            assertThat(ExportRunLedger.claim(holder, manual(row), false)).isInstanceOf(ExportRunLedger.Claimed.class);
            return CompletableFuture.supplyAsync(() -> remove(EXPORT).extract().statusCode(), TestThreads.OWN);
        }, removal -> assertThat(removal.get(30, TimeUnit.SECONDS)).isEqualTo(409));
        read("/api/exports/{name}", EXPORT).statusCode(200);
    }

    /** Judged on one row, removed on another: the Export applied again meanwhile is refused, never removed unjudged. */
    @Test
    void a_removal_of_an_export_applied_again_meanwhile_is_refused() throws Exception {
        Row row = stored();
        holding(holder -> {
            removedAndAppliedAgain(holder, row);
            return CompletableFuture.supplyAsync(() -> remove(EXPORT).extract(), TestThreads.OWN);
        }, removal -> {
            var answer = (ExtractableResponse<?>) removal.get(30, TimeUnit.SECONDS);
            assertThat(answer.statusCode()).isEqualTo(409);
            assertThat(answer.<String>path("error"))
                .isEqualTo("export '" + EXPORT + "' changed while it was being removed: remove it again");
        });
        read("/api/exports/{name}", EXPORT).statusCode(200);
    }
}
