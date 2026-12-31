package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.lumnik.hub.export.ExportOnEntryFixture.ENTITY_NAME;
import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.lumnik.hub.export.ExportOnEntryFixture.entity;
import static io.lumnik.hub.export.ExportOnEntryFixture.export;
import static io.lumnik.hub.export.ExportOnEntryFixture.on;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2233: the drainer delivers each Export's entries one at a time, in the order of their facts, under the definition
 * current when each attempt starts (spec 2026-11-30 §10, §11). Cases 14, 15, 15a, 16e, 18; Review Focus 2–4; the
 * permit shared with the scheduled runs.
 */
@QuarkusTest
class ExportEntryDrainerIT extends ExportEntryITSupport {

    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000000007341");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000000007342");

    @Inject ExportRunReaper reaper;
    @Inject ExportScheduler scheduler;

    /** The stored definition's SHA, as a run records the one it used. */
    private String storedSha() {
        return AuditRecorder.sha256(Jdbc.queryOne(adminDs, "yaml", "SELECT yaml_text FROM connector.export_manifest "
                + "WHERE tenant_id = ? AND name = ?", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, EXPORT);
                }, rs -> rs.getString(1)).orElseThrow());
    }

    /** The SHA each run recorded, oldest start first. */
    private List<String> runShas() {
        return Jdbc.query(adminDs, "shas", "SELECT manifest_sha256 FROM connector.export_run WHERE tenant_id = ? "
            + "ORDER BY started_at, id", ps -> ps.setLong(1, TENANT), rs -> rs.getString(1));
    }

    private static List<String> docs(List<ExportRunView> runs) {
        return runs.stream().map(r -> r.docKey() + ":" + r.status().sqlValue()
            + (r.failureCode() == null ? "" : "/" + r.failureCode().sqlValue())).toList();
    }

    @Test
    void one_documents_failure_lets_the_next_go() throws Exception {
        parcel("L-2", "P2", "2");
        parcel("L-3", "P3", "3");
        enter("L-1", "L-2", "L-3");

        drainAll();

        assertThat(docs(runs())).as("14").containsExactly("L-1:Failed/empty", "L-2:Completed", "L-3:Completed");
        assertThat(remote(path("loading-L-2-1.csv"))).isNotNull();
        assertThat(remote(path("loading-L-3-1.csv"))).isNotNull();
    }

    @Test
    void a_corrected_destination_takes_every_waiting_delivery() throws Exception {
        for (String l : List.of("L-1", "L-2", "L-3")) parcel(l, "P" + l, "1");
        enter("L-1", "L-2", "L-3");

        assertThat((Integer) applyExport(path("v2-loading-${doc_key}-${entry_seq}.csv")).statusCode(200)
            .extract().path("waiting")).as("15: the answer counts them").isEqualTo(3);
        drainAll();

        assertThat(docs(runs())).containsExactly("L-1:Completed", "L-2:Completed", "L-3:Completed");
        for (String l : List.of("L-1", "L-2", "L-3"))
            assertThat(remote(path("v2-loading-" + l + "-1.csv"))).as(l + " at the new path").isNotNull();
        assertThat(runShas()).as("each run records the definition it used").containsOnly(storedSha());
    }

    @Test
    void another_entity_fails_the_waiting_deliveries_and_the_queue_goes_on() throws Exception {
        EntitySourceTableFixture.create(adminDs, TENANT, "t_eoe_crates", "v_exportonentrycrate",
            "parcel_no", "loading_no", "weight_kg");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(entity("logistics")
                .replace(ENTITY_NAME, "ExportOnEntryCrate").replace("t_eoe_parcels", "t_eoe_crates"))
            .post("/api/entities/apply").then().statusCode(200);
        enter("L-1", "L-2", "L-3");
        String crates = export(EXPORT, "logistics", on("loading", "ready-to-ship"),
                destinationAt(path("loading-${doc_key}-${entry_seq}.csv")))
            .replace("entity: " + ENTITY_NAME, "entity: ExportOnEntryCrate");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(crates).post("/api/exports/apply").then().statusCode(200)
            .body("waiting", equalTo(0))
            .body("failing", equalTo(3));   // the answer does not promise what will fail
        Jdbc.update(adminDs, "crate", "INSERT INTO connector.t_eoe_crates (tenant_id, parcel_no, loading_no, "
            + "weight_kg) VALUES (?, 'C4', 'L-4', '4')", ps -> ps.setLong(1, TENANT));
        drainAll();
        enter("L-4");
        drainAll();

        assertThat(docs(runs())).as("15, another entity")
            .containsExactly("L-1:Failed/definition", "L-2:Failed/definition", "L-3:Failed/definition",
                "L-4:Completed");
        assertThat(runs().subList(0, 3)).allSatisfy(r -> {
            assertThat(r.startedAt()).isEqualTo(r.endedAt());
            assertThat(r.failureReason()).isEqualTo("the export's subscription changed while this delivery waited");
        });
    }

    @Test
    void an_apply_racing_a_claim_waits_for_it() throws Exception {
        parcel("L-1", "P1", "1");
        enter("L-1");
        String before = storedSha();
        AtomicReference<CompletableFuture<Integer>> apply = new AtomicReference<>();
        AtomicBoolean waitedForTheClaim = new AtomicBoolean();
        drainer.afterLock(() -> {
            apply.set(CompletableFuture.supplyAsync(() -> applyExport(path("v2-loading-${doc_key}-${entry_seq}.csv"))
                .statusCode(200).extract().path("waiting"), TestThreads.OWN));
            try {
                apply.get().get(500, TimeUnit.MILLISECONDS);
            } catch (TimeoutException stillWaiting) {
                waitedForTheClaim.set(true);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        drainAll();
        drainer.afterLock(() -> {});

        assertThat(waitedForTheClaim).as("15a: the apply waited for the claim's commit").isTrue();
        assertThat(apply.get().get(30, TimeUnit.SECONDS)).as("the delivery was taken: none waits").isZero();
        assertThat(runShas()).as("the delivery has the old definition's SHA").containsExactly(before);
        assertThat(remote(path("loading-L-1-1.csv"))).isNotNull();
        assertThat(storedSha()).isNotEqualTo(before);
    }

    @Test
    void a_path_changed_after_reservation_is_the_one_the_file_takes() throws Exception {
        parcel("L-1", "P1", "1");
        enter("L-1");
        applyExport(path("v2-loading-${doc_key}-${entry_seq}.csv")).statusCode(200);

        drainAll();

        assertThat(remote(path("v2-loading-L-1-1.csv"))).as("16e").isNotNull();
        assertThat(remote(path("loading-L-1-1.csv"))).isNull();
        assertThat(runShas()).containsExactly(storedSha());
    }

    @Test
    void a_delivery_waits_for_a_run_writing_its_entitys_table() throws Exception {
        parcel("L-1", "P1", "1");
        Jdbc.update(adminDs, "connector", "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) "
            + "VALUES (?, ?, 'erp', 'jdbc-generic', '{}'::jsonb)", ps -> {
                ps.setObject(1, CONNECTOR);
                ps.setLong(2, TENANT);
            });
        Jdbc.update(adminDs, "endpoint", "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, "
            + "path, config) VALUES (?, ?, ?, 'parcels', '/', '{\"name\":\"eoe_parcels\",\"pk_columns\":"
            + "[\"parcel_no\"]}'::jsonb)", ps -> {
                ps.setObject(1, ENDPOINT);
                ps.setObject(2, CONNECTOR);
                ps.setLong(3, TENANT);
            });
        UUID run = UUID.randomUUID();
        Jdbc.update(adminDs, "running", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, "
            + "endpoint_id, status, sync_mode, triggered_by, started_at) VALUES (?, ?, ?, ?, 'Running', 'Full', "
            + "'test', now())", ps -> {
                ps.setObject(1, run);
                ps.setLong(2, TENANT);
                ps.setObject(3, CONNECTOR);
                ps.setObject(4, ENDPOINT);
            });
        enter("L-1");

        assertThat(drainer.drain()).as("18: the parcels may still be landing").isEmpty();
        assertThat(pending()).isEqualTo(1);

        Jdbc.update(adminDs, "done", "UPDATE connector.connector_run SET status = 'Completed', ended_at = now() "
            + "WHERE id = ?", ps -> ps.setObject(1, run));
        drainAll();

        assertThat(docs(runs())).containsExactly("L-1:Completed");
    }

    /** Review Focus 2: two replicas draining one Export never take a delivery twice, nor two at once. */
    @Test
    void two_drainers_never_take_one_delivery_twice() throws Exception {
        List<String> keys = List.of("L-1", "L-2", "L-3", "L-4", "L-5");
        for (String k : keys) parcel(k, "P" + k, "1");
        enter(keys.toArray(String[]::new));

        Runnable replica = () -> {
            long until = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (System.nanoTime() < until && (pending() > 0 || runs().stream()
                    .anyMatch(r -> r.status() == ExportRunStatus.RUNNING))) {
                List<CompletableFuture<?>> started = drainer.drain();
                started.forEach(CompletableFuture::join);
                if (started.isEmpty()) Thread.onSpinWait();
            }
        };
        CompletableFuture.allOf(CompletableFuture.runAsync(replica, TestThreads.OWN),
                CompletableFuture.runAsync(replica, TestThreads.OWN))
            .get(90, TimeUnit.SECONDS);

        List<ExportRunView> runs = runs();
        assertThat(runs).extracting(ExportRunView::docKey).containsExactlyElementsOf(keys);
        assertThat(runs).allSatisfy(r -> assertThat(r.status()).isEqualTo(ExportRunStatus.COMPLETED));
        // started_at is PostgreSQL's clock, ended_at the hub's: a few milliseconds of skew between the two is not two
        // runs at once — uq_export_run_in_flight refuses a second run in flight whatever the clocks say (#2234)
        for (int i = 1; i < runs.size(); i++)
            assertThat(runs.get(i).startedAt()).as("never two at once")
                .isAfterOrEqualTo(runs.get(i - 1).endedAt().minusMillis(5));
    }

    /** The oldest waiting delivery taken by a run {@code Running} that no hub carries, under {@code sha}: a hub that died. */
    private UUID deadRun(String sha) {
        UUID dead = Jdbc.queryOne(adminDs, "dead run", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, entity_name, destination_kind, manifest_sha256, trigger, artifact_time, status, "
            + "started_at, event_id, doc_key, entry_seq) SELECT tenant_id, export_id, export_name, scope, entity_name, "
            + "'sftp', ?, 'entry', observed_at, 'Running', now(), event_id, doc_key, entry_seq "
            + "FROM connector.export_obligation WHERE tenant_id = ? AND status = 'Pending' "
            + "ORDER BY event_xact, event_id LIMIT 1 RETURNING id", ps -> {
                ps.setString(1, sha);
                ps.setLong(2, TENANT);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        Jdbc.update(adminDs, "taken", "UPDATE connector.export_obligation o SET status = 'Taken', run_id = r.id, "
            + "attempts = 1 FROM connector.export_run r WHERE r.id = ? AND o.tenant_id = r.tenant_id "
            + "AND o.event_id = r.event_id", ps -> ps.setObject(1, dead));
        return dead;
    }

    /**
     * #2843: a hub that died with an entry run Running. The document leaves again, before the ones behind it — after
     * the pause an unreachable destination gives, so a document that takes the hub down does not do it in a loop.
     */
    @Test
    void a_reaped_entry_run_puts_its_document_back_at_the_head_of_the_queue() throws Exception {
        parcel("L-1", "P1", "1");
        parcel("L-2", "P2", "2");
        enter("L-1", "L-2");
        UUID dead = deadRun(AuditRecorder.sha256(StoredExports.row(adminDs, TENANT, EXPORT).yaml()));
        assertThat(drainer.drain()).as("the run in flight holds the queue").isEmpty();

        reaper.reap(Instant.now(), Duration.ZERO);

        assertThat(drainer.drain()).as("paused").isEmpty();
        assertThat(pending()).isEqualTo(2);
        Jdbc.update(adminDs, "a minute later", "UPDATE connector.export_queue_hold SET next_attempt_at = now() "
            + "WHERE tenant_id = ? AND state = 'Paused'", ps -> ps.setLong(1, TENANT));
        drainAll();

        assertThat(docs(runs())).containsExactly("L-1:Failed/interrupted", "L-1:Completed", "L-2:Completed");
        assertThat(runs().get(1).retryOf()).isEqualTo(dead);
        assertThat(remote(path("loading-L-1-1.csv"))).isNotNull();
    }

    /** #2843: the Export was applied again since the run started: its delivery is tried at once under the new definition. */
    @Test
    void a_reaped_run_of_an_older_definition_does_not_pause_the_queue() throws Exception {
        parcel("L-1", "P1", "1");
        enter("L-1");
        deadRun("another definition");

        reaper.reap(Instant.now(), Duration.ZERO);
        drainAll();

        assertThat(docs(runs())).containsExactly("L-1:Failed/interrupted", "L-1:Completed");
    }

    /** Review Focus 4: a removed Workflow fails what waits (its scope can no longer be checked); a disabled one does not. */
    @Test
    void a_removed_workflow_fails_its_waiting_deliveries() throws Exception {
        parcel("L-1", "P1", "1");
        enter("L-1", "L-2");
        workflows.delete(TENANT, "loading");

        drainAll();

        assertThat(docs(runs())).containsExactly("L-1:Failed/definition", "L-2:Failed/definition");
        assertThat(runs()).allSatisfy(r -> assertThat(r.failureReason()).isEqualTo("workflow loading does not exist"));
    }

    @Test
    void a_disabled_workflow_still_delivers_what_entered() throws Exception {
        parcel("L-1", "P1", "1");
        enter("L-1");
        workflows.setEnabled(TENANT, "loading", false);

        drainAll();

        assertThat(docs(runs())).containsExactly("L-1:Completed");
    }

    @Test
    void entry_runs_share_the_scheduled_runs_permits() throws Exception {
        parcel("L-1", "P1", "1");
        enter("L-1");
        Semaphore permits = scheduler.runPermits();
        int held = permits.drainPermits();
        try {
            assertThat(drainer.drain()).isEmpty();
            assertThat(pending()).isEqualTo(1);
        } finally {
            permits.release(held);
        }
        drainAll();
        assertThat(docs(runs())).containsExactly("L-1:Completed");
    }

    /** #2869: a paused tenant's deliveries wait, and leave once each, in the order of their facts, when it comes back. */
    @Test
    void a_paused_tenants_deliveries_wait_for_its_return() throws Exception {
        for (String l : List.of("L-1", "L-2")) parcel(l, "P" + l, "1");
        enter("L-1", "L-2");
        TenantPause.pause(adminDs, TENANT);
        try {
            drainAll();
            assertThat(runs()).isEmpty();
            TenantPause.resume(adminDs, TENANT);
            drainAll();
        } finally {
            TenantPause.forget(adminDs, TENANT);
        }
        assertThat(docs(runs())).containsExactly("L-1:Completed", "L-2:Completed");
    }
}
