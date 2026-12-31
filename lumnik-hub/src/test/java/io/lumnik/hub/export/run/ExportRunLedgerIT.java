package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.MetricRead;
import io.lumnik.hub.export.SnapshotStats;
import io.lumnik.hub.export.destination.PublishedArtifact;
import io.lumnik.hub.export.run.ExportRunLedger.AlreadyRunning;
import io.lumnik.hub.export.run.ExportRunLedger.Claim;
import io.lumnik.hub.export.run.ExportRunLedger.Claimed;
import io.lumnik.hub.export.run.ExportRunLedger.NewRun;
import io.lumnik.hub.export.run.ExportRunLedger.OccurrenceTaken;
import io.lumnik.hub.export.run.ExportRunLedger.RetrySeed;
import io.lumnik.hub.scheduler.TenantScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * The ledger's guarantees are database guarantees: the unique indexes decide claims and the
 * V54 CHECKs refuse half-written rows. Each test uses its own export name so runs never collide
 * across tests sharing the DevServices database.
 */
@QuarkusTest
class ExportRunLedgerIT {

    static final long TENANT = 1L;
    /** Far off: the live tick owes no slot of {@link #CRON} from before the test. */
    static final Instant OCCURRENCE = Instant.parse("2099-09-24T04:00:00Z");
    static final String CRON = "0 4 24 9 *";

    @Inject ExportRunLedger ledger;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    static <T> T inTenant(long tenant, Supplier<T> work) {
        return TenantScope.get(tenant, () -> QuarkusTransaction.requiringNew().call(work::get));
    }

    /** A manual run of the Export {@code export} (#2394: a run is claimed only for an Export stored under its id). */
    static NewRun manual(UUID export, long tenant, String name) {
        return new NewRun(tenant, export, name, "sales", "Customer", "sftp",
            "ab".repeat(32), ExportTrigger.MANUAL, 7L, null, Instant.now(), 1, null);
    }

    NewRun manual(long tenant, String name) {
        return manual(StoredExports.stored(adminDs, tenant, name).id(), tenant, name);
    }

    /** The Export {@code name} as stored: what the ledger's reads are asked about. */
    ExportManifestStore.Row row(String name) {
        return StoredExports.row(adminDs, TENANT, name);
    }

    NewRun scheduled(String name, int attempt) {
        ExportManifestStore.Row stored = StoredExports.stored(adminDs, TENANT, name);
        Jdbc.update(adminDs, "schedule " + name, "UPDATE connector.export_manifest SET schedule = ? WHERE id = ?", ps -> {
            ps.setString(1, CRON);
            ps.setObject(2, stored.id());
        });
        return new NewRun(TENANT, stored.id(), name, "sales", "Customer", "sftp",
            "ab".repeat(32), ExportTrigger.SCHEDULE, null, OCCURRENCE, OCCURRENCE, attempt, null);
    }

    static final SnapshotStats STATS = new SnapshotStats(3, 42, "cd".repeat(32));
    static final PublishedArtifact ARTIFACT = new PublishedArtifact("sftp", "/out/c.csv", null, null);

    UUID claimed(Claim c) {
        assertThat(c).isInstanceOf(Claimed.class);
        return ((Claimed) c).runId();
    }

    /** #2288: a run that wrote a joined metric's values keeps which result it read, as its view shows it. */
    @Test
    void aCompletedRunKeepsTheResultsItRead() {
        UUID run = claimed(inTenant(TENANT, () -> ledger.claim(manual(TENANT, "ledger-read"), false)));
        MetricRead read = new MetricRead("open_by_customer", 12, 1, Instant.parse("2026-12-05T09:28:15.155782Z"));
        inTenant(TENANT, () -> ledger.complete(run, Instant.now(), new SnapshotStats(3, 42, "cd".repeat(32),
            List.of(read)), ARTIFACT, null, null));
        assertThat(inTenant(TENANT, () -> ledger.find(row("ledger-read"), run)).orElseThrow().metricsRead())
            .containsExactly(read);
    }

    /**
     * #2396: a run starts when it is claimed, not when its claim's transaction began. The entry drainer opens that
     * transaction, then waits on the Export's row and its run lock: a start taken from the transaction preceded the end
     * of the run it waited for.
     */
    @Test
    void aRunClaimedLateInItsTransactionStartsAtItsClaim() throws Exception {
        Instant[] span = writtenLateInItsTransaction(c -> claimed(ExportRunLedger.claim(c, manual(TENANT,
            "ledger-late-claim"), false)));
        assertThat(span[1]).as("running: not ended").isNull();
    }

    /** The same for a delivery that fails before it starts, written in the drainer's claim transaction: a zero span. */
    @Test
    void aRunFailedLateInItsTransactionSpansItsInsert() throws Exception {
        Instant[] span = writtenLateInItsTransaction(c -> ExportRunLedger.insertFailed(c, manual(TENANT,
            "ledger-late-failed"), ExportFailureCode.DEFINITION, "its subscription no longer holds"));
        assertThat(span[1]).as("a zero span").isEqualTo(span[0]);
    }

    /**
     * {@code write} run 200 ms into its transaction, as the drainer writes after waiting on the Export's row and run lock;
     * its run's start must be the write's instant. Returns the run's start and end; the transaction is rolled back.
     */
    private Instant[] writtenLateInItsTransaction(Function<Connection, UUID> write) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try {
                Instant began = Jdbc.queryOne(c, "begin", "SELECT now()", ps -> { },
                    rs -> rs.getObject(1, OffsetDateTime.class).toInstant()).orElseThrow();
                Thread.sleep(200);
                Instant beforeWrite = Instant.now().truncatedTo(ChronoUnit.MICROS);
                assertThat(began).as("the transaction began well before the write, or this proves nothing")
                    .isBefore(beforeWrite.minusMillis(100));
                UUID run = write.apply(c);
                Instant[] span = Jdbc.queryOne(c, "span", "SELECT started_at, ended_at FROM connector.export_run WHERE id = ?",
                    ps -> ps.setObject(1, run), rs -> new Instant[] {instant(rs.getObject(1, OffsetDateTime.class)),
                        instant(rs.getObject(2, OffsetDateTime.class))}).orElseThrow();
                assertThat(span[0]).as("the write's instant, not its transaction's").isAfterOrEqualTo(beforeWrite);
                return span;
            } finally {
                c.rollback();
            }
        }
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    @Test
    void aSecondClaimWhileOneIsInFlightPointsAtTheRunningOne() {
        UUID first = claimed(inTenant(TENANT, () -> ledger.claim(manual(TENANT, "ledger-inflight"), false)));
        Claim second = inTenant(TENANT, () -> ledger.claim(manual(TENANT, "ledger-inflight"), false));
        assertThat(second).isEqualTo(new AlreadyRunning(first));
    }

    @Test
    void theSameOccurrenceAndAttemptIsClaimedOnce() {
        UUID first = claimed(inTenant(TENANT, () -> ledger.claim(scheduled("ledger-occ", 1), false)));
        inTenant(TENANT, () -> ledger.fail(first, Instant.now(), ExportFailureCode.PUBLICATION, "down"));
        assertThat(inTenant(TENANT, () -> ledger.claim(scheduled("ledger-occ", 1), false)))
            .isInstanceOf(OccurrenceTaken.class);
    }

    @Test
    void anOccurrenceIsDeliveredAtMostOnce() {
        UUID first = claimed(inTenant(TENANT, () -> ledger.claim(scheduled("ledger-once", 1), false)));
        assertThat(inTenant(TENANT, () -> ledger.complete(first, Instant.now(), STATS, ARTIFACT, null, null))).isTrue();
        // A retry (attempt 2) of a delivered occurrence is refused at claim time, not at complete.
        assertThat(inTenant(TENANT, () -> ledger.claim(scheduled("ledger-once", 2), false)))
            .isInstanceOf(OccurrenceTaken.class);
    }

    @Test
    void aRetryCountsAttemptsOverItsWholeLineage() {
        String name = "ledger-lineage";
        UUID first = claimed(inTenant(TENANT, () -> ledger.claim(manual(TENANT, name), false)));
        inTenant(TENANT, () -> ledger.fail(first, Instant.now(), ExportFailureCode.PUBLICATION, "x"));
        UUID second = claimed(inTenant(TENANT, () -> ledger.claim(retry(name, 2, first), false)));
        inTenant(TENANT, () -> ledger.fail(second, Instant.now(), ExportFailureCode.PUBLICATION, "x"));
        UUID third = claimed(inTenant(TENANT, () -> ledger.claim(retry(name, 3, second), false)));

        // Retrying any member of the lineage, even the first, goes one past its highest attempt.
        RetrySeed seed = inTenant(TENANT, () -> ledger.retrySeed(row(name), first)).orElseThrow();
        assertThat(seed.nextAttempt()).isEqualTo(4);
        assertThat(seed.status()).isEqualTo(ExportRunStatus.FAILED);
        inTenant(TENANT, () -> ledger.complete(third, Instant.now(), STATS, ARTIFACT, null, null));
        assertThat(inTenant(TENANT, () -> ledger.retrySeed(row(name), third)).orElseThrow().status())
            .isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(rootOf(second)).isEqualTo(first);
        assertThat(rootOf(third)).isEqualTo(first);
        assertThat(rootOf(first)).isNull();
    }

    NewRun retry(String name, int attempt, UUID retryOf) {
        return new NewRun(TENANT, StoredExports.stored(adminDs, TENANT, name).id(), name, "sales", "Customer", "sftp",
            "ab".repeat(32), ExportTrigger.MANUAL, 7L, null, Instant.now(), attempt, retryOf);
    }

    /** The run's root_run_id; null for a lineage root. The row itself must exist. */
    private UUID rootOf(UUID run) {
        return Jdbc.queryOne(adminDs, "rootOf " + run,
                "SELECT root_run_id FROM connector.export_run WHERE id = ?",
                ps -> ps.setObject(1, run),
                rs -> Optional.ofNullable(rs.getObject(1, UUID.class)))
            .orElseThrow(() -> new AssertionError("no export_run row " + run))
            .orElse(null);
    }

    @Test
    void completeAfterFailMovesNothing() {
        UUID run = claimed(inTenant(TENANT, () -> ledger.claim(manual(TENANT, "ledger-late"), false)));
        assertThat(inTenant(TENANT, () -> ledger.fail(run, Instant.now(), ExportFailureCode.INTERRUPTED, "reaped"))).isTrue();
        assertThat(inTenant(TENANT, () -> ledger.complete(run, Instant.now(), STATS, ARTIFACT, null, null))).isFalse();

        ExportRunView after = inTenant(TENANT, () -> ledger.find(row("ledger-late"), run)).orElseThrow();
        assertThat(after.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(after.failureCode()).isEqualTo(ExportFailureCode.INTERRUPTED);
        assertThat(after.sha256()).isNull();
        assertThat(inTenant(TENANT, () -> ledger.list(row("ledger-late"), 50)))
            .extracting(ExportRunView::id).containsExactly(run);
    }

    @Test
    void theDatabaseRefusesACompletedWithoutReceiptAndAnUnknownStatus() {
        UUID run = claimed(inTenant(TENANT, () -> ledger.claim(manual(TENANT, "ledger-check"), false)));
        assertThatThrownBy(() -> rawUpdate(
                "UPDATE connector.export_run SET status = ?, ended_at = now() WHERE id = ?",
                ExportRunStatus.COMPLETED.sqlValue(), run))
            .isInstanceOf(RuntimeException.class).hasCauseInstanceOf(SQLException.class)
            .hasMessageContaining("SQLSTATE 23514"); // check_violation
        assertThatThrownBy(() -> rawUpdate(
                "UPDATE connector.export_run SET status = ?, ended_at = now() WHERE id = ?",
                "Delivered", run))
            .isInstanceOf(RuntimeException.class).hasCauseInstanceOf(SQLException.class)
            .hasMessageContaining("SQLSTATE 23514"); // check_violation
    }

    @Test
    void listIsNewestFirst() {
        UUID a = claimed(inTenant(TENANT, () -> ledger.claim(manual(TENANT, "ledger-order"), false)));
        inTenant(TENANT, () -> ledger.fail(a, Instant.now(), ExportFailureCode.GENERATION, "x"));
        UUID b = claimed(inTenant(TENANT, () -> ledger.claim(manual(TENANT, "ledger-order"), false)));
        assertThat(inTenant(TENANT, () -> ledger.list(row("ledger-order"), 50)))
            .extracting(ExportRunView::id).containsExactly(b, a);
        assertThat(inTenant(TENANT, () -> ledger.find(row("ledger-order"), b)).orElseThrow().startedAt())
            .isCloseTo(Instant.now(), within(1, ChronoUnit.MINUTES));
    }

    private void rawUpdate(String sql, String status, UUID id) {
        Jdbc.update(adminDs, "rawUpdate " + id, sql, ps -> {
            ps.setString(1, status);
            ps.setObject(2, id);
        });
    }
}
