package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.RunRowFixtures.Seeded;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InterruptedIOException;
import java.sql.SQLException;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2688: what the defect net serves — a failure that escaped every chunk catch. A chunk's own transaction can fail at
 * commit, after the write's catch has returned, and that failure reaches the run row through this net only: it serves
 * the run's fail-closed sentence, never a library's text.
 */
@QuarkusTest
class DefectNetServedMessageIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ConnectorRunRepository runs;
    @Inject TransactionSynchronizationRegistry transactions;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private RunRowFixtures fixtures;

    @BeforeEach
    void fixtures() {
        fixtures = new RunRowFixtures(connectors, endpoints, runs);
    }

    @Test
    void aFailureAtCommitIsServedAsTheGenericSentence() {
        Supplier<RunStatus> failsAtCommit = () -> QuarkusTransaction.requiringNew().call(() -> {
            transactions.registerInterposedSynchronization(new Synchronization() {
                @Override public void beforeCompletion() {
                    throw new IllegalStateException("flush failed for row SENTINEL-7f3");
                }
                @Override public void afterCompletion(int status) { }
            });
            return (RunStatus) null;
        });

        assertThat(served(failsAtCommit)).isEqualTo(Jdbc.INTERNAL_STEP);
    }

    @Test
    void aSqlCauseUnderAStrangerIsServedAsTheDiagnosticAlone() {
        Supplier<RunStatus> fails = () -> {
            throw new RuntimeException("GET https://reader:SENTINEL-7f3@erp.example failed",
                new SQLException("ERROR: relation \"orders\" does not exist", "42P01"));
        };

        assertThat(served(fails)).isEqualTo("ERROR: relation \"orders\" does not exist");
    }

    /** Runs {@code body} through the defect net, and reads what the run row and the returned status serve. */
    private String served(Supplier<RunStatus> body) {
        Seeded s = fixtures.seed("defect-net-probe", "defect-net-");
        RunStatus status = engine.executeEndpointRunLocked(s.endpoint().getId(), s.runId(), body);

        assertThat(status).isInstanceOf(RunStatus.Failed.class);
        ConnectorRun run = fixtures.persistedRun(s.runId());
        assertThat(run.getStatus()).isEqualTo("Failed");
        String stored = run.getErrorMessage();
        assertThat(((RunStatus.Failed) status).message()).isEqualTo(stored);
        return stored;
    }

    /**
     * A worker interrupted mid-chunk — a cancel, or the hub shutting down — is no hub defect: the generic sentence would
     * say one. The run says what happened (#2688).
     */
    @Test
    void anInterruptedWorkerIsSaidToBeInterrupted() {
        Seeded s = fixtures.seed("defect-net-probe", "defect-net-");
        RunStatus status = engine.executeEndpointRunLocked(s.endpoint().getId(), s.runId(), () -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("socket closed while reading SENTINEL-7f3");
        });
        assertThat(Thread.interrupted()).as("the net hands its caller the flag back").isTrue();

        assertThat(status).isInstanceOf(RunStatus.Failed.class);
        assertThat(fixtures.persistedRun(s.runId()).getErrorMessage()).isEqualTo(RunFailureText.INTERRUPTED);
    }

    /** A library may absorb the flag and throw its own kind of interrupt: the chain says it then. */
    @Test
    void anInterruptTheLibraryAbsorbedIsStillAnInterrupt() {
        Supplier<RunStatus> absorbed = () -> {
            throw new IllegalStateException("read failed", new InterruptedIOException("SENTINEL-7f3"));
        };

        assertThat(served(absorbed)).isEqualTo(RunFailureText.INTERRUPTED);
    }

    /**
     * #2688, code-review: a connector whose type this hub does not hold fails its run as every ending does — the
     * funnel's words, and the connector.run.failed event its watchers wait for.
     */
    @Test
    void anUnknownConnectorTypeFailsTheRunWithItsEvent() {
        Seeded s = fixtures.seed("no-such-type-2688", "unknown-type-");
        RunStatus status = engine.runSyncEndpoint(s.endpoint().getId(), s.runId());

        assertThat(status).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) status).message()).isEqualTo("Unknown connector type: no-such-type-2688");
        assertThat(fixtures.persistedRun(s.runId()).getErrorMessage()).isEqualTo("Unknown connector type: no-such-type-2688");
        int events = Jdbc.queryOne(adminDs, "read the outbox",
                "SELECT count(*) FROM core.event_outbox WHERE event_type = 'connector.run.failed' AND payload->>'run_id' = ?",
                ps -> ps.setString(1, s.runId().toString()),
                rs -> rs.getInt(1))
            .orElseThrow();
        assertThat(events).isEqualTo(1);
    }
}
