package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.run.RunLock;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * {@link ExportScheduler} and {@link ExportRunReaper} over the SFTP destination.
 *
 * <p>The real {@code @Scheduled} tick is live during these tests, so every schedule here is
 * {@code 0 4 1 1 *} (04:00 on 1 January): on the real clock its latest slot is before the export
 * was applied, so the live tick never finds it due. The tests drive {@code tick} at a fixed
 * {@link #NEW_YEAR} instead, whose slot is after the apply.
 */
@QuarkusTest
class ExportRunSchedulingIT extends ExportRunITSupport {

    static final String CRON = "0 4 1 1 *";
    /** One day after {@link #CRON}. */
    static final String NEXT_DAY = "0 4 2 1 *";
    static final Instant SLOT = Instant.parse("2099-01-01T04:00:00Z");
    static final Instant NEW_YEAR = SLOT.plusSeconds(90);

    @Inject ExportScheduler scheduler;
    @Inject ExportRunReaper reaper;

    @BeforeAll
    static void startSftp() throws Exception {
        ExportRunSftpIT.startSftp();
    }

    @AfterAll
    static void stopSftp() {
        ExportRunSftpIT.stopSftp();
    }

    @Override
    String entity() {
        return "ExportRunSchedEntity680";
    }

    @Override
    Map<String, String> secrets() {
        return ExportRunSftpIT.SECRETS;
    }

    @Override
    String destination(String target, boolean wrongCredential) {
        return ExportRunSftpIT.sftpDestination(target, wrongCredential);
    }

    @Override
    byte[] remote(String target) throws Exception {
        return ExportRunSftpIT.sftpRemote(target);
    }

    @Override
    String location(String target) {
        return "/out/" + target;
    }

    @Override
    void assertNoLeftover(String target) {}

    private String applyScheduled(String target, boolean wrongCredential) {
        return applyExport(target, wrongCredential, "", "  schedule: \"" + CRON + "\"");
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** This export's runs as (status, trigger, occurrence, artifact_time), awaited out of Running. */
    private List<String[]> settledRuns(String name) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (true) {
            List<String[]> rows = Jdbc.query(adminDs, "settledRuns " + name,
                "SELECT status, trigger, occurrence, artifact_time, triggered_by, attempt "
              + "FROM connector.export_run WHERE export_name = ?",
                ps -> ps.setString(1, name),
                rs -> new String[] {rs.getString(1), rs.getString(2),
                    instant(rs, 3), instant(rs, 4), rs.getString(5), rs.getString(6)});
            if (rows.stream().noneMatch(r -> r[0].equals(ExportRunStatus.RUNNING.sqlValue())))
                return rows;
            if (System.nanoTime() > deadline) throw new AssertionError("run still Running: " + name);
            Thread.sleep(100);
        }
    }

    private static String instant(ResultSet rs, int i) throws Exception {
        OffsetDateTime t = rs.getObject(i, OffsetDateTime.class);
        return t == null ? null : t.toInstant().toString();
    }

    @Test
    void aDueTickStartsOneScheduledRunThroughTheRunner() throws Exception {
        String prefix = unique("sched");
        String name = applyScheduled(prefix + "-${date}.csv", false);

        scheduler.tick(NEW_YEAR);

        List<String[]> runs = settledRuns(name);
        assertThat(runs).hasSize(1);
        String[] run = runs.getFirst();
        assertThat(run[0]).isEqualTo(ExportRunStatus.COMPLETED.sqlValue());
        assertThat(run[1]).isEqualTo(ExportTrigger.SCHEDULE.sqlValue());
        assertThat(run[2]).isEqualTo(SLOT.toString());
        assertThat(run[3]).isEqualTo(SLOT.toString());
        assertThat(run[4]).isNull();
        assertThat(run[5]).isEqualTo("1");
        // The name resolved against the occurrence, not the wall clock.
        assertThat(remote(prefix + "-2099-01-01.csv")).isNotNull();
    }

    /**
     * #2394: an Export applied again after {@code lm export rm} is a new Export: nothing of the removed one counts against
     * it. The slot the removed one delivered is delivered again — here once the partner took the first file away — and
     * the runs door shows that run only.
     */
    @Test
    void aSlotTheRemovedExportDeliveredIsDeliveredAgainByTheExportAppliedUnderItsName() throws Exception {
        String prefix = unique("again");
        String name = applyScheduled(prefix + "-${date}.csv", false);
        scheduler.tick(NEW_YEAR);
        assertThat(settledRuns(name)).singleElement()
            .satisfies(r -> assertThat(r[0]).isEqualTo(ExportRunStatus.COMPLETED.sqlValue()));
        given().headers(TestIdentity.tenantAndUser(TENANT)).delete("/api/exports/" + name).then().statusCode(204);
        try (SftpTestHelper h = ExportRunSftpIT.helper()) {
            h.remove("/out/" + prefix + "-2099-01-01.csv");
        }
        reapply(name, prefix + "-${date}.csv", false, "  schedule: \"" + CRON + "\"");

        assertThat(scheduler.tick(NEW_YEAR)).as("the slot is owed again").isEqualTo(1);

        assertThat(settledRuns(name)).hasSize(2)
            .allSatisfy(r -> assertThat(r[0]).isEqualTo(ExportRunStatus.COMPLETED.sqlValue()));
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/" + name + "/runs").then()
            .statusCode(200).body("size()", equalTo(1)).body("[0].status", equalTo("Completed"));
        assertThat(remote(prefix + "-2099-01-01.csv")).isNotNull();
    }

    @Test
    void twoConcurrentTicksClaimTheOccurrenceOnce() throws Exception {
        String name = applyScheduled(unique("race") + "-${date}.csv", false);

        CountDownLatch go = new CountDownLatch(1);
        Callable<Integer> tick = () -> {
            go.await();
            return scheduler.tick(NEW_YEAR);
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = pool.submit(tick);
            Future<Integer> b = pool.submit(tick);
            go.countDown();
            a.get();
            b.get();
        } finally {
            pool.shutdownNow();
        }

        assertThat(settledRuns(name)).hasSize(1);
    }

    @Test
    void aFailedOccurrenceIsNotRetriedByTheNextTick() throws Exception {
        String name = applyScheduled(unique("failing") + ".csv", true);

        scheduler.tick(NEW_YEAR);
        List<String[]> first = settledRuns(name);
        assertThat(first).hasSize(1);
        assertThat(first.getFirst()[0]).isEqualTo(ExportRunStatus.FAILED.sqlValue());

        scheduler.tick(NEW_YEAR.plusSeconds(60));

        assertThat(settledRuns(name)).hasSize(1);
    }

    /**
     * #897: a due slot that finds every scheduled-run permit taken starts nothing and writes nothing,
     * so it is still due on the next tick, which delivers that same occurrence.
     */
    @Test
    void aDueSlotWithNoFreeRunPermitStaysDueForTheNextTick() throws Exception {
        String prefix = unique("bounded");
        String name = applyScheduled(prefix + "-${date}.csv", false);
        Semaphore permits = scheduler.runPermits();
        int held = permits.drainPermits();
        try {
            scheduler.tick(NEW_YEAR);
            assertThat(runRows(name)).as("no permit, no row: the occurrence stays unclaimed").isZero();
        } finally {
            permits.release(held);
        }

        scheduler.tick(NEW_YEAR.plusSeconds(60));

        List<String[]> runs = settledRuns(name);
        assertThat(runs).hasSize(1);
        assertThat(runs.getFirst()[0]).isEqualTo(ExportRunStatus.COMPLETED.sqlValue());
        assertThat(runs.getFirst()[2]).as("the same occurrence, not a later one").isEqualTo(SLOT.toString());
        assertThat(remote(prefix + "-2099-01-01.csv")).isNotNull();
        // The worker hands its permit back right after the terminal write settledRuns waited for.
        // At least: the live tick may have had a run of its own in flight when the permits were drained.
        // Awaitility named in full: ExportRunITSupport has an await(name, launch) of its own.
        Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
            assertThat(permits.availablePermits()).as("every permit came back").isGreaterThanOrEqualTo(held));
    }

    @Test
    void aSlotBeforeTheExportExistedStartsNothing() throws Exception {
        String name = applyScheduled(unique("late") + ".csv", false);

        // On the real clock the latest 1-January slot predates this export's schedule.
        scheduler.tick(Instant.now());

        assertThat(runRows(name)).isZero();
    }

    /**
     * #2868: a schedule given to an Export that had none, or changed, starts from the apply. The slot already past is not
     * owed: moved from 04:00 to 05:00 in the afternoon, the partner must not get a second file of the day.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "  schedule: \"" + CRON + "\""})
    void aScheduleChangedOrPutBackWaitsForItsNextSlot(String before) throws Exception {
        String target = unique("moved") + ".csv";
        String name = applyExport(target, false, "", before);
        appliedLongAgo(name);

        reapply(name, target, false, "  schedule: \"" + NEXT_DAY + "\"");
        scheduler.tick(Instant.now());

        assertThat(settledRuns(name)).as("the slot past when the schedule changed").isEmpty();
        scheduler.tick(NEW_YEAR.plus(Duration.ofDays(1)));
        assertThat(settledRuns(name)).as("the next slot").singleElement()
            .satisfies(r -> assertThat(r[2]).isEqualTo(SLOT.plus(Duration.ofDays(1)).toString()));
    }

    /**
     * #2940 review: the tick lists the slots, then starts them. An apply in between changes what is owed: the claim asks
     * the schedule stored then, and the slot of the one before starts nothing.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "  schedule: \"" + NEXT_DAY + "\""})
    void aSlotListedBeforeItsScheduleChangedStartsNothing(String after) throws Exception {
        String target = unique("between") + ".csv";
        String name = applyScheduled(target, false);

        reapply(name, target, false, after);

        assertThat(startListed(name)).isInstanceOf(StartResult.Changed.class);
        assertThat(runRows(name)).isZero();
        try (RunLock free = RunLock.tryAcquire(adminDs, exportId(name))) {
            assertThat(free).as("nothing holds the Export").isNotNull();
        }
    }

    /** The same slot in the new schedule too: given after it, the schedule does not owe it. */
    @Test
    void aSlotListedBeforeItsScheduleWasGivenAgainStartsNothing() throws Exception {
        String name = applyScheduled(unique("given") + ".csv", false);
        Jdbc.update(adminDs, "given again " + name, "UPDATE connector.export_manifest SET scheduled_since = ? WHERE name = ?",
            ps -> {
                ps.setObject(1, SLOT.plusSeconds(1).atOffset(ZoneOffset.UTC));
                ps.setString(2, name);
            });

        assertThat(startListed(name)).isInstanceOf(StartResult.Changed.class);
        assertThat(runRows(name)).isZero();
    }

    /** A retry sends again what its original sent: the schedule may be gone since. */
    @Test
    void aFailedSlotIsRetriedAfterItsScheduleIsRemoved() throws Exception {
        String target = unique("retried") + ".csv";
        String name = applyScheduled(target, true);
        scheduler.tick(NEW_YEAR);
        assertThat(settledRuns(name)).singleElement()
            .satisfies(r -> assertThat(r[0]).isEqualTo(ExportRunStatus.FAILED.sqlValue()));
        UUID failed = Jdbc.queryOne(adminDs, "failed " + name, "SELECT id FROM connector.export_run WHERE export_name = ?",
            ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();

        reapply(name, target, false, "");
        given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + name + "/runs/" + failed + "/retry")
            .then().statusCode(202);

        assertThat(settledRuns(name)).hasSize(2)
            .anySatisfy(r -> assertThat(r[0]).isEqualTo(ExportRunStatus.COMPLETED.sqlValue()));
    }

    /**
     * #2940 review: a schedule counts from the moment its row is written, not from the start of an apply that waited. Begun
     * at 04:59:59 and served after 05:00, it owed the 05:00 slot.
     */
    @Test
    void aSlotThatPassesWhileAnApplyWaitsForTheExportIsNotOwed() throws Exception {
        String target = unique("waited") + ".csv";
        String name = applyScheduled(target, false);

        Instant slot = passedWhileWaiting(
            held -> Jdbc.update(held, "hold " + name, "UPDATE connector.export_manifest SET updated_at = updated_at "
                + "WHERE name = ?", ps -> ps.setString(1, name)),
            () -> reapply(name, target, false, "  schedule: \"" + NEXT_DAY + "\""));

        assertThat(since(name)).isAfter(slot);
    }

    /** The same for an Export applied for the first time, which waits on its Entity's own apply. */
    @Test
    void aSlotThatPassesWhileAFirstApplyWaitsIsNotOwed() throws Exception {
        AtomicReference<String> name = new AtomicReference<>();

        Instant slot = passedWhileWaiting(
            held -> EntityDefinitionLock.exclusive(held, entity().toLowerCase(Locale.ROOT)),
            () -> name.set(applyScheduled(unique("first") + ".csv", false)));

        assertThat(since(name.get())).isAfter(slot);
    }

    /** An instant that passes while {@code apply} waits on what {@code hold} locks, on the database's clock. */
    private Instant passedWhileWaiting(Jdbc.TxBody hold, Runnable apply) throws Exception {
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            hold.run(held);
            CompletableFuture<Void> applied = CompletableFuture.runAsync(apply, TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, held);
            Instant slot = Jdbc.queryOne(adminDs, "clock", "SELECT clock_timestamp()", ps -> { }, rs -> Jdbc.instant(rs, 1))
                .orElseThrow();
            held.commit();
            applied.get(30, TimeUnit.SECONDS);
            return slot;
        }
    }

    private Instant since(String name) {
        return Jdbc.queryOne(adminDs, "since " + name, "SELECT scheduled_since FROM connector.export_manifest WHERE name = ?",
            ps -> ps.setString(1, name), rs -> Jdbc.instant(rs, 1)).orElseThrow();
    }

    /** What the tick asks for once it has listed {@link #SLOT}. */
    private StartResult startListed(String name) {
        return runner.launch(new ExportRunRequest(TENANT, name, new RunCause.Scheduled(SLOT), null, SLOT, 1, null)).result();
    }

    /** #2868: the same manifest applied again leaves a slot owed before the apply owed. */
    @Test
    void anIdenticalApplyKeepsTheSlotAlreadyOwed() throws Exception {
        String target = unique("same") + ".csv";
        String name = applyScheduled(target, false);
        Instant past = appliedLongAgo(name);

        reapply(name, target, false, "  schedule: \"" + CRON + "\"");

        assertThat(scheduler.scheduled()).filteredOn(e -> e.name().equals(name)).singleElement()
            .satisfies(e -> assertThat(e.since()).isEqualTo(past));
    }

    /**
     * As if the Export had been applied one minute after {@link #CRON}'s latest slot: {@link #NEXT_DAY}'s latest slot came
     * after that, and the live tick owes nothing meanwhile.
     */
    private Instant appliedLongAgo(String name) {
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        ZonedDateTime slot = now.withMonth(1).withDayOfMonth(1).withHour(4).truncatedTo(ChronoUnit.HOURS);
        Instant at = (slot.isAfter(now) ? slot.minusYears(1) : slot).plusMinutes(1).toInstant();
        Jdbc.update(adminDs, "appliedLongAgo " + name,
            "UPDATE connector.export_manifest SET created_at = ?, scheduled_since = ? WHERE name = ?", ps -> {
                ps.setObject(1, at.atOffset(ZoneOffset.UTC));
                ps.setObject(2, at.atOffset(ZoneOffset.UTC));
                ps.setString(3, name);
            });
        return at;
    }

    @Test
    void theReaperFailsAnAbandonedRunAndLeavesALockedOne() throws Exception {
        String abandoned = applyExport(unique("abandoned") + ".csv", false);
        String alive = applyExport(unique("alive") + ".csv", false);
        // Older than the test profile's tick grace, so the tick form looks at both.
        Instant old = Instant.now().minus(Duration.ofMinutes(10));
        UUID abandonedRun = insertRunning(abandoned, old);
        UUID aliveRun = insertRunning(alive, old);

        try (RunLock held = RunLock.tryAcquire(adminDs, exportId(alive))) {
            assertThat(held).isNotNull();
            reaper.reapOnTick();

            assertThat(status(abandonedRun)).containsExactly(
                ExportRunStatus.FAILED.sqlValue(), ExportFailureCode.INTERRUPTED.sqlValue());
            assertThat(status(aliveRun)).containsExactly(ExportRunStatus.RUNNING.sqlValue(), null);
        }
        reaper.reapOnTick();
        assertThat(status(aliveRun)).containsExactly(
            ExportRunStatus.FAILED.sqlValue(), ExportFailureCode.INTERRUPTED.sqlValue());
    }

    /** A bare Running row, as a hub that died mid-run leaves it: no lock held by anyone. */
    private UUID insertRunning(String name, Instant startedAt) {
        UUID exportId = exportId(name);
        return Jdbc.queryOne(adminDs, "insertRunning " + name,
            "INSERT INTO connector.export_run (tenant_id, export_id, export_name, scope, "
          + "entity_name, destination_kind, manifest_sha256, trigger, artifact_time, status, "
          + "started_at) VALUES (?, ?, ?, 'sales', ?, 'sftp', 'x', 'manual', ?, 'Running', ?) "
          + "RETURNING id",
            ps -> {
                ps.setLong(1, TENANT);
                ps.setObject(2, exportId);
                ps.setString(3, name);
                ps.setString(4, entity());
                ps.setObject(5, startedAt.atOffset(ZoneOffset.UTC));
                ps.setObject(6, startedAt.atOffset(ZoneOffset.UTC));
            },
            rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private String[] status(UUID runId) {
        return Jdbc.queryOne(adminDs, "status " + runId,
            "SELECT status, failure_code FROM connector.export_run WHERE id = ?",
            ps -> ps.setObject(1, runId),
            rs -> new String[] {rs.getString(1), rs.getString(2)}).orElseThrow();
    }

    /** #2869: a paused tenant's schedule starts nothing, and the slot it missed is not made up when it comes back. */
    @Test
    void aPausedTenantsSlotIsNotStartedNorMadeUp() throws Exception {
        String name = applyScheduled(unique("paused") + ".csv", false);
        appliedLongAgo(name);
        TenantPause.pause(adminDs, TENANT);
        try {
            scheduler.tick(NEW_YEAR);
            assertThat(runRows(name)).as("due, and paused").isZero();
            TenantPause.resume(adminDs, TENANT);
            assertThat(scheduler.scheduled()).filteredOn(e -> e.name().equals(name)).singleElement()
                .satisfies(e -> assertThat(e.since()).as("counted from the return").isAfter(Instant.now().minusSeconds(60)));
            scheduler.tick(NEW_YEAR);
            assertThat(settledRuns(name)).as("the next slot").hasSize(1);
        } finally {
            TenantPause.forget(adminDs, TENANT);
        }
    }

    /** #2942 review: the pause may come after the tick listed the slot; and a quick return owes no slot from before it. */
    @Test
    void aSlotListedBeforeItsTenantWasPausedStartsNothing() throws Exception {
        String name = applyScheduled(unique("pausing") + ".csv", false);
        TenantPause.pause(adminDs, TENANT);
        try {
            assertThat(startListed(name)).as("paused").isInstanceOf(StartResult.Changed.class);
            Jdbc.update(adminDs, "back after the slot", "UPDATE identity.tenant SET archived_at = NULL, resumed_at = ? WHERE id = ?",
                ps -> {
                    ps.setObject(1, SLOT.plusSeconds(1).atOffset(ZoneOffset.UTC));
                    ps.setLong(2, TENANT);
                });
            assertThat(startListed(name)).as("back, after the slot").isInstanceOf(StartResult.Changed.class);
            assertThat(runRows(name)).isZero();
            TenantPause.resume(adminDs, TENANT);
            assertThat(startListed(name)).as("back, before the slot").isInstanceOf(StartResult.Started.class);
            assertThat(settledRuns(name)).hasSize(1);
        } finally {
            TenantPause.forget(adminDs, TENANT);
        }
    }
}
