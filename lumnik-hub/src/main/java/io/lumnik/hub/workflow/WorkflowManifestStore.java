package io.lumnik.hub.workflow;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.workflow.entry.EntryStore;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Persists kind:Workflow manifests (per-tenant; RLS on the app DS, tenant bound here on admin). */
@ApplicationScoped
public class WorkflowManifestStore {

    private static final Logger LOG = Logger.getLogger(WorkflowManifestStore.class);

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** {@code disabledReason}: why the hub disabled it (#2316), null when it did not. {@code guard}: which
     *  manifest this is ({@link WorkflowMemory}). */
    public record StoredWorkflow(String name, String scope, String table, String column,
                                 boolean enabled, String yaml, String disabledReason, UUID guard) {

        public StoredWorkflow(String name, String scope, String table, String column, boolean enabled, String yaml) {
            this(name, scope, table, column, enabled, yaml, null, null);
        }
    }

    /** An enabled Workflow of {@code tenant}, as stored ({@code yaml}) and read ({@code manifest}). */
    public record OfTenant(long tenant, String yaml, WorkflowManifest manifest) {}

    /**
     * Upsert this workflow, refusing to overwrite a name the caller's grants do not reach.
     *
     * <p>{@code callerScopes} is an authorization predicate, not a filter ({@code null} = unscoped
     * caller, tenant-wide); {@link ScopeGuardedUpsert} says why the door's earlier check is not
     * enough on its own, and do not "simplify" this one away on the grounds that the door already
     * asked. Re-homing a lifecycle takes its chunk and its observation ledger with it.
     *
     * <p>One statement, so autocommit IS the unit of work. A
     * {@code uq_workflow_manifest_tenant_column} violation is not a zero-row outcome — it throws,
     * and the door unwraps it by SQLSTATE.
     */
    public ScopeGuardedUpsert upsert(long tenantId, WorkflowManifest m, String yamlText,
                                     Set<String> callerScopes) {
        return Jdbc.transaction(adminDs, "WorkflowManifestStore.upsert", c -> {
            return upsert(c, tenantId, m, yamlText, callerScopes).outcome();
        });
    }

    /** What the write was allowed to do; the guard of the manifest as written, null when refused; and what
     *  to say of a memory it cleared, empty when it cleared none. */
    public record Upserted(ScopeGuardedUpsert outcome, UUID guard, Optional<String> cleared) {}

    /**
     * The same, on the caller's transaction: an apply writes the manifest and its entries' epochs together (#2232).
     * In that same transaction (#2743), another address clears what was remembered of the other documents, and any other
     * text renews the guard: a sweep still reading the old manifest writes nothing. The same text applied again renews
     * nothing, so it stops no sweep.
     */
    public Upserted upsert(Connection c, long tenantId, WorkflowManifest m, String yamlText,
                           Set<String> callerScopes) {
        WorkflowMemory.takeTurn(c, tenantId, m.name());
        WorkflowMemory.Reset reset = WorkflowMemory.resetBy(c, tenantId, m);
        // The predicate reads the EXISTING row — which in a DO UPDATE is the one spelled with the
        // table name, `excluded` being the row we proposed.
        String sql = "INSERT INTO core.workflow_manifest "
            + "(tenant_id, name, yaml_text, scope, on_table, on_column, entries_key) VALUES (?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT (tenant_id, name) DO UPDATE SET yaml_text = EXCLUDED.yaml_text, "
            + "scope = EXCLUDED.scope, on_table = EXCLUDED.on_table, on_column = EXCLUDED.on_column, "
            // #2316: applied again, it no longer carries what the hub said when it disabled it; it stays off
            + "entries_key = EXCLUDED.entries_key, disabled_reason = NULL, updated_at = NOW(), "
            + "guard_id = CASE WHEN core.workflow_manifest.yaml_text = EXCLUDED.yaml_text "
            + "THEN core.workflow_manifest.guard_id ELSE EXCLUDED.guard_id END "
            + "WHERE (?::text[] IS NULL OR core.workflow_manifest.scope = ANY (?::text[])) RETURNING guard_id";
        Optional<UUID> guard = Jdbc.queryOne(c, "WorkflowManifestStore.upsert", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, m.name());
            ps.setString(3, yamlText);
            ps.setString(4, m.scope());
            ps.setString(5, m.table());
            ps.setString(6, m.column());
            // what the row-event gate reads to carry the key and status of a Workflow with entries (#2232)
            ps.setString(7, m.entries().isEmpty() ? null : m.key());
            ScopeGuardedUpsert.bindGrants(ps, 8, callerScopes);
        }, rs -> rs.getObject(1, UUID.class));
        if (guard.isEmpty()) return new Upserted(new ScopeGuardedUpsert.NameHeldOutOfScope(), null, Optional.empty());
        int cleared = WorkflowMemory.clear(c, tenantId, m.name(), reset);
        return new Upserted(new ScopeGuardedUpsert.Applied(), guard.get(), WorkflowMemory.said(reset, cleared));
    }

    /** Another workflow already declaring a (table, column), and the scope it was declared in. */
    public record ColumnOwner(String name, String scope) {}

    /**
     * The workflow already declaring this exact (table, column) for this tenant, if any.
     * A column has exactly one lifecycle: a rename must not leave two contradictory declared
     * graphs over the same column, both retrieved, the chat forced to choose between them.
     *
     * <p>Deliberately NOT scope-filtered — the rule is one lifecycle per column for the TENANT,
     * so a foreign owner must still stop the apply. Its SCOPE rides along because the refusal's
     * wording depends on it: the owner's name is what makes the message actionable, and it is a
     * name from another scope's card when the caller does not hold that scope (#516). Deciding
     * that is the door's job; handing it what it needs to decide is this method's.
     */
    public Optional<ColumnOwner> findOtherOnColumn(long tenantId, String table, String column, String name) {
        String sql = "SELECT name, scope FROM core.workflow_manifest "
            + "WHERE tenant_id = ? AND on_table = ? AND on_column = ? AND name <> ? ORDER BY name LIMIT 1";
        return Jdbc.queryOne(adminDs, "WorkflowManifestStore.findOtherOnColumn", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, table);
            ps.setString(3, column);
            ps.setString(4, name);
        }, rs -> new ColumnOwner(rs.getString(1), rs.getString(2)));
    }

    /**
     * The scope one workflow was declared in, if it exists. Read BEFORE the yaml so the scope
     * boundary can refuse without the caller ever touching a manifest they may not hold.
     */
    public Optional<String> findScope(long tenantId, String name) {
        String sql = "SELECT scope FROM core.workflow_manifest WHERE tenant_id = ? AND name = ?";
        return Jdbc.queryOne(adminDs, "WorkflowManifestStore.findScope", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, name);
        }, rs -> rs.getString(1));
    }

    /**
     * Does this tenant declare ANY enabled lifecycle in this scope? A yes/no, answered by the
     * database — the abstention signpost needs no graph.
     *
     * <p>Deliberately NOT {@code WorkflowRegistry.all(tenant)}: that is the SERVING path, and its
     * invariant is that every read re-parses the stored YAML ("Do not memoize this"). Asking it a
     * boolean costs a SELECT of every yaml_text plus a full parse per row, all discarded but one
     * bit. The denormalized {@code scope} column exists for lookups exactly like this one — which
     * is also why the registry's warning not to trust {@code on_table}/{@code on_column} does not
     * apply here: nothing is being served, only counted.
     */
    public boolean anyInScope(long tenantId, String scope) {
        String sql = "SELECT 1 FROM core.workflow_manifest "
            + "WHERE tenant_id = ? AND scope = ? AND enabled LIMIT 1";
        return Jdbc.queryOne(adminDs, "WorkflowManifestStore.anyInScope", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, scope);
        }, rs -> rs.getInt(1)).isPresent();
    }

    /** The stored manifest yaml for one workflow, if it exists — the TUI edit round-trip. */
    public Optional<String> findYaml(long tenantId, String name) {
        String sql = "SELECT yaml_text FROM core.workflow_manifest WHERE tenant_id = ? AND name = ?";
        return Jdbc.queryOne(adminDs, "WorkflowManifestStore.findYaml", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, name);
        }, rs -> rs.getString(1));
    }

    /**
     * Removes one workflow for good — the manifest AND its ledgers, dormancy's, the due date's (V81) and the
     * undeclared values' (V86). Existence is the caller's
     * question, answered by findScope.
     *
     * <p>Neither {@code core.workflow_observation} nor {@code core.workflow_transition} carries
     * a FK/cascade to {@code core.workflow_manifest} (V33's own comment on the schema), so a
     * manifest-only delete would strand them: a name reapplied later would inherit the deleted
     * lifecycle's stale {@code since}/{@code alerted_at} and transition tape (review round on
     * #507). One connection, one transaction ({@link Jdbc#transaction}): a partial purge (manifest
     * gone, ledger stranded, or the reverse) would be worse than deleting nothing.
     *
     * @return true when this call removed the manifest — two removals racing past findScope
     *         would otherwise both be audited (#1237)
     */
    public boolean delete(long tenantId, String name) {
        return Jdbc.transaction(adminDs, "WorkflowManifestStore.delete", c -> {
            WorkflowMemory.takeTurn(c, tenantId, name);   // a first apply under way is waited for, then removed whole
            boolean removed = Jdbc.update(c, "WorkflowManifestStore.delete(manifest)",
                "DELETE FROM core.workflow_manifest WHERE tenant_id = ? AND name = ?", ps -> {
                    ps.setLong(1, tenantId);
                    ps.setString(2, name);
                }) > 0;
            WorkflowMemory.clear(c, tenantId, name, WorkflowMemory.Reset.ALL);
            // its entries' watches and documents; never their counters: an entry_seq names a delivered file (#2232)
            EntryStore.deleteWorkflow(c, tenantId, name);
            return removed;
        });
    }

    /**
     * The undeclared values an apply has just reported become what the ingestion check knows (#1589,
     * V86): the integrator has read them, so the next run says only what is new. A value the new
     * declaration now covers leaves the memory, and is news again if a later declaration drops it.
     * One transaction, so a concurrent check finds the old memory or the new one, never half of each — and only while
     * the manifest is still the applied one, {@code guard} (#2743).
     */
    public void rememberReported(long tenantId, String name, UUID guard, List<String> undeclared) {
        Jdbc.transaction(adminDs, "WorkflowManifestStore.rememberReported", c -> {
            if (!WorkflowMemory.declared(c, tenantId, name, guard)) return;
            WorkflowMemory.clear(c, tenantId, name, WorkflowMemory.UNDECLARED);
            if (undeclared.isEmpty()) return;
            Jdbc.update(c, "WorkflowManifestStore.rememberReported(remember)",
                "INSERT INTO core.workflow_undeclared_value (tenant_id, workflow_name, value) "
                    + "SELECT ?, ?, unnest(?::text[])", ps -> {
                    ps.setLong(1, tenantId);
                    ps.setString(2, name);
                    ps.setArray(3, c.createArrayOf("text", undeclared.toArray()));
                });
        });
    }

    /**
     * Flips the {@code enabled} column. Already fully wired: {@code WorkflowRegistry.all} filters
     * on it and {@code WorkflowDormancySweep} only iterates enabled lifecycles — this is the hand
     * that was missing to reach the switch (#507).
     *
     * <p>V32's {@code uq_workflow_manifest_tenant_column} javadoc-in-SQL says "there is no path
     * that ever sets it false" — this is that path, and the constraint's own plain-UNIQUE choice
     * still stands: a disabled lifecycle still occupies its (table, column), on purpose, so a
     * rename cannot slip past the one-lifecycle-per-column rule just by disabling the original
     * first. The migration comment is now stale prose, not a stale rule — left as-is rather than
     * edited, since editing a shipped migration's bytes breaks Flyway's checksum validation on
     * every environment that already ran it.
     */
    public void setEnabled(long tenantId, String name, boolean enabled) {
        Jdbc.transaction(adminDs, "WorkflowManifestStore.setEnabled", c -> {
            setEnabled(c, tenantId, name, enabled);
        });
    }

    /** The same, on the caller's transaction. */
    public void setEnabled(Connection c, long tenantId, String name, boolean enabled) {
        // a switch by hand replaces whatever the hub said when it disabled it (#2316)
        String sql = "UPDATE core.workflow_manifest SET enabled = ?, disabled_reason = NULL, updated_at = NOW() "
            + "WHERE tenant_id = ? AND name = ?";
        Jdbc.update(c, "WorkflowManifestStore.setEnabled", sql, ps -> {
            ps.setBoolean(1, enabled);
            ps.setLong(2, tenantId);
            ps.setString(3, name);
        });
    }

    /** A Workflow as its columns say it, its manifest unread. */
    record Row(String table, String scope, String yaml, boolean enabled) {}

    /** The stored row, held until the transaction ends: no apply, removal or switch changes it meanwhile. */
    static Optional<Row> held(Connection c, long tenantId, String name) {
        return Jdbc.queryOne(c, "WorkflowManifestStore.held", "SELECT on_table, scope, yaml_text, enabled "
            + "FROM core.workflow_manifest WHERE tenant_id = ? AND name = ? FOR UPDATE", ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, name);
            }, rs -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)));
    }

    /** Where every entry of the tenant's workflows stands (#2232): what the doors answer beside the manifests. */
    public List<EntryStore.EntryState> entryStates(long tenantId) {
        return EntryStore.statesOf(adminDs, tenantId);
    }

    public List<StoredWorkflow> listByTenant(long tenantId) {
        String sql = "SELECT name, scope, on_table, on_column, enabled, yaml_text, disabled_reason, enabled AND NOT ("
                   + TableScope.carries("w.scope", "w.on_table", "w.tenant_id") + "), guard_id "
                   + "FROM core.workflow_manifest w WHERE tenant_id = ? ORDER BY name";
        return Jdbc.query(adminDs, "WorkflowManifestStore.listByTenant", sql,
            ps -> ps.setLong(1, tenantId),
            rs -> new StoredWorkflow(rs.getString(1), rs.getString(2), rs.getString(3),
                    rs.getString(4), rs.getBoolean(5), rs.getString(6),
                    rs.getBoolean(8) ? TableScope.left(rs.getString(2), rs.getString(3)) : rs.getString(7),   // #2729
                    rs.getObject(9, UUID.class)));
    }

    /** The table a Workflow watches, as its column names it, its manifest unread; empty when there is none of that name. */
    static Optional<String> tableOf(Connection c, long tenant, String name) {
        return Jdbc.queryOne(c, "WorkflowManifestStore.tableOf", "SELECT on_table FROM core.workflow_manifest "
            + "WHERE tenant_id = ? AND name = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            }, rs -> rs.getString(1));
    }

    /** An enabled Workflow as its columns name it, its manifest unread. */
    record Enabled(long tenant, String name, String scope, String yaml) {}

    /** #2746: {@link #enabledOn} from the columns alone: one this hub cannot read loses its view like the others. */
    static List<Enabled> namedOn(Connection c, String view, Long owner) {
        return Jdbc.query(c, "WorkflowManifestStore.namedOn", "SELECT tenant_id, name, scope, yaml_text "
            + "FROM core.workflow_manifest WHERE enabled AND on_table = ? AND (?::bigint IS NULL OR tenant_id = ?) "
            + "ORDER BY tenant_id, name", ps -> {
                ps.setString(1, view);
                ManifestOwner.bind(ps, 2, owner);
                ManifestOwner.bind(ps, 3, owner);
            }, rs -> new Enabled(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
    }

    /**
     * #2316: the enabled Workflows on {@code view}, of {@code owner} alone, or of every tenant when null (a shared
     * Entity's view), on the caller's transaction. One whose manifest this hub cannot read is left out and said: it
     * cannot be judged, as {@code ProcessManifestStore.enabledOn} leaves one out.
     */
    static List<OfTenant> enabledOn(Connection c, String view, Long owner) {
        WorkflowManifestParser parser = new WorkflowManifestParser();
        return Jdbc.query(c, "WorkflowManifestStore.enabledOn", "SELECT tenant_id, yaml_text, name "
            + "FROM core.workflow_manifest "
            + "WHERE enabled AND on_table = ? AND (?::bigint IS NULL OR tenant_id = ?) ORDER BY tenant_id, name", ps -> {
                ps.setString(1, view);
                ManifestOwner.bind(ps, 2, owner);
                ManifestOwner.bind(ps, 3, owner);
            }, rs -> {
                try {
                    return Optional.of(new OfTenant(rs.getLong(1), rs.getString(2), parser.parse(rs.getString(2))));
                } catch (IllegalArgumentException unreadable) {
                    // named, so the one to repair is found among several on the same view
                    LOG.warnf("workflow %s of tenant %d on %s cannot be read; it is not judged", rs.getString(3),
                        rs.getLong(1), view);
                    return Optional.<OfTenant>empty();
                }
            }).stream().flatMap(Optional::stream).toList();
    }

    /**
     * #2316: disables one Workflow as judged — still enabled, its manifest still {@code yaml} — keeping {@code reason}
     * where its tenant lists it. Whether it did.
     */
    static boolean disableAsJudged(Connection c, long tenantId, String name, String yaml, String reason) {
        return Jdbc.update(c, "WorkflowManifestStore.disableAsJudged", "UPDATE core.workflow_manifest SET enabled = false, "
            + "disabled_reason = ?, updated_at = NOW() WHERE tenant_id = ? AND name = ? AND enabled AND yaml_text = ?",
            ps -> {
                ps.setString(1, reason);
                ps.setLong(2, tenantId);
                ps.setString(3, name);
                ps.setString(4, yaml);
            }) > 0;
    }
}
