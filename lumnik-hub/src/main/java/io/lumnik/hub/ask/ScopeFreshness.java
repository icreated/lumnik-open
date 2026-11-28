package io.lumnik.hub.ask;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.COMPLETED;
import static io.lumnik.hub.connector.domain.ConnectorRunStatus.PARTIAL;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;

/**
 * The freshness dial (P5): when did the rows an answer read last change hands? The signal is the
 * RUN HISTORY — MAX(ended_at) over the completed runs of the connectors that wrote the relations
 * read — never a MAX over million-row mirror tables (no index on _ingested_at; a seq scan per ask
 * would not survive production volume).
 *
 * <p>#2146: the writers are found from the relations read. An Entity may publish a table under a
 * scope its writer does not carry (#2048), and another connector of that scope may write
 * something else: the scope says nothing about who wrote the rows. A view is followed down to the tables beneath it through {@code pg_depend}, as
 * {@code NewWriterScopes} finds an entity's readers, an Entity over another's view included; each
 * table's writers are the tenant's rows of {@code connector.dynamic_table}.
 *
 * <p>Admin datasource (small cross-schema join): the explicit tenant_id filters ARE the guard —
 * same contract as WorkflowObservationStore. Each connector answers with its newest landed run
 * from the head of {@code idx_run_connector_ended} (V63, #907). {@code ended_at IS NOT NULL} keeps
 * MAX's semantics: DESC sorts NULLs first, and a run without an end time dates nothing.
 */
@ApplicationScoped
public class ScopeFreshness {

    static final String SQL =
        "WITH RECURSIVE rel(oid) AS ("
        + " SELECT c.oid FROM unnest(?::text[]) q"
        + " JOIN pg_catalog.pg_namespace n ON n.nspname = split_part(q, '.', 1)"
        + " JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND c.relname = split_part(q, '.', 2)"
        + " UNION"
        + " SELECT d.refobjid FROM rel"
        + " JOIN pg_catalog.pg_rewrite rw ON rw.ev_class = rel.oid"
        + " JOIN pg_catalog.pg_depend d ON d.objid = rw.oid AND d.classid = 'pg_catalog.pg_rewrite'::regclass"
        + "  AND d.refclassid = 'pg_catalog.pg_class'::regclass AND d.deptype = 'n'"
        + " WHERE d.refobjid <> rel.oid"
        + "), writers AS ("
        + " SELECT DISTINCT dt.connector_id FROM rel"
        + " JOIN pg_catalog.pg_class c ON c.oid = rel.oid"
        + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
        + " JOIN connector.dynamic_table dt ON dt.tenant_id = ? AND dt.table_schema = n.nspname AND dt.table_name = c.relname"
        + ") "
        + "SELECT MAX(newest.ended_at) FROM writers w "
        + "JOIN connector.connector c ON c.id = w.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "CROSS JOIN LATERAL (SELECT r.ended_at FROM connector.connector_run r "
        + "WHERE r.tenant_id = ? AND r.connector_id = c.id AND r.status IN ('" + COMPLETED.sqlValue() + "', '" + PARTIAL.sqlValue() + "') "
        + "AND r.ended_at IS NOT NULL ORDER BY r.ended_at DESC LIMIT 1) newest";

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
        if (relations.isEmpty()) return Optional.empty();
        String[] names = relations.toArray(String[]::new);
        try {
            return Jdbc.queryOne(adminDs, "ScopeFreshness.lastLandedRun", SQL, ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("text", names));
                ps.setLong(2, tenantId);   // the writers
                ps.setLong(3, tenantId);   // the connectors
                ps.setLong(4, tenantId);   // the runs
            }, rs -> Jdbc.instant(rs, 1));
        } catch (Exception e) {
            // Freshness must never fail an answer — absent beats broken.
            return Optional.empty();
        }
    }
}
