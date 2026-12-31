package io.lumnik.hub.connector.runtime;

import java.util.stream.IntStream;
import java.util.stream.Collectors;
import org.mockito.Mockito;
import io.quarkus.test.junit.QuarkusMock;
import io.lumnik.hub.tenant.PausedTenants;
import io.lumnik.hub.testsupport.TenantPause;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.QueuedRunFixtures.RunRow;
import io.lumnik.hub.connector.runtime.QueuedRunFixtures.Seeded;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import io.lumnik.hub.process.ProcessConsumer;
import io.lumnik.hub.process.ProcessManifestParser;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.process.RunEvaluation;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.lumnik.hub.run.RunLock;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
class ConnectorRunDispatcherIT {

    @Inject ConnectorRunDispatcher dispatcher;
    @Inject MeterRegistry registry;
    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessManifestStore processes;
    @Inject ProcessConsumer processConsumer;
    @Inject RunEvaluation evaluation;
    @Inject OutboxSweeper sweeper;

    private int placesAtRest;

    @BeforeEach
    void clean() {
        QueuedRunFixtures.clearQueue(adminDs);
        placesAtRest = engine.scheduledRunPlaces().freePlaces();
    }

    @AfterEach
    void restore() {
        QueuedRunFixtures.clearQueue(adminDs);
        dispatcher.afterCommit(() -> {});
        await().atMost(Duration.ofSeconds(30)).until(() -> engine.scheduledRunPlaces().freePlaces() == placesAtRest);
    }

    private UUID queueFor(Seeded s, int i, Instant queuedAt) throws Exception {
        String witness = QueuedRunFixtures.witness(connectors, endpoints, utx, s.connectorId(), s.endpointIds().get(i));
        return QueuedRunFixtures.queue(adminDs, s.connectorId(), s.endpointIds().get(i), witness, queuedAt);
    }

    private RunRow settled(UUID run) {
        await().atMost(Duration.ofSeconds(60)).until(() -> {
            String st = QueuedRunFixtures.row(adminDs, run).status();
            return !st.equals("Queued") && !st.equals("Running");
        });
        return QueuedRunFixtures.row(adminDs, run);
    }

    private boolean lockIsFree(UUID endpointId) throws Exception {
        RunLock lock = RunLock.tryAcquire(adminDs, endpointId);
        if (lock == null) return false;
        lock.close();
        return true;
    }

    @Test
    void a_queued_run_is_started_and_completes_and_gives_back_its_lock_and_place() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        Instant accepted = Instant.now().minusSeconds(5);
        UUID run = queueFor(s, 0, accepted);

        assertThat(dispatcher.dispatch()).isEqualTo(1);

        RunRow row = settled(run);
        assertThat(row.status()).isEqualTo("Completed");
        assertThat(row.recordsOut()).isEqualTo(3);
        assertThat(row.startedAt()).as("set once, on leaving the queue").isAfterOrEqualTo(accepted);
        assertThat(row.queuedAt()).isCloseTo(accepted, within(1, ChronoUnit.MILLIS));
        assertThat(Jdbc.queryOne(adminDs, "process_set", "SELECT process_readers::text, process_set "
                + "FROM connector.connector_run WHERE id = ?", ps -> ps.setObject(1, run),
                rs -> List.of(rs.getString(1), rs.getString(2))).orElseThrow())
            .as("the start records the tables reading the run's, and their processes as the run starts under them (#1351, #2391)")
            .containsExactly("{" + tableOf(s, 0) + "}", evaluation.processSet(1L, List.of(tableOf(s, 0))).fingerprint());
        await().atMost(Duration.ofSeconds(30)).until(() -> lockIsFree(s.endpointIds().get(0)));
    }

    /** #2869: a paused tenant's queued run neither starts nor grows old: it starts when the tenant is back. */
    @Test
    void a_paused_tenants_queued_run_waits_for_its_return() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = queueFor(s, 0, Instant.now().minus(Duration.ofDays(3)));
        TenantPause.pause(adminDs, 1);
        try {
            assertThat(dispatcher.dispatch()).isZero();
            assertThat(dispatcher.sweepExpired(Instant.now(), Duration.ofDays(1))).as("older than the queue keeps").isZero();
            TenantPause.resume(adminDs, 1);
            assertThat(dispatcher.sweepExpired(Instant.now(), Duration.ofDays(1))).as("its age counts from the return").isZero();

            assertThat(dispatcher.dispatch()).isEqualTo(1);
            assertThat(settled(run).status()).isEqualTo("Completed");
        } finally {
            TenantPause.forget(adminDs, 1);
        }
    }

    /**
     * #2869: a run in flight ends between two batches, each whole with its position, and the next one goes on from there.
     * A single file replaces the rows of its table once read to its end: stopped before, it leaves the table as it was.
     */
    @ParameterizedTest
    @CsvSource({"true, 500", "false, 0"})
    void a_run_in_flight_stops_at_its_next_batch_and_the_next_goes_on(boolean folder, int landed) throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        Path file = s.files().get(0);
        Files.writeString(file, "row_id,label\n" + IntStream.rangeClosed(1, 1200).mapToObj(i -> i + ",a\n").collect(Collectors.joining()));
        if (folder) execSql(adminDs, "UPDATE connector.connector_endpoint SET config = jsonb_set(config, '{transport,path}', to_jsonb('"
            + file.resolveSibling("*.csv") + "'::text)) WHERE id = '" + s.endpointIds().get(0) + "'");
        String batches = "SELECT coalesce(max(chunk_count), 0) FROM connector.connector_run WHERE connector_id = '" + s.connectorId() + "'";
        PausedTenants tenants = Mockito.mock(PausedTenants.class);
        Mockito.when(tenants.isPaused(1L)).thenAnswer(asked -> scalar(adminDs, batches) > 0);
        QuarkusMock.installMockForType(tenants, PausedTenants.class);

        assertThat(engine.runSync(s.connectorId(), new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Cancelled.class);
        assertThat(scalar(adminDs, batches)).isEqualTo(1);
        assertThat(scalar(adminDs, "SELECT count(*) FROM " + tableOf(s, 0))).isEqualTo(landed);
        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector_run WHERE connector_id = '" + s.connectorId()
            + "' AND error_message LIKE 'the tenant was deactivated%'")).isEqualTo(1);

        Mockito.doReturn(false).when(tenants).isPaused(1L);
        assertThat(engine.runSync(s.connectorId(), new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
        assertThat(scalar(adminDs, "SELECT count(*) FROM " + tableOf(s, 0))).as("nothing lost, nothing doubled").isEqualTo(1200);
    }

    /**
     * #2391: a run is judged against the Processes that read what it writes. One applied on another table while it
     * writes never was one of them: the run still becomes evaluated.
     */
    @Test
    void a_process_on_another_table_applied_while_a_run_writes_leaves_it_evaluated() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        List<String> applied = new ArrayList<>();
        try {
            applied.add(applyProcess(tableOf(s, 0)));
            UUID run = queueFor(s, 0, Instant.now());
            dispatcher.afterCommit(() -> applied.add(applyProcess("connector.t_elsewhere_" + System.nanoTime())));

            assertThat(dispatcher.dispatch()).isEqualTo(1);
            assertThat(settled(run).status()).isEqualTo("Completed");
            processesReadTheOutbox();

            assertThat(evaluated(run)).isTrue();
        } finally {
            applied.forEach(name -> processes.delete(1L, name));
        }
    }

    /** #2391, the mirror: a Process on the run's own table applied while it writes may never have seen its rows. */
    @Test
    void a_process_on_the_run_s_own_table_applied_while_it_writes_leaves_it_unknowable() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        String table = tableOf(s, 0);
        List<String> applied = new ArrayList<>();
        try {
            applied.add(applyProcess(table));
            UUID run = queueFor(s, 0, Instant.now());
            dispatcher.afterCommit(() -> applied.add(applyProcess(table)));

            assertThat(dispatcher.dispatch()).isEqualTo(1);
            assertThat(settled(run).status()).isEqualTo("Completed");
            processesReadTheOutbox();

            assertThat(evaluated(run)).isNull();
        } finally {
            applied.forEach(name -> processes.delete(1L, name));
        }
    }

    /** #2391 on the engine's own start (the run queue switched off, the default): the same rule. */
    @Test
    void a_process_on_another_table_applied_after_an_engine_run_started_leaves_it_evaluated() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        List<String> applied = new ArrayList<>();
        try {
            applied.add(applyProcess(tableOf(s, 0)));
            assertThat(TenantContext.callAsSystem(() -> engine.runSync(s.connectorId(), new RunTrigger.Manual(1L))))
                .isInstanceOf(RunStatus.Completed.class);
            UUID run = Jdbc.queryOne(adminDs, "run", "SELECT id FROM connector.connector_run WHERE connector_id = ?",
                ps -> ps.setObject(1, s.connectorId()), rs -> rs.getObject(1, UUID.class)).orElseThrow();
            applied.add(applyProcess("connector.t_elsewhere_" + System.nanoTime()));
            processesReadTheOutbox();

            assertThat(evaluated(run)).isTrue();
        } finally {
            applied.forEach(name -> processes.delete(1L, name));
        }
    }

    /**
     * #2391: an endpoint whose name is in mixed case. The writer keeps its spelling (it quotes the name), and so do its
     * row events and the processes on it: the run's readers carry that same spelling, so its process is found.
     */
    @Test
    void a_run_on_a_mixed_case_table_is_judged_by_the_processes_on_it() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        String name = "Qr_Mixed_" + Long.toString(System.nanoTime(), 36);
        Jdbc.update(adminDs, "mixed-case name", "UPDATE connector.connector_endpoint SET config = "
            + "jsonb_set(config, '{name}', to_jsonb(?::text)) WHERE id = ?", ps -> {
                ps.setString(1, name);
                ps.setObject(2, s.endpointIds().get(0));
            });
        String table = "connector.t_" + name;
        List<String> applied = new ArrayList<>();
        try {
            applied.add(applyProcess(table));
            assertThat(TenantContext.callAsSystem(() -> engine.runSync(s.connectorId(), new RunTrigger.Manual(1L))))
                .isInstanceOf(RunStatus.Completed.class);
            UUID run = Jdbc.queryOne(adminDs, "run", "SELECT id FROM connector.connector_run WHERE connector_id = ?",
                ps -> ps.setObject(1, s.connectorId()), rs -> rs.getObject(1, UUID.class)).orElseThrow();
            assertThat(Jdbc.query(adminDs, "events", "SELECT DISTINCT entity FROM core.event_outbox "
                    + "WHERE tenant_id = 1 AND lower(entity) = lower(?)", ps -> ps.setString(1, table), rs -> rs.getString(1)))
                .as("the writer names its rows' table as written").containsExactly(table);
            applied.add(applyProcess("connector.t_elsewhere_" + System.nanoTime()));
            processesReadTheOutbox();

            assertThat(evaluated(run)).isTrue();
        } finally {
            applied.forEach(n -> processes.delete(1L, n));
        }
    }

    /** The table endpoint {@code i} writes: its {@code name}, as a csv-file endpoint lands it. */
    private String tableOf(Seeded s, int i) {
        return "connector.t_" + Jdbc.queryOne(adminDs, "endpoint name",
            "SELECT config->>'name' FROM connector.connector_endpoint WHERE id = ?",
            ps -> ps.setObject(1, s.endpointIds().get(i)), rs -> rs.getString(1)).orElseThrow();
    }

    /** An enabled row Process on {@code table} that decides nothing; its name. */
    private String applyProcess(String table) {
        String name = "eval-" + Long.toString(System.nanoTime(), 36);
        processes.upsert(1L, new ProcessManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: s
              on: { event: data.row.changed, table: %s }
              when: ["label=never"]
              emit: { type: decision.eval, message: m }
            """.formatted(name, table)), "kind: Process", null);
        return name;
    }

    /** The scheduler is paused here: the process consumer reads the outbox when the test says so. */
    private void processesReadTheOutbox() {
        TenantContext.runAsSystem(() -> sweeper.drain(processConsumer.consumer(), 100, processConsumer::batchProcessor));
    }

    private Boolean evaluated(UUID run) {
        return given().headers(TestIdentity.tenantAndUser(1L)).when().get("/api/platform/runs/" + run)
            .then().statusCode(200).extract().path("evaluated");
    }

    @Test
    void the_oldest_queued_run_starts_first() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 2);
        UUID newer = queueFor(s, 0, Instant.now().minusSeconds(10));
        UUID older = queueFor(s, 1, Instant.now().minusSeconds(60));
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        held.giveBack(1);                       // exactly one start is possible
        try {
            assertThat(dispatcher.dispatch()).isEqualTo(1);
            assertThat(settled(older).status()).isEqualTo("Completed");
            assertThat(QueuedRunFixtures.row(adminDs, newer).status()).isEqualTo("Queued");
        } finally {
            await().atMost(Duration.ofSeconds(30)).until(() -> places.freePlaces() == 1);
            held.giveBack();
        }
    }

    @Test
    void a_poll_starts_no_more_than_the_places_allow_and_leaves_the_rest_queued() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 3);
        List<UUID> runs = new ArrayList<>();
        for (int i = 0; i < 3; i++) runs.add(queueFor(s, i, Instant.now().minusSeconds(30 - i)));
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        held.giveBack(2);
        try {
            assertThat(dispatcher.dispatch()).isEqualTo(2);
            assertThat(settled(runs.get(0)).status()).isEqualTo("Completed");
            assertThat(settled(runs.get(1)).status()).isEqualTo("Completed");
            assertThat(QueuedRunFixtures.row(adminDs, runs.get(2)).status()).as("no place left for it").isEqualTo("Queued");
        } finally {
            await().atMost(Duration.ofSeconds(30)).until(() -> places.freePlaces() == 2);
            held.giveBack();
        }
    }

    /**
     * Several dispatchers for the last place (review of #2820): one claim at a time, so a burst never fills the admin pool
     * with rows it cannot start while the one that has the place still needs a connection for its endpoint's lock.
     */
    @Test
    void several_dispatchers_for_the_last_place_open_one_claim_at_a_time() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 6);
        List<UUID> runs = new ArrayList<>();
        for (int i = 0; i < 6; i++) runs.add(queueFor(s, i, Instant.now().minusSeconds(30 - i)));
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        held.giveBack(1);
        CountDownLatch oneStarted = new CountDownLatch(1);
        CountDownLatch othersAsked = new CountDownLatch(1);
        dispatcher.afterCommit(() -> {   // the place stays taken until every dispatcher has asked for it
            oneStarted.countDown();
            awaitQuietly(othersAsked);
        });
        List<CompletableFuture<Integer>> passes = new ArrayList<>();
        try {
            int claims = QueuedRunFixtures.claimsAtOnce(adminDs, () -> {
                for (int i = 0; i < 6; i++) passes.add(CompletableFuture.supplyAsync(dispatcher::dispatch, TestThreads.OWN));
            });
            assertThat(claims).isEqualTo(1);
            assertThat(oneStarted.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(places.freePlaces()).as("the last place is taken").isZero();
            othersAsked.countDown();
            for (CompletableFuture<Integer> pass : passes) pass.get(60, TimeUnit.SECONDS);
            assertThat(settled(runs.getFirst()).status()).as("the oldest had the place").isEqualTo("Completed");
        } finally {
            othersAsked.countDown();
            held.giveBack();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** #2762: the oldest row's tenant holds its share, so the place kept goes to the other tenant's, and the row waits. */
    @Test
    void a_tenant_at_its_share_is_passed_over_and_its_run_starts_once_one_of_its_own_ends() throws Exception {
        Seeded one = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        Seeded two = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        Jdbc.update(adminDs, "endpoint to tenant 2", "UPDATE connector.connector_endpoint SET tenant_id = 2 WHERE connector_id = ?",
            ps -> ps.setObject(1, two.connectorId()));
        Jdbc.update(adminDs, "connector to tenant 2", "UPDATE connector.connector SET tenant_id = 2 WHERE id = ?",
            ps -> ps.setObject(1, two.connectorId()));
        // the queue is off here: what makes several tenants is a schedule each, once a year
        Jdbc.update(adminDs, "schedules", "UPDATE connector.connector SET schedule = '0 0 1 1 *' WHERE id IN (?, ?)", ps -> {
            ps.setObject(1, one.connectorId());
            ps.setObject(2, two.connectorId());
        });
        UUID older = queueFor(one, 0, Instant.now().minusSeconds(60));
        UUID newer = queueFor(two, 0, Instant.now().minusSeconds(10));
        Jdbc.update(adminDs, "run to tenant 2", "UPDATE connector.connector_run SET tenant_id = 2 WHERE id = ?",
            ps -> ps.setObject(1, newer));
        RunPlaces places = engine.scheduledRunPlaces();
        for (int i = 0; i < places.share(); i++) assertThat(places.tryTake(1)).isEqualTo(RunPlaces.Answer.TAKEN);
        try {
            assertThat(dispatcher.dispatch()).isEqualTo(1);
            assertThat(settled(newer).status()).isEqualTo("Completed");
            assertThat(QueuedRunFixtures.row(adminDs, older).status()).isEqualTo("Queued");
        } finally {
            for (int i = 0; i < places.share(); i++) places.giveBack(1);
        }

        dispatcher.dispatch();
        assertThat(settled(older).status()).isEqualTo("Completed");
        Jdbc.update(adminDs, "off schedule", "UPDATE connector.connector SET enabled = false WHERE id IN (?, ?)", ps -> {
            ps.setObject(1, one.connectorId());
            ps.setObject(2, two.connectorId());
        });
    }

    @Test
    void a_busy_lock_leaves_the_row_queued_and_the_rows_behind_it_still_start() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 2);
        UUID blocked = queueFor(s, 0, Instant.now().minusSeconds(60));
        UUID behind = queueFor(s, 1, Instant.now().minusSeconds(30));

        RunLock held = RunLock.tryAcquire(adminDs, s.endpointIds().get(0));   // a previous run's worker has not closed it yet
        try {
            assertThat(dispatcher.dispatch()).as("the head row's lock is busy; the one behind it starts").isEqualTo(1);
            assertThat(settled(behind).status()).isEqualTo("Completed");
            assertThat(QueuedRunFixtures.row(adminDs, blocked).status()).as("not a verdict: it stays queued").isEqualTo("Queued");
        } finally {
            held.close();
        }

        assertThat(dispatcher.dispatch()).isEqualTo(1);
        assertThat(settled(blocked).status()).isEqualTo("Completed");
    }

    @Test
    void a_definition_reapplied_after_the_commit_does_not_change_what_runs() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = queueFor(s, 0, Instant.now().minusSeconds(5));
        Path other = Files.createTempFile("queued_run_other_", ".csv");
        Files.writeString(other, "row_id,label\n1,a\n2,b\n3,c\n4,d\n5,e\n");
        other.toFile().deleteOnExit();

        // The window between the commit of Queued → Running and the hand-over: a re-apply lands here.
        AtomicBoolean reapplied = new AtomicBoolean();
        dispatcher.afterCommit(() -> {
            Jdbc.update(adminDs, "re-apply", "UPDATE connector.connector_endpoint "
                + "SET path = ?, config = jsonb_set(config, '{transport,path}', to_jsonb(?::text)) WHERE id = ?",
                ps -> { ps.setString(1, other.toString()); ps.setString(2, other.toString());
                        ps.setObject(3, s.endpointIds().get(0)); });
            reapplied.set(true);
        });

        assertThat(dispatcher.dispatch()).isEqualTo(1);

        assertThat(reapplied).as("the re-apply really landed in the window: without this the test could pass untouched").isTrue();
        RunRow row = settled(run);
        assertThat(row.status()).isEqualTo("Completed");
        assertThat(row.recordsOut()).as("the file that was accepted (3 rows), not the re-applied one (5)").isEqualTo(3);
    }

    private void assertEndedUnrun(UUID run, String reasonPart, Seeded s) throws Exception {
        RunRow row = QueuedRunFixtures.row(adminDs, run);
        assertThat(row.status()).isEqualTo("Cancelled");
        assertThat(row.errorMessage()).contains(reasonPart);
        assertThat(row.resolutionExempt()).as("it never ran: nothing to resolve").isTrue();
        assertThat(row.startedAt()).as("never left NULL: it would sort above every recent run").isNotNull();
        assertThat(row.startedAt()).isEqualTo(row.endedAt());
        QueuedRunFixtures.Stamp stamp = QueuedRunFixtures.stamp(adminDs, s.endpointIds().get(0));
        assertThat(stamp.status()).as("finalizeRun's invariant: the endpoint shows the ending with its run").isEqualTo("Cancelled");
        assertThat(stamp.at()).isEqualTo(row.endedAt());
        assertThat(lockIsFree(s.endpointIds().get(0))).as("the lock it took to check was given back").isTrue();
        assertThat(engine.scheduledRunPlaces().freePlaces()).isEqualTo(placesAtRest);
    }

    @Test
    void a_disabled_endpoint_ends_its_queued_run_with_a_reason() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = queueFor(s, 0, Instant.now().minusSeconds(5));
        Jdbc.update(adminDs, "disable", "UPDATE connector.connector_endpoint SET enabled = false WHERE id = ?",
            ps -> ps.setObject(1, s.endpointIds().get(0)));

        assertThat(dispatcher.dispatch()).isZero();

        assertEndedUnrun(run, "endpoint was disabled or deleted", s);
    }

    @Test
    void a_soft_deleted_endpoint_ends_its_queued_run_with_a_reason() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = queueFor(s, 0, Instant.now().minusSeconds(5));
        Jdbc.update(adminDs, "soft-delete", "UPDATE connector.connector_endpoint SET deleted_at = now() WHERE id = ?",
            ps -> ps.setObject(1, s.endpointIds().get(0)));

        assertThat(dispatcher.dispatch()).isZero();

        assertEndedUnrun(run, "endpoint was disabled or deleted", s);
    }

    /** A queued row whose tenant is not its endpoint's (a bug or a repair insert) must never start another tenant's work. */
    @Test
    void a_queued_run_whose_tenant_is_not_its_endpoints_is_ended_not_started() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = queueFor(s, 0, Instant.now().minusSeconds(5));
        Jdbc.update(adminDs, "mismatch", "UPDATE connector.connector_run SET tenant_id = 2 WHERE id = ?",
            ps -> ps.setObject(1, run));

        assertThat(dispatcher.dispatch()).isZero();

        RunRow row = QueuedRunFixtures.row(adminDs, run);
        assertThat(row.status()).isEqualTo("Cancelled");
        assertThat(row.errorMessage()).contains("belongs to another tenant");
        assertThat(row.startedAt()).isNotNull().isEqualTo(row.endedAt());
        assertThat(QueuedRunFixtures.stamp(adminDs, s.endpointIds().get(0)).status())
            .as("the other tenant's endpoint is not stamped").isNull();
        assertThat(lockIsFree(s.endpointIds().get(0))).isTrue();
    }

    @Test
    void a_paused_connector_ends_its_queued_run_with_a_reason() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = queueFor(s, 0, Instant.now().minusSeconds(5));
        Jdbc.update(adminDs, "pause", "UPDATE connector.connector SET enabled = false WHERE id = ?",
            ps -> ps.setObject(1, s.connectorId()));

        assertThat(dispatcher.dispatch()).isZero();

        assertEndedUnrun(run, "connector was paused or deleted", s);
    }

    @Test
    void a_reapplied_definition_ends_its_queued_run_with_a_reason() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = queueFor(s, 0, Instant.now().minusSeconds(5));
        Jdbc.update(adminDs, "re-apply", "UPDATE connector.connector_endpoint "
            + "SET config = jsonb_set(config, '{name}', '\"renamed\"') WHERE id = ?", ps -> ps.setObject(1, s.endpointIds().get(0)));

        assertThat(dispatcher.dispatch()).isZero();

        assertEndedUnrun(run, "definition was re-applied", s);
    }

    @Test
    void a_run_queued_without_a_definition_witness_is_ended_never_started_unverified() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = QueuedRunFixtures.queue(adminDs, s.connectorId(), s.endpointIds().get(0), null, Instant.now().minusSeconds(5));

        assertThat(dispatcher.dispatch()).isZero();

        assertEndedUnrun(run, "without a definition witness", s);
    }

    @Test
    void an_expired_row_is_cancelled_and_a_fresh_one_is_not() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 2);
        UUID stale = queueFor(s, 0, Instant.now().minus(Duration.ofHours(2)));
        UUID fresh = queueFor(s, 1, Instant.now().minusSeconds(5));

        assertThat(dispatcher.sweepExpired(Instant.now(), Duration.ofHours(1))).isEqualTo(1);

        assertEndedUnrun(stale, "expired in the queue", s);
        assertThat(QueuedRunFixtures.row(adminDs, fresh).status()).isEqualTo("Queued");
        assertThat(QueuedRunFixtures.stamp(adminDs, s.endpointIds().get(1)).status())
            .as("the fresh run's endpoint is untouched").isNull();
    }

    /** An attempt that throws (injected through the after-commit hook) must not abort the poll or leak its lock. */
    @Test
    void an_attempt_that_throws_does_not_hold_back_the_rows_behind_it() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 2);
        UUID first = queueFor(s, 0, Instant.now().minusSeconds(60));
        UUID second = queueFor(s, 1, Instant.now().minusSeconds(30));
        AtomicBoolean thrown = new AtomicBoolean();
        dispatcher.afterCommit(() -> {
            if (thrown.compareAndSet(false, true)) throw new IllegalStateException("injected");
        });

        assertThat(dispatcher.dispatch()).as("the poll went on past the attempt that threw").isEqualTo(1);

        assertThat(thrown).isTrue();
        assertThat(settled(second).status()).isEqualTo("Completed");
        assertThat(lockIsFree(s.endpointIds().get(0))).as("the failed attempt gave its lock back").isTrue();
        // What the throw left behind is a Running row with a free lock: exactly what the reaper collects.
        assertThat(QueuedRunFixtures.row(adminDs, first).status()).isEqualTo("Running");
    }

    @Test
    void with_the_flag_off_a_poll_still_drains_what_the_flag_left_queued() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 2);   // one queued row per endpoint (V68)
        UUID run = queueFor(s, 0, Instant.now().minusSeconds(5));
        UUID stale = queueFor(s, 1, Instant.now().minus(Duration.ofHours(3)));      // older than the 1 h max-age: expired, not started

        dispatcher.poll();   // lumnik.run-queue.enabled defaults to false: the queue was switched off with rows in it

        assertThat(QueuedRunFixtures.row(adminDs, stale).status()).as("past max-age: ended").isEqualTo("Cancelled");
        await().atMost(Duration.ofSeconds(60)).until(() -> QueuedRunFixtures.row(adminDs, run).status().equals("Completed"));
        // Nothing is stranded: the endpoint whose queued run expired accepts a new run, and it really runs.
        UUID next = engine.submitRun(s.connectorId(), new RunTrigger.Manual(1L)).get(1);
        await().atMost(Duration.ofSeconds(60)).until(() -> QueuedRunFixtures.row(adminDs, next).status().equals("Completed"));
    }

    @Test
    void with_the_flag_off_and_nothing_queued_a_poll_touches_nothing() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);

        assertThat(dispatcher.dispatch()).isZero();
        dispatcher.poll();

        assertThat(Jdbc.queryOne(adminDs, "runs", "SELECT count(*) FROM connector.connector_run WHERE connector_id = ?",
            ps -> ps.setObject(1, s.connectorId()), rs -> rs.getLong(1)).orElseThrow()).isZero();
    }

    private double cancelled() {
        return registry.counter("lumnik_runs_total", "status", "Cancelled").count();
    }

    @Test
    void an_expired_queued_run_is_counted_as_a_cancelled_run() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        queueFor(s, 0, Instant.now().minus(Duration.ofHours(3)));
        double before = cancelled();

        assertThat(dispatcher.sweepExpired(Instant.now(), Duration.ofHours(1))).isEqualTo(1);

        assertThat(cancelled() - before).isEqualTo(1.0);
    }

    @Test
    void a_queued_run_ended_by_the_start_check_is_counted_as_a_cancelled_run() throws Exception {
        Seeded s = QueuedRunFixtures.csvConnector(connectors, endpoints, utx, 1);
        UUID run = QueuedRunFixtures.queue(adminDs, s.connectorId(), s.endpointIds().get(0), "not-the-hash", Instant.now());
        double before = cancelled();

        dispatcher.dispatch();

        assertThat(QueuedRunFixtures.row(adminDs, run).status()).isEqualTo("Cancelled");
        assertThat(cancelled() - before).isEqualTo(1.0);
    }
}
