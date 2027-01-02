package io.lumnik.hub.metric;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.text.Text;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.mapping.writer.RelationWriters;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.EntityViewCompiler.ConnectionWork;
import io.lumnik.hub.export.ExportUnitFit;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.process.RowRollFit;
import io.lumnik.hub.process.RowUnitFit;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.sql.HubRelations;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.FilterSql;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * A metric's apply and delete: its row in {@code core.metric_manifest}, its view {@code connector.metric_<name>} (and a
 * materialised metric's compute view, #2156) and, per compilation, its {@code core.metric_definition} row, in one
 * transaction on the admin datasource. The locks keep one order on every path: the entity's definition lock first,
 * shared, then the metric's, exclusive. An entity
 * event (its apply or delete, holding its own lock exclusively) brings its metrics along on its own transaction:
 * {@link #dropOver}, then {@link #recompileOver} or {@link #invalidateOver}.
 */
@ApplicationScoped
public class MetricViewCompiler {

    private static final Logger LOG = Logger.getLogger(MetricViewCompiler.class);
    private static final ObjectMapper JSON = Mappers.writing().build();

    /** How many times {@link #apply} or {@link #delete} starts over when the row moves to an entity it does not hold. */
    static final int ATTEMPTS = 3;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityManifestParser entityParser;
    @Inject MetricStore store;
    @Inject MetricRefreshStore refreshes;

    /**
     * The guarded upsert first, as {@link EntityViewCompiler#apply} does ({@link ScopeGuardedUpsert} says why the
     * guard lives in the write): another owner's name is {@code NameTaken}, a stored scope the caller does not hold
     * {@code NameHeldOutOfScope}, and neither changes anything. Then the checks against the locked entity and the
     * compilation, {@link #compileOn}, at the version the upsert counted: one more than the name's last definition
     * (1 on its first apply; a name deleted and applied again continues its history), one more on each re-apply.
     * Any refusal or failure rolls the row, the view and the definition back together.
     *
     * <p>A re-apply may move the metric to another entity: both entities' locks are held, shared, before the
     * metric's, so an entity event holding the one it leaves never sees it move behind its lock. The row is read
     * again under them: one that moved meanwhile to an entity this attempt does not hold rolls the attempt back,
     * which releases its locks, and the next attempt starts over from the row as it now is. After
     * {@link #ATTEMPTS} attempts the apply is refused, to be retried by its caller.
     *
     * <p><b>Only the metric.</b> It refreshes no schema card: the door refreshes cards, after this commit
     * ({@code MetricApplyResource}), as the entity doors do. A caller that applies through this method alone leaves
     * every card as it was.
     */
    public MetricApplyResult apply(MetricManifest m, String yaml, Set<String> callerScopes, long tenant) {
        Long owner = ManifestOwner.of(tenant);
        MetricApplyResult outcome = null;
        for (int attempt = 0; outcome == null; attempt++) {
            if (attempt == ATTEMPTS)
                throw new ChangedMeanwhile("metric " + m.name() + " changed while applying; retry");
            try {
                outcome = Jdbc.transaction(adminDs, "MetricViewCompiler.apply", c -> {
                    return applyOnce(c, m, yaml, callerScopes, tenant, owner);
                });
            } catch (MovedWhileWaiting moved) {
                // the attempt rolled back, its locks with it: the next one reads the row again
            }
        }
        // No pool to recycle (#1338): only readonly and ask read a metric view, and they keep no plan (#1594).
        // The cards are the door's, after this commit (MetricApplyResource), as the entity doors refresh theirs.
        return outcome;
    }

    /** What {@link #apply} did: only a write has a version. */
    public sealed interface MetricApplyResult {

        /**
         * Written and committed, at the definition version it compiled, over the scope the name held before, if any;
         * {@code warnings}, what its units say against the entity's (#2476), none refusing it; {@code invalid}, why it
         * was stored invalid instead — a unit its column holds that the hub cannot convert into the one it declares
         * (#2483, #2507) — or empty: compiled; {@code processesDisabled}, another tenant's row Processes it disabled,
         * a column one compares joined from it in a unit it moved (#2515), and {@code exportsSuspended}, every tenant's
         * Exports it suspended for such a column (#2516), for what the door says and their tenants' trails.
         */
        record Applied(int version, Optional<String> previousScope, List<String> warnings, Optional<String> invalid,
                       List<RowRollFit.Elsewhere> processesDisabled, List<ExportUnitFit.Suspended> exportsSuspended)
            implements MetricApplyResult {

            public Applied {
                warnings = List.copyOf(warnings);
                processesDisabled = List.copyOf(processesDisabled);
                exportsSuspended = List.copyOf(exportsSuspended);
            }

            public Applied(int version, Optional<String> previousScope) {
                this(version, previousScope, List.of(), Optional.empty(), List.of(), List.of());
            }
        }

        /** Nothing written: another tenant's metric holds the name ({@link ScopeGuardedUpsert.NameTaken}). */
        record NameTaken() implements MetricApplyResult {}

        /** Nothing written: the name's row is in a scope the caller lacks ({@link ScopeGuardedUpsert.NameHeldOutOfScope}). */
        record NameHeldOutOfScope() implements MetricApplyResult {}
    }

    /** One attempt of {@link #apply}, in its transaction; {@link MovedWhileWaiting} when the row moved under it. */
    private MetricApplyResult applyOnce(Connection c, MetricManifest m, String yaml, Set<String> callerScopes,
                                         long tenant, Long owner) throws SQLException {
        // #2288: a metric some Entity joins draws an edge of the metric-join graph: its lock first, before any definition
        // lock, as every apply drawing one takes it. Read without a lock here; asked again under the metric's own below.
        boolean graphHeld = !MetricJoiners.of(c, m.name(), owner).isEmpty();
        if (graphHeld) MetricJoiners.lockGraph(c);
        Optional<String> stored = storedEntity(c, m.name());
        TreeSet<String> entities = new TreeSet<>(List.of(m.entity().toLowerCase(Locale.ROOT)));
        stored.ifPresent(entities::add);
        for (String entity : entities) EntityDefinitionLock.shared(c, entity);
        MetricDefinitionLock.exclusive(c, m.name());
        // what the Entities joining it read, before it compiles again (#2288): held by the lock their applies share
        List<MetricJoiners.Joiner> joiners = MetricJoiners.of(c, m.name(), owner);
        // a join committed meanwhile (its apply held the metric shared until then): start over, under the graph's lock
        if (!joiners.isEmpty() && !graphHeld) throw new MovedWhileWaiting();
        Optional<MetricManifest> joinedDefinition = joiners.isEmpty() ? Optional.empty()
            : store.find(c, tenant, m.name()).map(s -> MetricManifestParser.INSTANCE.parse(s.yaml()));
        // #2515: and the units the columns they join hold, before it compiles again
        Optional<StoredCitation> joinedCitation = joiners.isEmpty() ? Optional.empty()
            : MetricStore.latestCitation(c, tenant, m.name());
        // Only a row now over an entity this attempt does not hold starts over: one another apply just wrote over
        // a held entity (two fresh applies of one name) is simply re-applied, as the next version.
        Optional<String> now = storedEntity(c, m.name());
        if (now.isPresent() && !entities.contains(now.get())) throw new MovedWhileWaiting();
        Optional<String> previous = storedScope(c, m.name());
        // Before the upsert: afterwards the row of the name always exists, whatever holds the view's name.
        requireNameFree(c, m.name(), now.isPresent());
        // A DO UPDATE reads the existing row under the table's name; `excluded` is the one proposed.
        Optional<Integer> version = Jdbc.queryOne(c, "MetricViewCompiler.apply upsert",
            "INSERT INTO core.metric_manifest (name, yaml_text, entity, scope, owner_tenant_id, materialize, "
            + "definition_version) VALUES (?, ?, ?, ?, ?, ?, (SELECT coalesce(max(version), 0) + 1 "
            + "FROM core.metric_definition WHERE name = ?)) "
            + "ON CONFLICT (name) DO UPDATE SET yaml_text = EXCLUDED.yaml_text, "
            + "entity = EXCLUDED.entity, scope = EXCLUDED.scope, materialize = EXCLUDED.materialize, "
            + "status = 'valid', invalid_reason = NULL, "
            + "definition_version = core.metric_manifest.definition_version + 1, updated_at = now() "
            + "WHERE core.metric_manifest.owner_tenant_id IS NOT DISTINCT FROM EXCLUDED.owner_tenant_id "
            + "AND (?::text[] IS NULL OR core.metric_manifest.scope = ANY (?::text[])) "
            + "RETURNING definition_version",
            ps -> {
                ps.setString(1, m.name());
                ps.setString(2, yaml);
                ps.setString(3, m.entity());
                ps.setString(4, m.scope());
                ManifestOwner.bind(ps, 5, owner);
                ps.setBoolean(6, m.materialize());
                ps.setString(7, m.name());
                ScopeGuardedUpsert.bindGrants(ps, 8, callerScopes);
            },
            rs -> rs.getInt(1));
        // Refused before any change; the conflicting row is locked by this transaction, so the question is not raced.
        if (version.isEmpty()) {
            return Jdbc.exists(c, "MetricViewCompiler.apply owner", "SELECT 1 FROM core.metric_manifest "
                + "WHERE name = ? AND " + ManifestOwner.OWNED_ELSEWHERE, ps -> {
                    ps.setString(1, m.name());
                    ManifestOwner.bind(ps, 2, owner);
                }) ? new MetricApplyResult.NameTaken() : new MetricApplyResult.NameHeldOutOfScope();
        }
        EntityColumns columns = columnsOf(c, tenant, m.entity());
        // A bound caller holding none of the entity's scopes learns nothing of it, not even that it exists: the 404 of
        // an entity this tenant does not read, before any message about its scopes or columns. ScopeGrants.allowsAny's rule.
        if (callerScopes != null && Collections.disjoint(callerScopes, columns.scopes())) throw notFound(m.entity());
        Validated validated = MetricValidator.validate(m, columns);
        compileOn(c, validated, version.get());
        JoinedMetricGuard.requireKept(c, tenant, store, m, joinedDefinition, joiners);
        // #2483: the preparation state — a measure in a known unit its column does not hold, and that the hub cannot
        // convert into (#2507), is stored, never served: invalid, its views dropped, until its Entity holds that unit
        // (whose apply then compiles it). #2489: compiled whole first — its definition written, the database's checks
        // run — and a metric an Entity joins waits as any other: its Entity applied first invalidates it just the same
        // (#2150).
        Optional<String> waits = validated.waits();
        if (waits.isPresent()) {
            try (Statement st = c.createStatement()) {
                dropViews(st, m.name());
            }
            store.markInvalid(c, m.name(), waits.get());
            refreshes.forget(c, m.name());
        }
        // a metric that does not materialise keeps no generation and no obligation: a re-apply from true drops them;
        // one that does owes a build to its universe, written in this transaction so a failed apply leaves none.
        // A shared metric's tenancy hold ends before this commit: a tenant created in that gap is caught by the sweep.
        else if (m.materialize()) refreshes.requestUniverse(c, m.name(), owner, version.get(), "apply");
        else refreshes.forget(c, m.name());
        // #2515: a row Process on a joining Entity comparing a column whose unit this moves — the caller's tenant's
        // refuses it, another tenant's is disabled. Last: its writes take Processes' rows, then their watches, which a
        // join watch takes while it holds a generation the forget above deletes (MetricJoinWatch) — never before it
        List<EntityManifest> joining = joiners.stream().map(MetricJoiners.Joiner::manifest).distinct().toList();
        List<RowRollFit.Elsewhere> processesDisabled = joinedCitation.isEmpty() ? List.of()
            : RowUnitFit.judgeMetric(c, m.name(), joinedCitation.get(), joining, tenant, callerScopes);
        // #2516: and every Export over a joining Entity delivering or filtering on such a column is suspended, after the
        // Processes as an Entity's apply does, until it is applied again
        List<ExportUnitFit.Suspended> exportsSuspended = joinedCitation.isEmpty() ? List.of()
            : ExportUnitFit.suspendForMetric(c, m.name(), joinedCitation.get(), joining, tenant);
        return new MetricApplyResult.Applied(version.get(), previous, UnitWarnings.of(m, columns), waits,
            processesDisabled, exportsSuspended);
    }

    /**
     * {@link #apply} or {@link #delete} gave up after {@link #ATTEMPTS} attempts, the row moving each time: nothing was
     * changed, and the caller may retry. Its own type, so a door answers it as a conflict and no other failure as one.
     */
    public static final class ChangedMeanwhile extends IllegalStateException {
        ChangedMeanwhile(String message) {
            super(message);
        }
    }

    /** An attempt's row moved to an entity it does not hold, or went: thrown to roll that attempt back. No stack trace. */
    private static final class MovedWhileWaiting extends RuntimeException {
        MovedWhileWaiting() {
            super(null, null, false, false);
        }
    }

    /**
     * The views of {@link #compileOn} without a definition row: the readers' literal settings pinned, the view
     * recreated under {@code lumnik metric v<version>}, its measure kinds checked. A recompilation that keeps the
     * semantic version (#2156) calls this alone: the row of that version already exists.
     *
     * <p>A materialised metric's compute view first, then its published view, built from the types the compute view
     * compiled to, so it has the live view's; a metric that is not materialised drops a compute view it had.
     */
    void compileViews(Connection c, Validated v, int version) throws SQLException {
        FilterSql.pinForInlining(c);
        String name = v.m().name();
        String view = MetricCompiler.viewName(name);
        String live = liveView(v);
        try (Statement st = c.createStatement()) {
            for (String sql : MetricCompiler.buildStatements(v)) st.execute(sql);
            Map<String, String> types = EntityViewCompiler.columnTypesOf(c, live);
            requireMeasureKinds(v, types);
            if (v.m().materialize()) {
                for (String sql : MetricCompiler.publishedStatements(v, version, types)) st.execute(sql);
            } else {
                st.execute("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(name));
            }
            st.execute("COMMENT ON VIEW " + view + " IS " + quoteLiteral("lumnik metric v" + version));
        }
    }

    /** The view a metric's figures are read from: its compute view when it is materialised, else its own. */
    private static String liveView(Validated v) {
        return v.m().materialize() ? MetricCompiler.computeViewName(v.m().name()) : MetricCompiler.viewName(v.m().name());
    }

    /**
     * What the materialised metric just compiled computes, as a hash (#2839): the SQL PostgreSQL holds of its compute view
     * and of every view beneath it. Two versions that share it give the same figures of the same rows: a manifest applied
     * again unchanged, its own or its Entity's, is a version more and no other definition.
     */
    private static String computed(Connection c, String metric) {
        return Jdbc.queryOne(c, "MetricViewCompiler.computed", RelationWriters.BENEATH + " SELECT encode(sha256(convert_to("
            + "string_agg(k.oid::regclass || E'\n' || pg_catalog.pg_get_viewdef(k.oid), E'\n' ORDER BY k.oid::regclass::text), "
            + "'UTF8')), 'hex') FROM rel JOIN pg_catalog.pg_class k ON k.oid = rel.oid AND k.relkind = 'v'",
            ps -> ps.setArray(1, c.createArrayOf("text", new String[] {MetricCompiler.computeViewName(metric)})),
            rs -> rs.getString(1)).orElseThrow();
    }

    /**
     * Whether versions {@code a} and {@code b} of {@code metric} compute the same: false when either does not say, compiled
     * by a hub that did not write it.
     */
    public static boolean sameDefinition(Connection c, String metric, int a, int b) {
        if (a == b) return true;
        return Jdbc.exists(c, "MetricViewCompiler.sameDefinition", "SELECT 1 FROM core.metric_definition x JOIN core.metric_definition y "
            + "ON y.name = x.name AND y.citation ->> 'computes' = x.citation ->> 'computes' "
            + "WHERE x.name = ? AND x.version = ? AND y.version = ?", ps -> {
                ps.setString(1, metric);
                ps.setInt(2, a);
                ps.setInt(3, b);
            });
    }

    /**
     * The views of a recompilation that keeps {@code version}: a column widened, its figures the same. PostgreSQL may hold
     * another SQL for them, so every version that computed what this one did now says the new one.
     */
    private void recompileSame(Connection c, Validated v, int version) throws SQLException {
        compileViews(c, v, version);
        if (v.m().materialize()) restate(c, v.m().name(), version);
    }

    /** Every version of {@code metric} that computed what {@code version} did says what its views are now. */
    private static void restate(Connection c, String metric, int version) {
        String computes = computed(c, metric);
        Jdbc.update(c, "MetricViewCompiler.recompileSame", "UPDATE core.metric_definition d "
            + "SET citation = jsonb_set(d.citation, '{computes}', to_jsonb(?::text)) FROM core.metric_definition k "
            + "WHERE k.name = ? AND k.version = ? AND d.name = k.name AND d.citation ->> 'computes' = k.citation ->> 'computes'",
            ps -> {
                ps.setString(1, computes);
                ps.setString(2, metric);
                ps.setInt(3, version);
            });
    }

    /**
     * #2890: the materialised metrics over {@code entities}, whose views say their tenant from here on and nothing else: a
     * version compiled before is no other definition than the same one applied again.
     */
    public void restateOver(Connection c, Collection<String> entities) throws SQLException {
        for (String entity : entities)
            for (StoredMetric s : store.overEntity(c, entity))
                if (s.materialize() && "valid".equals(s.status())) restate(c, s.name(), s.definitionVersion());
    }

    /** The metrics whose published view an earlier hub compiled: it does not say its tenant (#2890). */
    public List<String> withoutTheirTenant() {
        return Jdbc.query(adminDs, "MetricViewCompiler.withoutTheirTenant", "SELECT m.name FROM core.metric_manifest m JOIN "
            + "pg_catalog.pg_views v ON v.schemaname = '" + EntityViewCompiler.SCHEMA + "' AND v.viewname = '" + HubRelations.METRIC_VIEW
            + "' || lower(m.name) WHERE m.materialize AND v.definition NOT LIKE '%app.current_tenant%' ORDER BY m.name", ps -> {}, rs -> rs.getString(1));
    }

    /**
     * {@code metric}'s published view says its tenant, in place: the same columns, so what reads it stays. It reads stored
     * points, so neither its Entity nor its validity matters (#2890).
     */
    public void sayItsTenant(String metric, String lockWait) {
        String view = MetricCompiler.viewName(metric);
        Jdbc.transaction(adminDs, "MetricViewCompiler.sayItsTenant", c -> {
            Jdbc.update(c, "MetricViewCompiler.lockWait", "SET LOCAL lock_timeout = '" + lockWait + "'", ps -> {});
            // the row first, as an apply takes them
            Jdbc.queryOne(c, "MetricViewCompiler.held", "SELECT 1 FROM core.metric_manifest WHERE name = ? FOR UPDATE",
                ps -> ps.setString(1, metric), rs -> 1);
            String published = Jdbc.queryOne(c, "MetricViewCompiler.published", "SELECT pg_catalog.pg_get_viewdef(to_regclass(?))",
                ps -> ps.setString(1, view), rs -> Objects.requireNonNullElse(rs.getString(1), "")).orElse("");
            if (published.isEmpty() || published.contains("app.current_tenant")) return;   // dropped, or compiled meanwhile
            try (Statement st = c.createStatement()) {   // its WHERE is its last clause (MetricCompiler.publishedStatements)
                st.execute("CREATE OR REPLACE VIEW " + view + " WITH (security_invoker = true) AS "
                    + published.strip().replaceFirst(";$", "") + " AND g." + TenantRlsScope.OWN_ROWS);
            }
        });
    }

    /**
     * The view of a validated metric at {@code version}, on the caller's connection and in its transaction (required):
     * the readers' literal settings pinned first ({@link FilterSql#pinForInlining}), the statements run as plain
     * statements (a prepared one would read the {@code ?} of {@code ?|} as a placeholder), the view's comment
     * {@code lumnik metric v<version>}, its output types read back, and the definition row of that version, owned
     * as the manifest row of its name is (none when there is no row: shared).
     */
    public void compileOn(Connection c, Validated v, int version) throws SQLException {
        compileViews(c, v, version);
        String citation;
        try {
            Map<String, Object> cited = new LinkedHashMap<>(MetricCompiler.citation(v));
            if (v.m().materialize()) cited.put("computes", computed(c, v.m().name()));
            citation = JSON.writeValueAsString(cited);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a metric citation did not serialize", e);
        }
        Jdbc.update(c, "MetricViewCompiler.compileOn definition",
            "INSERT INTO core.metric_definition (name, version, citation, owner_tenant_id) VALUES (?, ?, ?::jsonb, "
            + "(SELECT owner_tenant_id FROM core.metric_manifest WHERE name = ?))", ps -> {
                ps.setString(1, v.m().name());
                ps.setInt(2, version);
                ps.setString(3, citation);
                ps.setString(4, v.m().name());
            });
    }

    /**
     * The view's name is free, or already this metric's own view (a comment {@code lumnik metric v...}, or a stored
     * manifest of the name, read before this apply writes its own): any other relation of {@code connector} holding it (a table, an index, a sequence, a
     * reporting view made by hand...) or a standalone type (enum, domain, range: {@code CREATE VIEW} creates a row
     * type of the same name) is refused, where {@code DROP VIEW IF EXISTS} would fail raw or take what is not ours.
     * The name of a materialised metric's compute view in {@code core} (#2156) likewise: free, or a view.
     */
    private static void requireNameFree(Connection c, String name, boolean hasManifest) {
        requireFree(c, EntityViewCompiler.SCHEMA, HubRelations.METRIC_VIEW + name, hasManifest);
        // core is the hub's own schema: a view under the compute view's name is only ever this metric's
        requireFree(c, MetricCompiler.COMPUTE_SCHEMA, MetricCompiler.COMPUTE_VIEW + name, true);
    }

    /** {@link #requireNameFree} of one name: a view is refused only when it is not a metric's and {@code ours} is false. */
    private static void requireFree(Connection c, String schema, String relname, boolean ours) {
        Jdbc.queryOne(c, "MetricViewCompiler.requireNameFree", "SELECT c.relkind FROM pg_catalog.pg_class c "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND c.relname = ? "
            + "AND (c.relkind <> 'v' OR (coalesce(pg_catalog.obj_description(c.oid, 'pg_class'), '') "
            + "NOT LIKE 'lumnik metric v%' AND NOT ?))",
            ps -> {
                ps.setString(1, schema);
                ps.setString(2, relname);
                ps.setBoolean(3, ours);
            }, rs -> rs.getString(1)).ifPresent(kind -> {
                throw new IllegalArgumentException("metadata.name: " + schema + "." + relname
                    + " is already taken by a " + kindName(kind) + "; choose another metric name");
            });
        if (Jdbc.exists(c, "MetricViewCompiler.requireNameFree type", "SELECT 1 FROM pg_catalog.pg_type t "
            + "WHERE t.typnamespace = ?::regnamespace AND t.typname = ? AND t.typrelid = 0", ps -> {
                ps.setString(1, schema);
                ps.setString(2, relname);
            }))
            throw new IllegalArgumentException("metadata.name: " + schema + "." + relname
                + " is already taken by a type; choose another metric name");
    }

    private static String kindName(String relkind) {
        return switch (relkind) {
            case "r", "p" -> "table";
            case "i", "I" -> "index";
            case "S" -> "sequence";
            case "v" -> "view";
            case "m" -> "materialized view";
            case "c" -> "composite type";
            case "f" -> "foreign table";
            default -> "relation";
        };
    }

    /** The entity a stored metric names, lower-case as its lock key; empty when there is no row. Takes no lock. */
    private static Optional<String> storedEntity(Connection c, String name) {
        return Jdbc.queryOne(c, "MetricViewCompiler.storedEntity", "SELECT lower(entity) FROM core.metric_manifest "
            + "WHERE name = ?", ps -> ps.setString(1, name), rs -> rs.getString(1));
    }

    /** The scope a stored metric has, empty when there is no row. Takes no lock. */
    private static Optional<String> storedScope(Connection c, String name) {
        return Jdbc.queryOne(c, "MetricViewCompiler.storedScope", "SELECT scope FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, name), rs -> rs.getString(1));
    }

    /** The output types as the view just compiled them: a number for every measure, a date or a timestamp for a date one. */
    private static void requireMeasureKinds(Validated v, Map<String, String> types) {
        v.kindByMeasure().forEach((name, kind) -> {
            ColumnKind out = ColumnKind.ofType(types.get(name));
            if (!(kind == MeasureKind.DATE ? out.temporal() : out.number()))
                throw new IllegalArgumentException("spec.measures." + name + " compiles to " + types.get(name)
                    + ", not a " + kind.name().toLowerCase(Locale.ROOT));
        });
    }

    /** What {@link #delete} did. */
    public sealed interface MetricDelete {

        /** Dropped, with the scope it had. */
        record Deleted(String scope) implements MetricDelete {}

        /** No metric this tenant owns under the name: gone, another owner's, or a shared one read but not owned. */
        record Absent() implements MetricDelete {}

        /** The metric's scope, read under its lock, is not one the caller holds: nothing touched. */
        record OutOfScope() implements MetricDelete {}
    }

    /**
     * Drops the view and the row of the metric this tenant would own by applying it ({@link ManifestOwner#of}); its
     * {@code metric_definition} rows stay, they are its history. Each attempt reads the entity, takes both locks in
     * their order and reads the row again: one that moved meanwhile to another entity rolls the attempt back and the
     * next starts over from the row as it now is, as {@link #apply} does, {@link #ATTEMPTS} times at most. The scope is
     * decided on that row, under the metric's lock, so a re-apply moving it while the delete waits is decided on its new
     * scope; the {@code DELETE} carries the grants too. {@code callerScopes} null is an unscoped caller. It refreshes no
     * schema card: the door refreshes cards, after this commit ({@code MetricsResource}).
     */
    public MetricDelete delete(long tenant, String name, Set<String> callerScopes) {
        Long owner = ManifestOwner.of(tenant);
        MetricDelete outcome = null;
        for (int attempt = 0; outcome == null; attempt++) {
            if (attempt == ATTEMPTS)
                throw new ChangedMeanwhile("metric " + name + " changed while deleting; retry");
            try {
                outcome = Jdbc.transaction(adminDs, "MetricViewCompiler.delete", c -> {
                    return deleteOnce(c, name, owner, callerScopes);
                });
            } catch (MovedWhileWaiting moved) {
                // the attempt rolled back, its locks with it: the next one reads the row again
            }
        }
        // the cards are the door's, after this commit (MetricsResource)
        return outcome;
    }

    /** One attempt of {@link #delete}, in its transaction; {@link MovedWhileWaiting} when the row moved under it. */
    private static MetricDelete deleteOnce(Connection c, String name, Long owner, Set<String> callerScopes)
        throws SQLException {
        Optional<Owned> first = owned(c, name, owner);
        if (first.isEmpty()) return new MetricDelete.Absent();
        EntityDefinitionLock.shared(c, first.get().entity());
        MetricDefinitionLock.exclusive(c, name);
        Optional<Owned> now = owned(c, name, owner);
        if (now.isEmpty()) return new MetricDelete.Absent();
        if (!now.get().entity().equals(first.get().entity())) throw new MovedWhileWaiting();
        String scope = now.get().scope();
        if (callerScopes != null && !callerScopes.contains(scope)) return new MetricDelete.OutOfScope();
        JoinedMetricGuard.refuseDelete(c, name, owner);
        // the views before the row, a build's own order (its LOCK, then its generation's foreign key on the row): the
        // other order closes a cycle with a build between the two, which the deadlock detector may break on the delete
        try (Statement st = c.createStatement()) {
            dropViews(st, name);
        }
        int deleted = Jdbc.update(c, "MetricViewCompiler.delete row", "DELETE FROM core.metric_manifest WHERE name = ? AND "
            + ManifestOwner.OWNED_BY + " AND (?::text[] IS NULL OR scope = ANY (?::text[]))", ps -> {
                ps.setString(1, name);
                ManifestOwner.bind(ps, 2, owner);
                ScopeGuardedUpsert.bindGrants(ps, 3, callerScopes);
            });
        // gone or moved meanwhile: the drop rolls back with the attempt, and the next one reads the row again
        if (deleted == 0) throw new MovedWhileWaiting();
        // its generations and obligations went with the row (V104's foreign keys); its watchers have nothing to read
        ProcessWatchStore.recheckWatchersOf(c, name);
        return new MetricDelete.Deleted(scope);
    }

    /** The metric {@code owner} holds under {@code name}: its entity, lower-case as its lock key, and its scope. */
    private record Owned(String entity, String scope) {}

    /** {@link Owned} of the row, when {@code owner} holds one under {@code name}; takes no lock. */
    private static Optional<Owned> owned(Connection c, String name, Long owner) {
        return Jdbc.queryOne(c, "MetricViewCompiler.owned", "SELECT lower(entity), scope FROM core.metric_manifest "
            + "WHERE name = ? AND " + ManifestOwner.OWNED_BY, ps -> {
                ps.setString(1, name);
                ManifestOwner.bind(ps, 2, owner);
            }, rs -> new Owned(rs.getString(1), rs.getString(2)));
    }

    /**
     * What the entity really has, for {@link MetricValidator}: names, scopes, match columns, domains and zone from its
     * stored manifest, read on {@code c} (under the caller's lock), and types from the catalogue of its view. Never a
     * card. An entity this tenant does not read, its own or a shared one, is a {@link NotFoundException}.
     */
    public EntityColumns columnsOf(Connection c, long tenant, String entity) {
        return columnsOf(c, tenant, entity, ManifestOwner.of(tenant));
    }

    /** {@link #columnsOf(Connection, long, String)} for a metric {@code owner} holds: its measures in its units. */
    public EntityColumns columnsOf(Connection c, long tenant, String entity, Long owner) {
        return columnsOf(c, entityOf(c, tenant, entity), UnitsStore.vocabulary(c, owner));
    }

    /** The stored manifest of an entity this tenant reads, read on {@code c}; any other is a {@link NotFoundException}. */
    EntityManifest entityOf(Connection c, long tenant, String entity) {
        if (entity == null) throw notFound("");
        String yaml = Jdbc.queryOne(c, "MetricViewCompiler.columnsOf", "SELECT yaml_text FROM connector.entity_manifest "
                + "WHERE name = ? AND " + ManifestOwner.READS, ps -> {
                ps.setString(1, entity.toLowerCase(Locale.ROOT));
                ps.setLong(2, tenant);
            }, rs -> rs.getString(1))
            .orElseThrow(() -> notFound(entity));
        return entityParser.parse(yaml);
    }

    /**
     * {@link #columnsOf(Connection, long, String)} of a manifest in hand, with the types of its view as {@code c} sees
     * it, its measures read in {@code vocabulary}: those of the metric's owner (#2541); the Entity's own units, in its
     * owner's.
     */
    static EntityColumns columnsOf(Connection c, EntityManifest m, Vocabulary vocabulary) {
        Set<String> canonical = Set.copyOf(m.canonicalColumns());
        Map<String, String> view = EntityViewCompiler.viewColumnTypes(c, m.name());
        Map<String, String> types = new HashMap<>(view);
        types.keySet().retainAll(canonical);
        Map<String, List<String>> domains = new HashMap<>();
        m.columns().forEach((column, meta) -> {
            if (canonical.contains(column) && !meta.values().isEmpty()) domains.put(column, meta.values());
        });
        Vocabulary entityVocabulary = EntityUnits.vocabulary(c, m);
        Map<String, UnitRef> units = UnitWarnings.unitsOf(m, entityVocabulary);   // a metric reads canonical columns
        units.keySet().retainAll(canonical);
        return new EntityColumns(m.name(), Set.copyOf(m.scopes()), types, domains,
            m.match() == null ? Set.of() : Set.copyOf(m.match()), m.sqlZone(), view.keySet(), units, vocabulary,
            entityVocabulary);
    }

    /** What an entity event did to one metric over it, for its caller to act on once it has committed. */
    public sealed interface MetricOutcome {

        /** The metric's name. */
        String name();

        /** The metric's scope, which an entity event never moves. */
        String scope();

        /** The tenant that owns the metric; {@code null}: shared, every tenant reads it. */
        Long owner();

        /** Compiled again over the entity's new view: valid. Its version is one more after an entity apply (semantic), the same
         * after a reshape (representational, #2156). */
        record Recompiled(String name, String scope, Long owner) implements MetricOutcome {}

        /**
         * No longer compiles over the entity: invalid with its reason, no view, its version kept. {@code wasValid}: it
         * was valid as the event found it, so this event turned it invalid.
         */
        record Invalidated(String name, String scope, Long owner, String reason, boolean wasValid)
            implements MetricOutcome {}
    }

    /** Test seam of an entity event: after {@link #dropOver} dropped the metric views, every lock still held. */
    private volatile ConnectionWork afterDropOver = c -> {};

    void afterDropOver(ConnectionWork w) {
        afterDropOver = w;
    }

    /**
     * Drops the view of every metric over {@code entity}, before the entity's own view is dropped: PostgreSQL refuses
     * to drop a view another reads (2BP01). On the entity event's connection, in its transaction, which holds the
     * entity's definition lock, exclusive; each metric's is taken here ({@link #lockedOver}). The metrics dropped, in
     * name order, for {@link #recompileOver} or {@link #invalidateOver} on the same transaction.
     */
    public List<StoredMetric> dropOver(Connection c, String entity) throws SQLException {
        List<StoredMetric> over = lockedOver(c, entity);
        if (!over.isEmpty()) {
            try (Statement st = c.createStatement()) {
                for (StoredMetric s : over) dropViews(st, s.name());
            }
        }
        afterDropOver.run(c);
        return over;
    }

    /**
     * Why a metric is compiled again (#2156): an entity apply may change what the number means, so it is a new version
     * ({@link #SEMANTIC}); a {@code reshape} only widens a column the engine guarantees compatible, so the views are
     * recreated under the same version ({@link #REPRESENTATIONAL}), unless an earlier hub compiled them by other rules.
     */
    public enum Recompilation { SEMANTIC, REPRESENTATIONAL }

    /**
     * Compiles every metric of {@code over}, what {@link #dropOver} dropped, again, the invalid ones too, from its stored
     * manifest, against the view the entity's apply has just rebuilt on {@code c}, in its transaction, under the locks
     * {@link #dropOver} took; each compilation pins the readers' literal settings itself ({@link #compileOn}). One
     * that compiles is valid, and at {@link Recompilation#SEMANTIC} one version more: the semantic version, #2156
     * ({@link Recompilation#REPRESENTATIONAL} keeps it, unless an earlier hub compiled it by other rules, {@link
     * CompiledRules}). One that no longer does (a column gone, a type changed, a scope the
     * entity no longer carries, an entity its owner does not read) is invalid with its reason: its view stays dropped
     * and its version as it was. So is one that fails in the database (a literal its column's new type cannot read):
     * each compilation runs under a savepoint, and its failure is rolled back alone. The entity is never refused for a
     * metric, as a SearchIndex never refuses it, whoever owns the metric.
     */
    public List<MetricOutcome> recompileOver(Connection c, EntityManifest entity, List<StoredMetric> over,
        Recompilation kind) throws SQLException {
        Objects.requireNonNull(entity, "entity");
        if (over.isEmpty()) return List.of();
        Long entityOwner = EntityViewCompiler.owner(c, entity.name());
        Map<Long, EntityColumns> columns = new HashMap<>();   // in each metric's owner's units: a shared entity's vary
        List<MetricOutcome> outcomes = new ArrayList<>();
        for (StoredMetric s : over) {
            EntityColumns e = columns.computeIfAbsent(s.owner(),
                owner -> columnsOf(c, entity, UnitsStore.vocabulary(c, owner)));
            outcomes.add(recompile(c, s, e, entityOwner, kind));
        }
        return outcomes;
    }

    /**
     * One metric of {@link #recompileOver}, under a savepoint: a failure, a refusal or the database's, rolls back this
     * metric's DDL and definition only (its view stays dropped), and the transaction goes on.
     */
    private MetricOutcome recompile(Connection c, StoredMetric s, EntityColumns columns, Long entityOwner,
        Recompilation kind) throws SQLException {
        // what the metric's apply would answer: a manifest is read by its owner, or shared (#2050)
        if (entityOwner != null && !entityOwner.equals(s.owner()))
            return invalidated(c, s, notFound(columns.entity()).getMessage());
        Savepoint savepoint = c.setSavepoint();
        try {
            Validated v = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(s.yaml()), columns);
            // #2483: a measure whose column now holds a known unit it cannot convert from (#2507) is invalid, its reason
            // the metric's to read
            v.waits().ifPresent(why -> {
                throw new IllegalArgumentException(why);
            });
            // an invalid metric served nothing at its old version, so what it becomes is a new definition whatever the
            // cause; and so is one compiled by other rules (#2710, #2711): its figures move, its shape or not
            boolean semantic = kind == Recompilation.SEMANTIC || !"valid".equals(s.status()) 
                || !CompiledRules.stored(c, reader(s), s.name(), s.definitionVersion()).equals(CompiledRules.of(v));
            int version = semantic ? s.definitionVersion() + 1 : s.definitionVersion();
            if (semantic) compileOn(c, v, version);
            else recompileSame(c, v, version);
            requireJoinsKept(c, s, v.m());
            // a new meaning of a materialised metric owes its universe a build; a representational recompile owes none
            if (semantic && v.m().materialize())
                refreshes.requestUniverse(c, s.name(), s.owner(), version, "apply");
            store.markValid(c, s.name(), version);
            c.releaseSavepoint(savepoint);
            return new MetricOutcome.Recompiled(s.name(), s.scope(), s.owner());
        } catch (SQLException | RuntimeException failed) {
            try {
                c.rollback(savepoint);
            } catch (SQLException rollback) {
                // the transaction is not ours to go on with: the entity apply fails, naming what failed first
                rollback.addSuppressed(failed);
                throw rollback;
            }
            // a refusal says all; anything else keeps its class and stack in the log, its reason says the label (#2658)
            if (!isRefusal(failed)) LOG.warnf(failed, "metric %s: compiling it over its entity failed", s.name());
            return invalidated(c, s, reasonOf(failed));
        }
    }

    /** A tenant that reads the metric: its owner, the hub's own for a shared one. */
    private static long reader(StoredMetric s) {
        return s.owner() == null ? DeploymentTenancy.HUBADMIN_TENANT : s.owner();
    }

    /**
     * #2288: a metric compiled again over its entity keeps what the Entities joining it read, or is invalid with the
     * reason (the entity is never refused for a metric): its definition is the same, so only its types can have moved.
     */
    private void requireJoinsKept(Connection c, StoredMetric s, MetricManifest m) {
        if (!m.materialize()) return;
        try {
            JoinedMetricGuard.requireKept(c, reader(s), store, m, Optional.empty(), MetricJoiners.of(c, s.name(), s.owner()));
        } catch (MetricJoinedException broken) {
            throw new IllegalArgumentException(broken.getMessage(), broken);   // the reason an invalid metric gives
        }
    }

    /**
     * What an invalid metric says it failed on, never blank (V103 wants a reason on every invalid row): a refusal's own
     * message, which quotes the manifest at most; for anything else, a database failure above all, only its SQLSTATE, or
     * the label alone ({@link Jdbc#failureTextForReader}): a driver's text quotes values ({@code 22P02} the literal it
     * could not read), and a class is the log's (#2658).
     */
    static String reasonOf(Exception e) {
        return isRefusal(e) ? e.getMessage() : Jdbc.failureTextForReader("compiling the metric over its entity", e);
    }

    /** A refusal the hub wrote: an {@link IllegalArgumentException} with a message and no database failure. */
    private static boolean isRefusal(Exception e) {
        return e instanceof IllegalArgumentException && Text.present(e.getMessage()) && Jdbc.sqlStateOf(e) == null;
    }

    private MetricOutcome invalidated(Connection c, StoredMetric s, String reason) {
        store.markInvalid(c, s.name(), reason);
        refreshes.forget(c, s.name());
        return new MetricOutcome.Invalidated(s.name(), s.scope(), s.owner(), reason, "valid".equals(s.status()));
    }

    /**
     * Marks every metric of {@code over}, what {@link #dropOver} dropped, invalid with {@code reason}, stripped, on the
     * same connection and transaction; their versions stay. A blank reason is refused. What became of each, for the
     * caller to act on once it has committed.
     */
    public List<MetricOutcome> invalidateOver(Connection c, List<StoredMetric> over, String reason) {
        if (Text.blank(reason)) throw new IllegalArgumentException("an invalidation names its reason");
        List<MetricOutcome> outcomes = new ArrayList<>();
        for (StoredMetric s : over) outcomes.add(invalidated(c, s, reason.strip()));
        return outcomes;
    }

    /** Both views a metric may have, its published one first: whichever it has, materialised or not. */
    private static void dropViews(Statement st, String name) throws SQLException {
        st.execute("DROP VIEW IF EXISTS " + MetricCompiler.viewName(name));
        st.execute("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(name));
    }

    /**
     * The metrics over {@code entity} (case-insensitive, never stripped), read once and each locked exclusively in name
     * order. No second read under those locks: the entity's exclusive lock, already held, keeps any metric from moving
     * to or from it meanwhile, since a metric apply or delete takes the shared lock of every entity it touches first.
     */
    private List<StoredMetric> lockedOver(Connection c, String entity) {
        List<StoredMetric> over = store.overEntity(c, entity);
        for (StoredMetric s : over) MetricDefinitionLock.exclusive(c, s.name());
        return over;
    }

    private static NotFoundException notFound(String entity) {
        return new NotFoundException("spec.source.entity: no entity '" + entity + "' on this hub");
    }
}
