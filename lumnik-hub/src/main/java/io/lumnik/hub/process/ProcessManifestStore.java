package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.tenant.ManifestOwner;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Persists kind:Process manifests (per-tenant; RLS on the app DS, tenant bound here on admin). */
@ApplicationScoped
public class ProcessManifestStore {

    private static final Logger LOG = Logger.getLogger(ProcessManifestStore.class);

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private static final ProcessManifestParser PARSER = new ProcessManifestParser();

    /**
     * Exactly one of {@code onTable} and {@code onMetric} (#2212) is set. {@code revision} is the row's: every apply,
     * enable and disable takes a new one, so an evaluation can tell a rule it holds from the one stored now (#2287); 0
     * for a manifest not read from its row.
     */
    public record StoredProcess(String name, String scope, String onTable, List<String> when,
                                String emitType, String emitMessage, List<String> emitFields, String emitKey,
                                boolean enabled, String onMetric, long revision, Roll roll,
                                BandTable bands, String hold, DecisionMembers members, HeldBy heldBy) {

        /** A Process no other holds (#2425). */
        public StoredProcess(String name, String scope, String onTable, List<String> when,
                             String emitType, String emitMessage, List<String> emitFields, String emitKey,
                             boolean enabled, String onMetric, long revision, Roll roll, BandTable bands, String hold,
                             DecisionMembers members) {
            this(name, scope, onTable, when, emitType, emitMessage, emitFields, emitKey, enabled, onMetric, revision,
                roll, bands, hold, members, null);
        }

        /** A Process naming no members (#2426). */
        public StoredProcess(String name, String scope, String onTable, List<String> when,
                             String emitType, String emitMessage, List<String> emitFields, String emitKey,
                             boolean enabled, String onMetric, long revision, Roll roll, BandTable bands, String hold) {
            this(name, scope, onTable, when, emitType, emitMessage, emitFields, emitKey, enabled, onMetric, revision,
                roll, bands, hold, null);
        }

        /** A Process with no hold (#2435). */
        public StoredProcess(String name, String scope, String onTable, List<String> when,
                             String emitType, String emitMessage, List<String> emitFields, String emitKey,
                             boolean enabled, String onMetric, long revision, Roll roll, BandTable bands) {
            this(name, scope, onTable, when, emitType, emitMessage, emitFields, emitKey, enabled, onMetric, revision,
                roll, bands, null);
        }

        /** A Process with no table of bands (#2301). */
        public StoredProcess(String name, String scope, String onTable, List<String> when,
                             String emitType, String emitMessage, List<String> emitFields, String emitKey,
                             boolean enabled, String onMetric, long revision, Roll roll) {
            this(name, scope, onTable, when, emitType, emitMessage, emitFields, emitKey, enabled, onMetric, revision,
                roll, null);
        }

        /** A Process with no roll (#2304). */
        public StoredProcess(String name, String scope, String onTable, List<String> when,
                             String emitType, String emitMessage, List<String> emitFields, String emitKey,
                             boolean enabled, String onMetric, long revision) {
            this(name, scope, onTable, when, emitType, emitMessage, emitFields, emitKey, enabled, onMetric, revision,
                null, null);
        }

        /** The declared table, or a {@code when} as the one-band case of its own message and fields. */
        public BandTable table() {
            return bands != null ? bands
                : new BandTable(List.of(new BandTable.Band(null, when, emitMessage, emitFields)), null,
                    BandTable.Descent.SILENT);
        }
    }

    /** A stored Process with its id: what a metric watch is keyed by (V108). */
    public record Watching(UUID id, StoredProcess process) {}

    /** A Process on a metric, as its row names it, before its manifest is read (#2212). */
    public record MetricTarget(UUID id, String name) {}

    /**
     * The Processes that read landed rows: a Process on a metric reads no run's rows, so it is no part of what a run
     * reports as evaluated (#1351, #2212).
     */
    public static final String ROW_PROCESSES = "on_metric IS NULL";

    private static final String UPSERT_SQL = "INSERT INTO core.process_manifest "
        + "(tenant_id, name, yaml_text, scope, on_table, on_metric, emit_type) VALUES (?, ?, ?, ?, ?, ?, ?) "
        + "ON CONFLICT (tenant_id, name) DO UPDATE SET yaml_text = EXCLUDED.yaml_text, "
        + "scope = EXCLUDED.scope, on_table = EXCLUDED.on_table, on_metric = EXCLUDED.on_metric, "
        + "emit_type = EXCLUDED.emit_type, "
        + "updated_at = NOW(), revision = nextval('core.process_manifest_revision_seq') "
        // The predicate reads the EXISTING row — which in a DO UPDATE is the one spelled with the
        // table name, `excluded` being the row we proposed.
        + "WHERE (?::text[] IS NULL OR core.process_manifest.scope = ANY (?::text[]))";

    /**
     * Upsert this process, refusing to overwrite a name the caller's grants do not reach.
     *
     * <p>{@code callerScopes} is an authorization predicate, not a filter ({@code null} = unscoped
     * caller, tenant-wide); {@link ScopeGuardedUpsert} says why the door's earlier check is not
     * enough on its own, and do not "simplify" this one away on the grounds that the door already
     * asked. Re-homing a process takes its emitted text with it.
     *
     * <p>One statement, so autocommit IS the unit of work.
     */
    public ScopeGuardedUpsert upsert(long tenantId, ProcessManifest m, String yamlText,
                                     Set<String> callerScopes) {
        return ScopeGuardedUpsert.of(Jdbc.update(adminDs, "ProcessManifestStore.upsert", UPSERT_SQL,
            upsertBinder(tenantId, m, yamlText, callerScopes)));
    }

    /** {@link #upsert} on the caller's connection, in its transaction: a metric Process's baseline rides with it. */
    public ScopeGuardedUpsert upsert(Connection c, long tenantId, ProcessManifest m, String yamlText,
                                     Set<String> callerScopes) {
        return ScopeGuardedUpsert.of(Jdbc.update(c, "ProcessManifestStore.upsert", UPSERT_SQL,
            upsertBinder(tenantId, m, yamlText, callerScopes)));
    }

    private static Jdbc.Binder upsertBinder(long tenantId, ProcessManifest m, String yamlText, Set<String> callerScopes) {
        return ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, m.name());
            ps.setString(3, yamlText);
            ps.setString(4, m.scope());
            ps.setString(5, m.onTable());
            ps.setString(6, m.onMetric());
            ps.setString(7, m.emitType());
            ScopeGuardedUpsert.bindGrants(ps, 8, callerScopes);
        };
    }

    /** The id of a stored Process, read on the caller's connection. */
    public UUID idOf(Connection c, long tenantId, String name) {
        return Jdbc.queryOne(c, "ProcessManifestStore.idOf",
            "SELECT id FROM core.process_manifest WHERE tenant_id = ? AND name = ?", ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, name);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /**
     * The tenant's enabled Processes on one metric, from their columns alone: a manifest that cannot be read is found
     * here, and fails in its own evaluation, where it becomes a dead letter of its own (#2212).
     */
    public List<MetricTarget> enabledOnMetric(long tenantId, String metric) {
        return Jdbc.query(adminDs, "ProcessManifestStore.enabledOnMetric",
            "SELECT id, name FROM core.process_manifest WHERE tenant_id = ? AND enabled AND on_metric = ? ORDER BY name",
            ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, metric);
            }, rs -> new MetricTarget(rs.getObject(1, UUID.class), rs.getString(2)));
    }

    /** Every row Process's watch phase of the tenant, by Process (#2287): what {@code lm process list} shows. */
    public Map<UUID, RowWatchStore.Phased> rowPhases(long tenantId) {
        return Jdbc.transaction(adminDs, "ProcessManifestStore.rowPhases", c -> {
            return RowWatchStore.phases(c, tenantId);
        });
    }

    /** One Process by id, enabled or not; a manifest that cannot be read throws, it is never left out in silence. */
    public Optional<Watching> findWatching(Connection c, long tenantId, UUID id) {
        return watching(c, "id = ?", ps -> {
            ps.setLong(1, tenantId);
            ps.setObject(2, id);
        });
    }

    /** {@link #findWatching(Connection, long, UUID)} by name; empty when it was removed. */
    Optional<Watching> findWatching(Connection c, long tenantId, String name) {
        return watching(c, "name = ?", ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, name);
        });
    }

    private static Optional<Watching> watching(Connection c, String which, Jdbc.Binder binder) {
        return Jdbc.queryOne(c, "ProcessManifestStore.findWatching", "SELECT id, yaml_text, enabled, revision "
            + "FROM core.process_manifest WHERE tenant_id = ? AND " + which, binder,
            rs -> new Watching(rs.getObject(1, UUID.class), stored(rs.getString(2), rs.getBoolean(3), rs.getLong(4))));
    }

    /**
     * One Process by name on {@code c}, enabled or not, with its revision: what a closed period's tier names (#2302), read
     * in the close's own snapshot. A manifest that cannot be read throws.
     */
    public Optional<StoredProcess> findByName(Connection c, long tenantId, String name) {
        return byName(c, tenantId, name);
    }

    /** {@link #findByName}, for a reader holding no store: a decision judging its parent (#2425). */
    static Optional<StoredProcess> byName(Connection c, long tenantId, String name) {
        return Jdbc.queryOne(c, "ProcessManifestStore.findByName",
            "SELECT yaml_text, enabled, revision FROM core.process_manifest WHERE tenant_id = ? AND name = ?", ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, name);
            }, rs -> stored(rs.getString(1), rs.getBoolean(2), rs.getLong(3)));
    }

    /**
     * The scope one process was declared in, if it exists. Read BEFORE the yaml so the scope
     * boundary can refuse without the caller ever touching a manifest they may not hold.
     */
    public Optional<String> findScope(long tenantId, String name) {
        String sql = "SELECT scope FROM core.process_manifest WHERE tenant_id = ? AND name = ?";
        return Jdbc.queryOne(adminDs, "ProcessManifestStore.findScope", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, name);
        }, rs -> rs.getString(1));
    }

    /** The stored manifest yaml for one process, if it exists — the TUI edit round-trip. */
    public Optional<String> findYaml(long tenantId, String name) {
        String sql = "SELECT yaml_text FROM core.process_manifest WHERE tenant_id = ? AND name = ?";
        return Jdbc.queryOne(adminDs, "ProcessManifestStore.findYaml", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, name);
        }, rs -> rs.getString(1));
    }

    /** Removes one process for good; true when this call removed it. Existence is the caller's
     *  question, answered by findScope. */
    public boolean delete(long tenantId, String name) {
        String sql = "DELETE FROM core.process_manifest WHERE tenant_id = ? AND name = ?";
        return Jdbc.update(adminDs, "ProcessManifestStore.delete", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, name);
        }) > 0;
    }

    /**
     * Flips the {@code enabled} column — the switch that decided whether a process fires and had
     * no hand to reach it. Like {@link #delete}, existence is already the caller's question.
     */
    public void setEnabled(long tenantId, String name, boolean enabled) {
        Jdbc.update(adminDs, "ProcessManifestStore.setEnabled", SET_ENABLED_SQL, setEnabledBinder(tenantId, name, enabled));
    }

    /**
     * Enables a Process on the caller's connection, only as it was judged, at {@code revision} ({@link #disableAsJudged}):
     * false when it changed since, and nothing is written. Its row is then held until the transaction ends.
     */
    static boolean enableAsJudged(Connection c, long tenantId, String name, long revision) {
        return Jdbc.update(c, "ProcessManifestStore.enableAsJudged", SET_ENABLED_SQL + " AND revision = ?", ps -> {
            setEnabledBinder(tenantId, name, true).bind(ps);
            ps.setLong(4, revision);
        }) == 1;
    }

    /**
     * A Process an Entity's apply judged unfit, disabled on the caller's connection (#2304) — only as it was judged, at
     * {@code revision}: every apply, enable, disable and re-create takes a new one from a sequence, so the revision alone
     * says it is still enabled on the view judged. Its id; empty when it changed since (applied again, moved, disabled,
     * deleted): another Process now, nothing is written.
     */
    static Optional<UUID> disableAsJudged(Connection c, long tenantId, String name, long revision) {
        return Jdbc.queryOne(c, "ProcessManifestStore.disableAsJudged", "UPDATE core.process_manifest SET enabled = false, "
            + "updated_at = NOW(), revision = nextval('core.process_manifest_revision_seq') WHERE tenant_id = ? "
            + "AND name = ? AND revision = ? RETURNING id", ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, name);
                ps.setLong(3, revision);
            }, rs -> rs.getObject(1, UUID.class));
    }

    /** Disables a Process still in {@code scope}, the one its caller was let in by; false when it moved or went meanwhile. */
    boolean disable(long tenantId, String name, String scope) {
        return Jdbc.update(adminDs, "ProcessManifestStore.disable", SET_ENABLED_SQL + " AND scope = ?", ps -> {
            setEnabledBinder(tenantId, name, false).bind(ps);
            ps.setString(4, scope);
        }) == 1;
    }

    private static final String SET_ENABLED_SQL = "UPDATE core.process_manifest SET enabled = ?, updated_at = NOW(), "
        + "revision = nextval('core.process_manifest_revision_seq') WHERE tenant_id = ? AND name = ?";

    private static Jdbc.Binder setEnabledBinder(long tenantId, String name, boolean enabled) {
        return ps -> {
            ps.setBoolean(1, enabled);
            ps.setLong(2, tenantId);
            ps.setString(3, name);
        };
    }

    /**
     * The tenant's Processes, by name, each with its id: a metric Process's watch is keyed by it (#2212). A stored
     * manifest that cannot be read is left out and said, as {@code query()} does.
     */
    public List<Watching> listWatching(long tenantId) {
        return readable("ProcessManifestStore.listWatching",
            "SELECT id, yaml_text, enabled, revision FROM core.process_manifest WHERE tenant_id = ? ORDER BY name",
            ps -> ps.setLong(1, tenantId),
            rs -> new Watching(rs.getObject(1, UUID.class), stored(rs.getString(2), rs.getBoolean(3), rs.getLong(4))));
    }

    /** The names of the tenant's enabled row Processes whose scope no longer carries their table (#2729). */
    public Set<String> outOfScope(long tenantId) {
        return Set.copyOf(Jdbc.query(adminDs, "ProcessManifestStore.outOfScope", "SELECT p.name FROM core.process_manifest p "
            + "WHERE p.tenant_id = ? AND p.enabled AND p." + ROW_PROCESSES + " AND NOT ("
            + TableScope.carries("p.scope", "p.on_table", "p.tenant_id") + ")",
            ps -> ps.setLong(1, tenantId), rs -> rs.getString(1)));
    }

    /** Whether the stored Process watches a metric (#2212): read from its column, its manifest not parsed. */
    public boolean onMetric(long tenantId, String name) {
        return Jdbc.exists(adminDs, "ProcessManifestStore.onMetric", "SELECT 1 FROM core.process_manifest "
            + "WHERE tenant_id = ? AND name = ? AND on_metric IS NOT NULL", ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, name);
            });
    }

    /**
     * The row Processes on the tables of a {@code text[]} bound twice by {@link #bindReading}: those that read what a run
     * writes (#2391). A null array is every row Process of the tenant.
     */
    public static final String READING = ROW_PROCESSES + " AND (?::text[] IS NULL OR on_table = ANY (?::text[]))";

    /** Binds {@link #READING}'s array at {@code first} and the next place; {@code tables} null: every row Process. */
    public static void bindReading(PreparedStatement ps, int first, List<String> tables) throws SQLException {
        bindTables(ps, first, tables);
        bindTables(ps, first + 1, tables);
    }

    /** {@code tables} as one {@code text[]} at {@code index}, or a SQL NULL: a run's {@code process_readers} (V139). */
    public static void bindTables(PreparedStatement ps, int index, List<String> tables) throws SQLException {
        if (tables == null) ps.setNull(index, Types.ARRAY);
        else ps.setArray(index, ps.getConnection().createArrayOf("text", tables.toArray()));
    }

    /**
     * The tenant's row processes on {@code tables} as one value (#1351, #2391): whether any is enabled, and the
     * fingerprint of their revisions — every apply, re-apply, enable and disable takes a fresh one from a sequence, and a
     * removal drops one, so two equal fingerprints mean no such process changed in between. No clock is involved: the
     * database orders the revisions. {@code tables} null: every row process of the tenant.
     */
    public ProcessSet processSet(long tenantId, List<String> tables) {
        return Jdbc.queryOne(adminDs, "ProcessManifestStore.processSet",
                "SELECT COALESCE(bool_or(enabled), false), " + FINGERPRINT
                    + " FROM core.process_manifest WHERE tenant_id = ? AND " + READING,
                ps -> {
                    ps.setLong(1, tenantId);
                    bindReading(ps, 2, tables);
                }, rs -> new ProcessSet(rs.getBoolean(1), rs.getString(2))).orElseThrow();
    }

    public record ProcessSet(boolean anyEnabled, String fingerprint) {}

    /**
     * #2422: whether an enabled process on {@code tables} holds a subject parked — read by the consumer, not decided yet,
     * its watch reading every row (a reset, a clock's run, #2409). Any one, whatever event parked it: a parked row keeps
     * its event's id, not its place in the outbox's (xact, id) order, so no comparison with a run's mark can be trusted.
     * {@code tables} null: every row process of the tenant.
     */
    public boolean anyParked(long tenantId, List<String> tables) {
        return Jdbc.queryOne(adminDs, "ProcessManifestStore.anyParked",
                "SELECT EXISTS (SELECT 1 FROM core.process_row_parked WHERE tenant_id = ? AND process_id IN (SELECT id "
                    + "FROM core.process_manifest WHERE tenant_id = ? AND enabled AND " + READING + "))",
                ps -> {
                    ps.setLong(1, tenantId);
                    ps.setLong(2, tenantId);
                    bindReading(ps, 3, tables);
                }, rs -> rs.getBoolean(1)).orElse(false);
    }

    /**
     * The fingerprint over {@code core.process_manifest} rows of one tenant — one expression, so the
     * run queue's start (a single UPDATE) computes exactly what {@link #processSet} does.
     */
    public static final String FINGERPRINT =
            "md5(COALESCE(string_agg(revision::text, ',' ORDER BY revision), ''))";

    /** Enabled processes listening on this table — the ProcessConsumer's per-event lookup. */
    public List<StoredProcess> findEnabledFor(long tenantId, String table) {
        return query("SELECT yaml_text, enabled, revision FROM core.process_manifest "
                   + "WHERE tenant_id = ? AND on_table = ? AND enabled",
                ps -> { ps.setLong(1, tenantId); ps.setString(2, table); });
    }

    /** {@code LIKE} for an entity view's name: the prefix's underscore is a wildcard, so it is escaped. */
    private static final String ENTITY_VIEW_LIKE = EntityViewCompiler.VIEW_PREFIX.replace("_", "\\_") + "%";

    /**
     * The tenant's enabled processes whose trigger is a fused entity view ({@code connector.v_*}, #1833): the
     * rows a change in one of the Entity's sources can reach.
     */
    public List<StoredProcess> findEnabledOnEntityViews(long tenantId) {
        return query("SELECT yaml_text, enabled, revision FROM core.process_manifest "
                   + "WHERE tenant_id = ? AND enabled AND on_table LIKE ?",
                ps -> { ps.setLong(1, tenantId); ps.setString(2, ENTITY_VIEW_LIKE); });
    }

    /** The entity views the tenant's enabled processes listen on, sorted — no manifest read: the emission gate asks it per batch. */
    public static List<String> enabledEntityViews(Connection c, long tenantId) {
        return Jdbc.query(c, "ProcessManifestStore.enabledEntityViews",
                "SELECT DISTINCT on_table FROM core.process_manifest WHERE tenant_id = ? AND enabled AND on_table LIKE ? ORDER BY 1",
                ps -> { ps.setLong(1, tenantId); ps.setString(2, ENTITY_VIEW_LIKE); }, rs -> rs.getString(1));
    }

    /** Every tenant's enabled entity views: the background index pass is not a request, it has no tenant. */
    public List<String> allEnabledEntityViews() {
        return Jdbc.query(adminDs, "ProcessManifestStore.allEnabledEntityViews",
                "SELECT DISTINCT on_table FROM core.process_manifest WHERE enabled AND on_table LIKE ?",
                ps -> ps.setString(1, ENTITY_VIEW_LIKE), rs -> rs.getString(1));
    }

    /** Does any tenant's enabled process listen on this entity view? */
    public boolean anyEnabledOn(String view) {
        return Jdbc.exists(adminDs, "ProcessManifestStore.anyEnabledOn",
                "SELECT 1 FROM core.process_manifest WHERE enabled AND on_table = ?", ps -> ps.setString(1, view));
    }

    /** A stored Process with its tenant. */
    record OfTenant(long tenant, StoredProcess process) {}

    /**
     * #2304: the enabled Processes on {@code view} of each tenant that reads its Entity — {@code owner}'s, every tenant's
     * for a shared one (null) — on {@code c}, by tenant, then name's bytes, the order a reset of the view's watches
     * takes them in. One that cannot be read is left out and said.
     */
    static List<OfTenant> enabledOn(Connection c, String view, Long owner) {
        return Jdbc.query(c, "ProcessManifestStore.enabledOn", "SELECT tenant_id, yaml_text, revision FROM "
            + "core.process_manifest WHERE enabled AND on_table = ? AND (?::bigint IS NULL OR tenant_id = ?) "
            + "ORDER BY tenant_id, name COLLATE \"C\"", ps -> {
                ps.setString(1, view);
                ManifestOwner.bind(ps, 2, owner);
                ManifestOwner.bind(ps, 3, owner);
            }, leniently(rs -> new OfTenant(rs.getLong(1), stored(rs.getString(2), true, rs.getLong(3)))))
            .stream().flatMap(Optional::stream).toList();
    }

    /** An enabled Process as its columns name it, its manifest unread. */
    record Enabled(long tenant, String name, String scope, long revision) {}

    /** #2746: {@link #enabledOn} from the columns alone: one this hub cannot read loses its view like the others. */
    static List<Enabled> namedOn(Connection c, String view, Long owner) {
        return Jdbc.query(c, "ProcessManifestStore.namedOn", "SELECT tenant_id, name, scope, revision FROM "
            + "core.process_manifest WHERE enabled AND on_table = ? AND (?::bigint IS NULL OR tenant_id = ?) "
            + "ORDER BY tenant_id, name COLLATE \"C\"", ps -> {
                ps.setString(1, view);
                ManifestOwner.bind(ps, 2, owner);
                ManifestOwner.bind(ps, 3, owner);
            }, rs -> new Enabled(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4)));
    }

    private List<StoredProcess> query(String sql, Jdbc.Binder binder) {
        return readable("ProcessManifestStore.query", sql, binder,
            rs -> stored(rs.getString(1), rs.getBoolean(2), rs.getLong(3)));
    }

    /** Each row the mapper reads, one that cannot be read left out ({@link #leniently}). */
    private <T> List<T> readable(String label, String sql, Jdbc.Binder binder, Jdbc.RowMapper<T> mapper) {
        return Jdbc.query(adminDs, label, sql, binder, leniently(mapper)).stream().flatMap(Optional::stream).toList();
    }

    /**
     * {@code mapper}, a stored manifest it cannot read (written by another version) left out and said: one broken
     * process must not take the others of its table with it, and the sweeper moves on whatever a consumer throws.
     */
    private static <T> Jdbc.RowMapper<Optional<T>> leniently(Jdbc.RowMapper<T> mapper) {
        return rs -> {
            try {
                return Optional.of(mapper.map(rs));
            } catch (RuntimeException e) {
                // the parser's words quote the text it choked on, and a manifest can hold customer data: the kind only
                LOG.errorf("a stored process cannot be read (%s) — it is left out", e.getClass().getSimpleName());
                LOG.debug("stored process read failure", e);
                return Optional.<T>empty();
            }
        };
    }

    /** A stored manifest's yaml, read as the process it declares. */
    static StoredProcess stored(String yaml, boolean enabled, long revision) {
        return stored(PARSER.parse(yaml), enabled, revision);
    }

    /** A parsed manifest as the process it declares: the apply door has parsed its body already. */
    static StoredProcess stored(ProcessManifest m, boolean enabled) {
        return stored(m, enabled, 0);
    }

    static StoredProcess stored(ProcessManifest m, boolean enabled, long revision) {
        return new StoredProcess(m.name(), m.scope(), m.onTable(), m.when(),
                m.emitType(), m.emitMessage(), m.emitFields(), m.emitKey(), enabled, m.onMetric(), revision, m.roll(),
                m.bands(), m.hold(), m.members(), m.heldBy());
    }
}
