package io.lumnik.hub.export;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.export.run.ExportObligations;
import io.lumnik.hub.export.run.ExportQueueHold;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.hibernate.Session;

import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Tenant-bound kind:Export manifests. Unlike SavedViewStore/AppRegistrationStore (deployment-
 * global, admin datasource), this table carries a real tenant_id + RLS, so every method runs on
 * the request's own JTA-enlisted connection (via Session.doReturningWork) instead of a fresh
 * admin one — the connection TenantConnectionInterceptor already stamped with
 * SET LOCAL app.current_tenant for this transaction.
 *
 * <p><b>The closer sibling is WorkflowManifestStore</b> (core.workflow_manifest, V32), not
 * SavedViewStore: it is tenant-bound too, with the same ScopeGuardedUpsert + findScope(tenantId,
 * name) + ON CONFLICT (tenant_id, name) shape, over a table that also declares RLS. It reaches
 * that table through the ADMIN datasource with an explicit tenant_id in every WHERE — which means
 * RLS is bypassed and the tenant filter is a thing each query must remember. This store diverges
 * deliberately: running the scope-guarded statement on the request's own RLS-enforced connection
 * makes tenant isolation a property of the connection rather than of the SQL, so the same
 * statement the scope guard re-asks atomically is the one the database is enforcing the tenant on.
 * ExportManifestTenantIsolationIT is what turns that into a proven guarantee rather than a claim —
 * a test WorkflowManifestStore's approach cannot have at all, since under BYPASSRLS there is
 * nothing left for such a test to measure.
 *
 * <p>Every method is {@code @Transactional(MANDATORY)}: the invariant used to be prose, and a
 * violation failed misleadingly rather than loudly — with no transaction, SET LOCAL never fires,
 * the RLS policy's NULLIF guard turns the empty GUC into NULL, and the upsert writes zero rows
 * (read back as a scope refusal) while the reads come back empty (read back as a 404). MANDATORY
 * turns that silent mis-diagnosis into a TransactionRequiredException at the call site.
 */
@ApplicationScoped
public class ExportManifestStore {

    /**
     * {@code id} survives re-applies (the upsert keeps the row), so it keys RunLock and export_run. {@code onWorkflow},
     * {@code onEntry} and {@code onXact} are its {@code spec.on} (#2233), null for a cron or a hand-run Export:
     * {@code onXact} is the apply's transaction id, the position from which the subscription's facts are owed.
     * {@code sourceDecisions} are the Processes of an Export of decisions (#2294), null for any other source.
     */
    public record Row(UUID id, long tenantId, String name, String scope, String entityName,
                       String destinationKind, String schedule, String yaml,
                       Instant createdAt, String onWorkflow, String onEntry, Long onXact, String sourceMetric,
                       String onMetric, List<String> sourceDecisions) {

        /** The subscription, null when the Export has none. */
        public ExportManifest.On on() {
            return onWorkflow == null ? null : new ExportManifest.On(onWorkflow, onEntry);
        }
    }

    public record Summary(String name, String scope, String entityName, String destinationKind,
                           String schedule, String onWorkflow, String onEntry, String sourceMetric,
                           String onMetric, List<String> sourceDecisions) {

        public ExportManifest.On on() {
            return onWorkflow == null ? null : new ExportManifest.On(onWorkflow, onEntry);
        }
    }

    private static final String ROW_COLUMNS = "id, tenant_id, name, scope, entity_name, destination_kind, schedule, "
        + "yaml_text, created_at, on_workflow, on_entry, on_xact, source_metric, on_metric, source_decisions";

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getString(8), Jdbc.instant(rs, 9), rs.getString(10),
            rs.getString(11), (Long) rs.getObject(12), rs.getString(13), rs.getString(14), processes(rs, 15));
    }

    /** {@code source_decisions} at {@code col}: null for an Export of another source, never an empty list. */
    private static List<String> processes(ResultSet rs, int col) throws SQLException {
        Array array = rs.getArray(col);
        return array == null ? null : List.of((String[]) array.getArray());
    }

    @Inject EntityManager em;

    private Session session() {
        return em.unwrap(Session.class);
    }

    /**
     * Upsert this export, refusing to overwrite a name the caller's grants do not reach — same
     * scope-guarded shape SavedViewStore.upsert uses. tenant_id is bound explicitly (never
     * inferred from the conflict target) and the conflict target names (tenant_id, name)
     * explicitly, matching the table's real uniqueness. Because RLS already restricts which row a
     * same-name conflict can even reach to the caller's own tenant, cross-tenant collision cannot
     * happen structurally — this guard only has to defend the same-tenant, different-scope
     * re-homing race ScopeGuardedUpsert exists for.
     *
     * <p>{@code name} is lowercased here, not merely trusted to already be lowercase —
     * {@code ExportApplyResource} normalizes before calling this, but {@link #find}/
     * {@link #findScope} do the same on read, so a caller of {@code GET /api/exports/{name}} who
     * types the manifest's original casing still resolves the row. Same belt-and-braces posture
     * {@code SavedViewStore} already uses; the store owns the normalization, not each caller.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public ScopeGuardedUpsert upsert(long tenantId, String name, String scope, String entityName,
                                      String destinationKind, String schedule, String yaml,
                                      Set<String> callerScopes) {
        return upsert(tenantId, name, scope, entityName, null, null, destinationKind, schedule, null, null, yaml,
            callerScopes);
    }

    /**
     * {@link #upsert(long, String, String, String, String, String, String, Set)} with the Export's {@code spec.on}: a
     * Workflow entry (#2233) or its metric's publication, {@code onMetric} (#2243). {@code on_xact} is this
     * transaction's id when the subscription is new or changed, and is kept by an identical re-apply: a fact or a
     * publication is owed when its event comes after it in the order consumers read, never by a clock.
     * {@code sourceDecisions} are the Processes of an Export of decisions (#2294), null for any other source.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public ScopeGuardedUpsert upsert(long tenantId, String name, String scope, String entityName,
                                      String sourceMetric, List<String> sourceDecisions,
                                      String destinationKind, String schedule,
                                      ExportManifest.On on, String onMetric, String yaml,
                                      Set<String> callerScopes) {
        String key = name.toLowerCase(Locale.ROOT);
        return session().doReturningWork(conn -> ScopeGuardedUpsert.of(Jdbc.update(conn,
                "ExportManifestStore.upsert",
                "INSERT INTO connector.export_manifest "
              + "(tenant_id, name, scope, entity_name, destination_kind, schedule, yaml_text, on_workflow, on_entry, "
              + "on_xact, source_metric, on_metric, source_decisions) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, "
              + "CASE WHEN ?::text IS NULL THEN NULL ELSE pg_current_xact_id()::text::bigint END, ?, ?, ?) "
              + "ON CONFLICT (tenant_id, name) DO UPDATE SET "
              + "scope = excluded.scope, entity_name = excluded.entity_name, "
              + "destination_kind = excluded.destination_kind, schedule = excluded.schedule, "
              + "yaml_text = excluded.yaml_text, on_workflow = excluded.on_workflow, on_entry = excluded.on_entry, "
              + "on_xact = CASE WHEN connector.export_manifest.on_workflow IS NOT DISTINCT FROM excluded.on_workflow "
              + "AND connector.export_manifest.on_entry IS NOT DISTINCT FROM excluded.on_entry "
              + "AND connector.export_manifest.on_metric IS NOT DISTINCT FROM excluded.on_metric "
              + "THEN connector.export_manifest.on_xact ELSE excluded.on_xact END, "
              + "source_metric = excluded.source_metric, on_metric = excluded.on_metric, "
              + "source_decisions = excluded.source_decisions, updated_at = now() "
              + "WHERE (?::text[] IS NULL OR connector.export_manifest.scope = ANY (?::text[]))",
                ps -> {
                    ps.setLong(1, tenantId);
                    ps.setString(2, key);
                    ps.setString(3, scope);
                    ps.setString(4, entityName);
                    ps.setString(5, destinationKind);
                    if (schedule == null) ps.setNull(6, Types.VARCHAR); else ps.setString(6, schedule);
                    ps.setString(7, yaml);
                    ps.setString(8, on == null ? null : on.workflow());
                    ps.setString(9, on == null ? null : on.entry());
                    ps.setString(10, on != null ? on.workflow() : onMetric);
                    ps.setString(11, sourceMetric);
                    ps.setString(12, onMetric);
                    if (sourceDecisions == null) ps.setNull(13, Types.ARRAY);
                    else Jdbc.textArray(ps, 13, sourceDecisions);
                    ScopeGuardedUpsert.bindGrants(ps, 14, callerScopes);
                })));
    }

    /**
     * Releases the Export's held queue (#2234): what it left and the deliveries then waiting, empty when it was not
     * held. An apply and {@code lm export resume} call it; the caller wakes the drainer once this transaction commits.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<ExportQueueHold.Released> release(long tenantId, String name) {
        return session().doReturningWork(conn -> ExportQueueHold.release(conn, tenantId, name.toLowerCase(Locale.ROOT)));
    }

    /** The Export's held queue, empty while it flows (#2234). */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<ExportQueueHold.Hold> hold(long tenantId, String name) {
        return session().doReturningWork(conn -> ExportQueueHold.find(conn, tenantId, name.toLowerCase(Locale.ROOT)));
    }

    /** Every held queue of the tenant, by Export name (#2234: {@code lm export list}). */
    @Transactional(Transactional.TxType.MANDATORY)
    public Map<String, ExportQueueHold.Hold> holds(long tenantId) {
        return session().doReturningWork(conn -> ExportQueueHold.all(conn, tenantId));
    }

    /** How many deliveries wait, by Export name (#2234). */
    @Transactional(Transactional.TxType.MANDATORY)
    public Map<String, Integer> pendingByExport(long tenantId) {
        return session().doReturningWork(conn -> ExportObligations.pendingByExport(conn, tenantId));
    }

    /** How the deliveries of this Export that wait stand against the subscription just applied (#2233). */
    @Transactional(Transactional.TxType.MANDATORY)
    public ExportObligations.Waiting waiting(long tenantId, String name, ExportManifest.On on, String entityName,
                                             String scope) {
        String key = name.toLowerCase(Locale.ROOT);
        return session().doReturningWork(conn ->
            ExportObligations.waiting(conn, tenantId, key, on, entityName, scope));
    }

    /**
     * The Export's row under a share lock, on the caller's connection (#2233): the drainer reads the definition a
     * delivery will use this way, so an apply — whose upsert locks the row — and a claim are serialized. A delivery
     * either still waits (it takes the new definition) or already has a run with the old one, never in between.
     */
    public static Optional<Row> lockForClaim(Connection conn, long tenantId, String name) {
        return locked(conn, "ExportManifestStore.lockForClaim", tenantId, name, "FOR SHARE");
    }

    /**
     * The Export's row under an exclusive lock, on the caller's connection (#2394): what a removal holds while it asks
     * for a run in flight and deletes. Every claim reads the row under {@link #lockForClaim}'s share lock first, so a
     * claim that comes during the removal waits for it, then finds no row and claims nothing.
     */
    public static Optional<Row> lockForRemoval(Connection conn, long tenantId, String name) {
        return locked(conn, "ExportManifestStore.lockForRemoval", tenantId, name, "FOR UPDATE");
    }

    /** The Export's row as stored now, on the caller's connection, with no lock: what a removal judges first (#2394). */
    public static Optional<Row> read(Connection conn, long tenantId, String name) {
        return locked(conn, "ExportManifestStore.read", tenantId, name, "");
    }

    /**
     * The id stored under {@code name}, under the share lock {@link #lockForRemoval} excludes (#2394): what every run
     * claim and every reservation asks first, so neither lands for an Export removed — or removed and applied again —
     * since it was read. The id only: the row's text is not read to answer it.
     */
    public static Optional<UUID> lockId(Connection conn, long tenantId, String name) {
        return id(conn, "ExportManifestStore.lockId", tenantId, name, " FOR SHARE");
    }

    /** Where the Export a caller read stands now (#2394): still stored, removed, or removed and applied again. */
    public enum Standing { STORED, GONE, CHANGED }

    /**
     * Whether {@code id} is still the Export stored under {@code name}, asked under {@link #lockId}'s share lock and
     * holding it to the caller's commit: a removal waits for whatever the caller then writes for that Export.
     */
    public static Standing standing(Connection conn, long tenantId, String name, UUID id) {
        Optional<UUID> stored = lockId(conn, tenantId, name);
        // the row this statement waited on was deleted: whether the name was applied again is the next one's to see
        if (stored.isEmpty()) stored = idOf(conn, tenantId, name);
        if (stored.isEmpty()) return Standing.GONE;
        return stored.get().equals(id) ? Standing.STORED : Standing.CHANGED;
    }

    /** The id stored under {@code name} now, with no lock: whether a row the caller waited on was replaced (#2394). */
    public static Optional<UUID> idOf(Connection conn, long tenantId, String name) {
        return id(conn, "ExportManifestStore.idOf", tenantId, name, "");
    }

    /** {@link #standing(Connection, long, String, UUID)} of {@code export}, on the request's connection. */
    @Transactional(Transactional.TxType.MANDATORY)
    public Standing standing(Row export) {
        return session().doReturningWork(conn -> standing(conn, export.tenantId(), export.name(), export.id()));
    }

    private static Optional<UUID> id(Connection conn, String label, long tenantId, String name, String lock) {
        return Jdbc.queryOne(conn, label,
            "SELECT id FROM connector.export_manifest WHERE tenant_id = ? AND name = ?" + lock,
            ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, name.toLowerCase(Locale.ROOT));
            },
            rs -> rs.getObject(1, UUID.class));
    }

    private static Optional<Row> locked(Connection conn, String label, long tenantId, String name, String lock) {
        return Jdbc.queryOne(conn, label, "SELECT " + ROW_COLUMNS
                + " FROM connector.export_manifest WHERE tenant_id = ? AND name = ? " + lock,
            ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, name.toLowerCase(Locale.ROOT));
            },
            ExportManifestStore::row);
    }

    /** Deletes the Export's definition (#2394), on the caller's connection. Its runs stay in the table, read by no door. */
    public static void delete(Connection conn, long tenantId, UUID id) {
        Jdbc.update(conn, "ExportManifestStore.delete",
            "DELETE FROM connector.export_manifest WHERE tenant_id = ? AND id = ?",
            ps -> {
                ps.setLong(1, tenantId);
                ps.setObject(2, id);
            });
    }

    /** The scope of the row this (tenant, name) addresses, or empty when the name is free — the
     *  apply door's re-homing check (ApplyScopeBoundary). Lowercased like {@link #upsert}, so a
     *  name reaching this from the door's own already-lowercased manifest.name() costs nothing
     *  and a name reaching it from anywhere else still resolves. */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<String> findScope(long tenantId, String name) {
        String key = name.toLowerCase(Locale.ROOT);
        return session().doReturningWork(conn -> Jdbc.queryOne(conn, "ExportManifestStore.findScope",
                "SELECT scope FROM connector.export_manifest WHERE tenant_id = ? AND name = ?",
                ps -> {
                    ps.setLong(1, tenantId);
                    ps.setString(2, key);
                },
                rs -> rs.getString(1)));
    }

    /** Lowercased like {@link #upsert} — the fix for GET /api/exports/{name} resolving
     *  regardless of the caller's casing, since ExportRegistryResource passes the raw path
     *  parameter through untouched. */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<Row> find(long tenantId, String name) {
        String key = name.toLowerCase(Locale.ROOT);
        return session().doReturningWork(conn -> Jdbc.queryOne(conn, "ExportManifestStore.find",
                "SELECT " + ROW_COLUMNS + " FROM connector.export_manifest WHERE tenant_id = ? AND name = ?",
                ps -> {
                    ps.setLong(1, tenantId);
                    ps.setString(2, key);
                },
                ExportManifestStore::row));
    }

    /** scopes == null -> all (unscoped caller); empty set -> none (bound to nothing). Always
     *  tenant-scoped, belt-and-braces alongside RLS (the SecretRepository precedent). */
    @Transactional(Transactional.TxType.MANDATORY)
    public List<Summary> list(long tenantId, Set<String> scopes) {
        if (scopes != null && scopes.isEmpty()) return List.of();
        return session().doReturningWork(conn -> {
            String sql = "SELECT name, scope, entity_name, destination_kind, schedule, on_workflow, on_entry, source_metric, "
                + "on_metric, source_decisions "
                + "FROM connector.export_manifest WHERE tenant_id = ?"
                + (scopes == null ? "" : " AND scope = ANY (?)")
                + " ORDER BY name";
            return Jdbc.query(conn, "ExportManifestStore.list", sql,
                ps -> {
                    ps.setLong(1, tenantId);
                    if (scopes != null) ps.setArray(2, conn.createArrayOf("text", scopes.toArray()));
                },
                rs -> new Summary(rs.getString(1), rs.getString(2), rs.getString(3),
                    rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                    processes(rs, 10)));
        });
    }
}
