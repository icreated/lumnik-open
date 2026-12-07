package io.lumnik.hub.ask;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.COMPLETED;
import static io.lumnik.hub.connector.domain.ConnectorRunStatus.PARTIAL;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.RelationWriters;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * The freshness dial (P5): when did the rows an answer read last change hands? The signal is the
 * RUN HISTORY — MAX(ended_at) over the completed runs of the connectors that wrote the relations
 * read — never a MAX over million-row mirror tables (no index on _ingested_at; a seq scan per ask
 * would not survive production volume).
 *
 * <p>#2146: the writers are found from the relations read. An Entity may publish a table under a
 * scope its writer does not carry (#2048), and another connector of that scope may write
 * something else: the scope says nothing about who wrote the rows. {@link RelationWriters} follows
 * a view down to the tables beneath it and finds each table's writers (#2284 made it its own).
 *
 * <p>Admin datasource (small cross-schema join): the explicit tenant_id filters ARE the guard —
 * same contract as WorkflowObservationStore. Each connector answers with its newest landed run
 * from the head of {@code idx_run_connector_ended} (V63, #907). {@code ended_at IS NOT NULL} keeps
 * MAX's semantics: DESC sorts NULLs first, and a run without an end time dates nothing.
 */
@ApplicationScoped
public class ScopeFreshness {

    /** The newest landed run of the writers {@link RelationWriters} found: each connector answers from the head of
     *  {@code idx_run_connector_ended} (V63, #907). */
    static final String SQL =
        "SELECT MAX(newest.ended_at) FROM connector.connector c "
        + "CROSS JOIN LATERAL (SELECT r.ended_at FROM connector.connector_run r "
        + "WHERE r.tenant_id = ? AND r.connector_id = c.id AND r.status IN ('" + COMPLETED.sqlValue() + "', '" + PARTIAL.sqlValue() + "') "
        + "AND r.ended_at IS NOT NULL ORDER BY r.ended_at DESC LIMIT 1) newest "
        + "WHERE c.id = ANY(?::uuid[]) AND c.tenant_id = ?";

    @Inject RelationWriters writers;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** Empty when no relation read has a run that LANDED data (fresh install, one-shot-only) — the caller
     *  surfaces absence, never a fake timestamp. {@code relations} are {@code schema.name}, in the case the
     *  hub created them, as {@link LeakGuard#withSchema} writes a card's table.
     *
     *  <p>Partial counts, and must: such a run wrote everything it read and simply did not read
     *  everything there was. On a topic whose retention keeps overtaking the cursor — the very
     *  condition Partial exists to report — EVERY run ends Partial, and excluding them would print
     *  a stale "data as of" (or nothing) while fresh rows land on every run. */
    public Optional<Instant> lastLandedRun(long tenantId, Collection<String> relations) {
        try {
            UUID[] ids = writers.of(tenantId, relations).stream().map(RelationWriters.Writer::id).toArray(UUID[]::new);
            if (ids.length == 0) return Optional.empty();
            return Jdbc.queryOne(adminDs, "ScopeFreshness.lastLandedRun", SQL, ps -> {
                ps.setLong(1, tenantId);   // the runs
                ps.setArray(2, ps.getConnection().createArrayOf("uuid", ids));
                ps.setLong(3, tenantId);   // the connectors
            }, rs -> Jdbc.instant(rs, 1));
        } catch (Exception e) {
            // Freshness must never fail an answer — absent beats broken.
            return Optional.empty();
        }
    }
}
