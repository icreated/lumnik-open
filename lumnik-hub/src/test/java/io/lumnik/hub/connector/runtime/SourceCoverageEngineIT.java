package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.api.types.RunStart;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.TriggerMode;
import io.lumnik.hub.connector.api.types.WritePerformanceProfile;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.RunRowFixtures.Seeded;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static io.lumnik.hub.connector.runtime.RunRowFixtures.cursorAt;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: a {@code Completed} run stores what its type attests of the source ({@code source_coverage_at}), what an
 * {@code over_time} series counts as observed: never after the run's start, nothing when the type saw nothing new,
 * nothing on any other ending. A type that says nothing attests the run's start.
 */
@QuarkusTest
class SourceCoverageEngineIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ConnectorRunRepository runs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private RunRowFixtures fixtures;

    @BeforeEach
    void fixtures() { fixtures = new RunRowFixtures(connectors, endpoints, runs); }

    private static final Instant DELIVERED = Instant.parse("2026-11-29T23:00:00Z");

    @Test
    void aCompletedRunStoresWhatItsTypeAttests() {
        Seeded s = fixtures.seed("coverage-probe", "coverage-");
        assertThat(run(s, new Probe(start -> Optional.of(DELIVERED)))).isInstanceOf(RunStatus.Completed.class);
        assertThat(attested(s.runId())).isEqualTo(DELIVERED);
    }

    @Test
    void anAttestationAfterTheStartIsStoredAsTheStart() {
        Seeded s = fixtures.seed("coverage-probe", "coverage-");
        assertThat(run(s, new Probe(start -> Optional.of(start.plusSeconds(3600)))))
            .isInstanceOf(RunStatus.Completed.class);
        assertThat(attested(s.runId())).as("the run's start").isEqualTo(started(s.runId()));
    }

    @Test
    void aTypeThatSawNothingNewStoresNothing() {
        Seeded s = fixtures.seed("coverage-probe", "coverage-");
        assertThat(run(s, new Probe(start -> Optional.empty()))).isInstanceOf(RunStatus.Completed.class);
        assertThat(attested(s.runId())).isNull();
    }

    @Test
    void aTypeThatSaysNothingAttestsTheRunsStart() {
        Seeded s = fixtures.seed("coverage-probe", "coverage-");
        assertThat(run(s, new Probe(null))).isInstanceOf(RunStatus.Completed.class);
        assertThat(attested(s.runId())).isEqualTo(started(s.runId()));
    }

    @Test
    void aPartialRunStoresNothing() {
        Seeded s = fixtures.seed("coverage-probe", "coverage-");
        Probe stopsShort = new Probe(start -> Optional.of(DELIVERED));
        stopsShort.script = new ReadResult.EmptyButOpen<>(cursorAt(4200));
        stopsShort.target = "offsets [0: 9000]";
        assertThat(run(s, stopsShort)).isInstanceOf(RunStatus.Partial.class);
        assertThat(attested(s.runId())).isNull();
    }

    private RunStatus run(Seeded s, ConnectorType type) {
        return TenantContext.callAsSystem(() -> engine.runChunks(s.connector(), s.endpoint(), s.runId(), type));
    }

    private Instant attested(UUID run) {
        return column(run, "source_coverage_at");
    }

    private Instant started(UUID run) {
        return column(run, "started_at");
    }

    private Instant column(UUID run, String column) {
        return Jdbc.queryOne(adminDs, "SourceCoverageEngineIT.column", "SELECT " + column
            + " FROM connector.connector_run WHERE id = ?", ps -> ps.setObject(1, run), rs -> Jdbc.instant(rs, 1))
            .orElse(null);
    }

    /** A type whose one chunk ends the stream; {@code attests} null keeps the default. */
    static final class Probe implements ConnectorType {
        final Function<Instant, Optional<Instant>> attests;
        ReadResult<Map<String, Object>> script = new ReadResult.EndOfStream<>(List.of());
        String target;

        Probe(Function<Instant, Optional<Instant>> attests) { this.attests = attests; }

        @Override public String id() { return "coverage-probe"; }
        @Override public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }
        @Override public Set<TriggerMode> supportedTriggerModes() { return Set.of(TriggerMode.MANUAL); }
        @Override public void validateConfig(Map<String, Object> config) { /* nothing to validate */ }

        @Override public RunStart runStart(ConnectorContext ctx, ConnectorCursor cursor) {
            return new RunStart(target == null ? null : () -> target, List.of());
        }

        @Override public ItemReader<Map<String, Object>> reader(ConnectorContext ctx) {
            return (chunkSize, cursor, c) -> script;
        }

        @Override public Optional<Instant> sourceCoverage(RunScope scope, Instant runStart) {
            return attests == null ? ConnectorType.super.sourceCoverage(scope, runStart) : attests.apply(runStart);
        }
    }
}
