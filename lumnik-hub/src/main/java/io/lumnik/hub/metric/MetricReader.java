package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.view.ViewDataReader;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Reads a metric's view as its reader may: the readonly pool, bound to the tenant ({@link TenantRlsScope}), in one
 * transaction of its own with a local statement timeout. The view is locked first ({@code ACCESS SHARE}, which its
 * {@code SELECT} grant allows): a re-apply's {@code DROP VIEW} waits until the commit, so the version its comment
 * carries, {@code lumnik metric v<N>}, its columns and its rows all belong to one view. Nothing under that lock borrows
 * another pool: a re-apply waiting for the view holds an admin connection, and a read waiting for one under the lock
 * would close a cycle PostgreSQL cannot see. The data-as-of is not read here: the caller reads it after this commit and
 * checks the version again, so it never dates one version's rows with another's view.
 *
 * <p>The transaction is {@code REPEATABLE READ} (#2156, {@code Jdbc.repeatableRead}): the availability check and the
 * rows share one snapshot, so a write that commits between the two reads shows in neither. The snapshot starts at the
 * transaction's first query, which comes after the {@code LOCK}: nothing that queries may move above the lock, or the
 * snapshot would predate the version it is meant to be consistent with.
 *
 * <p>A materialised metric's view reads {@code core.metric_generation} ({@link #materialisedOver}): its state is read
 * in that snapshot ({@link #inSnapshot}), then, after the commit, what its obligation says of it
 * ({@link MetricRefreshStore#advise}, the admin pool: never under the lock).
 */
@ApplicationScoped
public class MetricReader {

    private static final String VERSION_PREFIX = "lumnik metric v";

    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject MetricRefreshStore refreshes;

    /**
     * PostgreSQL's {@code undefined_table}: a metric view (or a compute view) gone before a {@link #lockShared} on it
     * resolved its name. What each caller makes of it is its own.
     */
    public static final String UNDEFINED_TABLE = "42P01";

    /**
     * Whether the view {@code regclass} (a {@code regclass} expression) reads {@code core.metric_generation}: a
     * materialised metric's published view does, a live one never. Read from the catalogue in the reader's snapshot,
     * under its lock on the view.
     */
    public static String materialisedOver(String regclass) {
        return "EXISTS (SELECT 1 FROM pg_catalog.pg_depend d JOIN pg_catalog.pg_rewrite w "
            + "ON w.oid = d.objid WHERE d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND w.ev_class = "
            + regclass + " AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass "
            + "AND d.refobjid = 'core.metric_generation'::pg_catalog.regclass)";
    }

    /**
     * {@code LOCK TABLE relation IN ACCESS SHARE MODE}, which a {@code SELECT} grant allows, as the statement
     * {@code label}: a utility statement, so it takes no snapshot, and a {@code REPEATABLE READ} snapshot taken by the
     * next query postdates the lock. A failure is thrown as {@link Jdbc#update} throws it; each caller keeps its own
     * policy over it.
     */
    public static void lockShared(Connection c, String label, String relation) {
        Jdbc.update(c, label, "LOCK TABLE " + relation + " IN ACCESS SHARE MODE", ps -> {});
    }

    /** Test seam (#2156): runs on the read's connection between the catalogue read and the {@code SELECT}. */
    volatile Jdbc.TxBody betweenReads = c -> {};

    /** Test seam (#2191): runs on the read's connection before the lock, the plan already built. */
    volatile Jdbc.TxBody beforeLock = c -> {};

    /** Test seam (#2191): runs on the read's connection between the distribution and the rows. */
    volatile Jdbc.TxBody betweenStatements = c -> {};

    /**
     * The view's columns and at most {@code cap} rows, ordered by every column; {@code truncated} when it cut. The
     * dimensions lead the view (its {@code by} columns, then its grain), so a cut keeps the first groups.
     * {@code definitionVersion} is the compilation the rows came from; {@code materialized} its state, empty for a live
     * metric; {@code distributions} every distribution of the plan's cuts (#2191), empty without a plan.
     */
    public record MetricRows(List<String> columns, List<Map<String, Object>> rows, boolean truncated,
                             int definitionVersion, Optional<Availability> materialized,
                             Optional<MetricDistributions.Distributions> distributions) {
        MetricRows withMaterialized(Availability state) {
            return new MetricRows(columns, rows, truncated, definitionVersion, Optional.of(state), distributions);
        }
    }

    /** The locked view carries another version than the plan was built from: nothing read with the plan's columns. */
    public static final class VersionMoved extends RuntimeException {
        VersionMoved() {
            super("the metric changed between its plan and its lock", null, false, false);
        }
    }

    /** The read's budget of SQL work was spent before its next statement: answered as its timeout. */
    public static final class BudgetSpent extends RuntimeException {
        BudgetSpent() {
            super("the metric's read spent its budget", null, false, false);
        }
    }

    /** A selected partition key's value does not read as the key's type; names the key, never the value. */
    public static final class KeyRefused extends IllegalArgumentException {
        KeyRefused(String key) {
            super(MetricDistributions.WITHIN + key + " does not read as the type of " + key);
        }
    }

    public MetricRows read(long tenant, String name, int cap) {
        return read(tenant, name, cap, Optional.empty());
    }

    /**
     * {@link #read(long, String, int)}, and with a {@code plan} its distributions, in the same snapshot; a selector
     * narrows the rows to its class in its partition, largest first. The version is checked against the plan right
     * after the lock, before any statement that uses the plan's columns ({@link VersionMoved}). Every statement shares
     * one budget, {@link ViewDataReader#TIMEOUT_S} from the read's start: each gets what is left ({@link BudgetSpent}).
     */
    public MetricRows read(long tenant, String name, int cap, Optional<MetricDistributions.Plan> plan) {
        String view = MetricCompiler.viewName(name);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ViewDataReader.TIMEOUT_S);
        MetricRows read = Jdbc.transaction(readonlyDs, "MetricReader.read", c -> {
            Jdbc.repeatableRead(c);
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            budget(c, deadline);
            beforeLock.run(c);
            lockShared(c, "MetricReader.read lock", view);
            // one catalogue round trip: the version comment, the column count and the kind of the locked view
            record Catalogue(String comment, int width, boolean materialised) {}
            Catalogue cat = Jdbc.queryOne(c, "MetricReader.catalogue", "SELECT pg_catalog.obj_description(r, 'pg_class'), "
                + "(SELECT count(*) FROM pg_catalog.pg_attribute WHERE attrelid = r AND attnum > 0 AND NOT attisdropped), "
                + materialisedOver("r") + " FROM pg_catalog.to_regclass(?) r", ps -> ps.setString(1, view),
                rs -> new Catalogue(rs.getString(1), rs.getInt(2), rs.getBoolean(3))).orElseThrow();
            int version = version(cat.comment(), view);
            if (plan.isPresent() && plan.get().version() != version) throw new VersionMoved();
            int width = cat.width();
            Optional<Availability> state = cat.materialised()
                ? Optional.of(inSnapshot(c, tenant, name, version, false)) : Optional.empty();
            betweenReads.run(c);
            Optional<MetricDistributions.Distributions> distributions = Optional.empty();
            String where = "";
            List<Object> binds = List.of();
            String order = IntStream.rangeClosed(1, width).mapToObj(Integer::toString).collect(Collectors.joining(", "));
            if (plan.isPresent()) {
                MetricDistributions.Plan p = plan.get();
                budget(c, deadline);
                int limit = MetricDistributions.sqlLimit(p);
                List<Map<String, Object>> sqlRows = rows(c, MetricDistributions.distributionSql(p, view),
                    List.of(limit)).rows();
                distributions = Optional.of(MetricDistributions.assemble(p, sqlRows,
                    MetricDistributions.partitionsFitting(p), sqlRows.size() >= limit));
                betweenStatements.run(c);
                if (p.selector().isPresent()) {
                    Map<String, String> types = EntityViewCompiler.columnTypesOf(c, view);
                    budget(c, deadline);
                    checkKeys(c, p.selector().get(), types);
                    where = " WHERE " + MetricDistributions.rowsWhere(p, types);
                    binds = MetricDistributions.rowsBinds(p);
                    order = MetricDistributions.rowsOrder(p) + ", " + order;
                }
            }
            budget(c, deadline);
            List<Object> all = new ArrayList<>(binds);
            all.add(cap + 1);
            Read page = rows(c, "SELECT * FROM " + view + where + " ORDER BY " + order + " LIMIT ?", all);
            List<Map<String, Object>> rows = page.rows();
            boolean truncated = rows.size() > cap;
            return new MetricRows(page.columns(), truncated ? rows.subList(0, cap) : rows, truncated, version, state,
                distributions);
        });
        // committed: what the obligation says informs the state, never the rows
        return read.materialized().map(decided -> read.withMaterialized(refreshes.advise(tenant, name, decided)))
            .orElse(read);
    }

    /** {@code statement_timeout} for the next statement: what is left of the read's budget, at least a millisecond. */
    private static void budget(Connection c, long deadline) {
        long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (left < 1) throw new BudgetSpent();
        Jdbc.update(c, "MetricReader.read timeout", "SET LOCAL statement_timeout = '" + left + "ms'", ps -> {});
    }

    /** What a statement read: its column labels, and each row with every cell as {@link Jdbc#cell} gives it. */
    private record Read(List<String> columns, List<Map<String, Object>> rows) {}

    private static Read rows(Connection c, String sql, List<Object> binds) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < binds.size(); i++) ps.setObject(i + 1, binds.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) labels.add(md.getColumnLabel(i));
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= labels.size(); i++) row.put(labels.get(i - 1), Jdbc.cell(TemporalText.read(rs, i)));
                    rows.add(row);
                }
            }
        }
        return new Read(List.copyOf(labels), rows);
    }

    /**
     * Each given key value read as its type before the rows' statement, one statement per key, so a value PostgreSQL
     * refuses (SQLSTATE class {@code 22}) names its key, and never a fault of the view's own computation.
     */
    private static void checkKeys(Connection c, MetricDistributions.Selector s, Map<String, String> types)
            throws SQLException {
        for (Map.Entry<String, Optional<String>> k : s.within().entrySet()) {
            if (k.getValue().isEmpty()) continue;
            String cast = MetricDistributions.cast(types.get(k.getKey()));
            try (PreparedStatement ps = c.prepareStatement("SELECT " + cast)) {
                ps.setString(1, k.getValue().get());
                ps.executeQuery().close();
            } catch (SQLException e) {
                if (e.getSQLState() != null && e.getSQLState().startsWith("22")) throw new KeyRefused(k.getKey());
                throw e;
            }
        }
    }

    /**
     * A materialised metric's state for {@code tenant} at {@code version} ({@code null}: unreadable), on the reader's
     * connection, in its snapshot: the current generation's dates, or {@link Availability#NO_GENERATION} when there is
     * none at that version. Never inferred from an empty view. {@code withWindows} (#2319) also reads the generation's
     * {@code windows}, which only the Ask's citation says: no other reader pays for the column. Generation rows are
     * written once, so it is the very generation whose dates are read, in the same statement — with the source that
     * holds its {@code as_of} (#2400).
     */
    public static Availability inSnapshot(Connection c, long tenant, String metric, Integer version,
                                          boolean withWindows) {
        if (version == null) return Availability.NO_GENERATION;
        return Jdbc.queryOne(c, "MetricReader.generation", "SELECT as_of, computed_at, coverage_as_of, "
            + (withWindows ? "windows::text" : "NULL::text") + ", as_of_held_by::text, id, left_out::text "
            + "FROM core.metric_generation WHERE tenant_id = ? AND metric = ? AND definition_version = ? AND current", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
                ps.setInt(3, version);
            }, rs -> Availability.current(Jdbc.instant(rs, 1), Jdbc.instant(rs, 2), Jdbc.instant(rs, 3),
                rs.getString(4), HeldByNames.parse(rs.getString(5)), rs.getLong(6)).leavingOut(LeftOut.parse(rs.getString(7))))
            .orElse(Availability.NO_GENERATION);
    }

    /**
     * The result an Entity joining {@code metric} reads for {@code tenant} (#2288): its current generation whose points
     * carry their key, as the Entity's view joins it, whatever its version — on the reader's connection, in its
     * snapshot; {@link Availability#NO_GENERATION} when there is none, and every joined value reads empty. Its date is
     * held by the metric itself, by its id (#2400).
     */
    public static Availability joinedInSnapshot(Connection c, long tenant, String metric) {
        return Jdbc.queryOne(c, "MetricReader.joined", "SELECT as_of, computed_at, coverage_as_of, metric_id "
            + "FROM core.metric_generation WHERE " + JOINED, ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> Availability.current(Jdbc.instant(rs, 1), Jdbc.instant(rs, 2), Jdbc.instant(rs, 3), null,
                new HeldBy.Metric(rs.getObject(4, UUID.class))))
            .orElse(Availability.NO_GENERATION);
    }

    /** The generation an Entity's view joins, one owner for every reader of it: current, its points keyed (V122). */
    private static final String JOINED = "tenant_id = ? AND metric = ? AND current AND joinable";

    /**
     * The generation an Entity joining a metric reads: its id, its definition version, its {@code as_of}, its build,
     * and its {@code periods} windows by entry ({@link PeriodWindow}; null when it has none).
     */
    public record JoinedGeneration(long id, int definitionVersion, Instant asOf, Instant computedAt, JsonNode windows) {}

    /** A generation's stored windows ({@code jsonb} keeps no key order: the manifest's declares it); null for none. */
    static JsonNode windows(String stored) {
        return JsonNodes.readStored(stored, "a generation's windows are not JSON");
    }

    /**
     * {@link #joinedInSnapshot}'s generation itself (#2302: what a close cites of a joined metric), on the reader's
     * connection, in its snapshot; empty when the view joins none.
     */
    public static Optional<JoinedGeneration> joinedGeneration(Connection c, long tenant, String metric) {
        return Jdbc.queryOne(c, "MetricReader.joinedGeneration", "SELECT id, definition_version, as_of, computed_at, "
            + "windows::text FROM core.metric_generation WHERE " + JOINED, ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> new JoinedGeneration(rs.getLong(1), rs.getInt(2), Jdbc.instant(rs, 3), Jdbc.instant(rs, 4),
                windows(rs.getString(5))));
    }

    /**
     * #2349: {@link #joinedGeneration}'s id and {@code as_of} only, what dates a reader of the Entity, on the reader's
     * connection, in its snapshot; empty when the view joins none.
     */
    static Optional<MetricWatermark.Joined> joinedResult(Connection c, long tenant, String metric) {
        return Jdbc.queryOne(c, "MetricReader.joinedResult", "SELECT id, as_of, metric_id "
            + "FROM core.metric_generation WHERE " + JOINED, ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> new MetricWatermark.Joined(rs.getLong(1), Jdbc.instant(rs, 2), rs.getObject(3, UUID.class)));
    }

    /** A current generation: its id and when it was computed (#2242). */
    public record Generation(long id, Instant computedAt) {}

    /**
     * The current generation of {@code metric} for {@code tenant} at {@code version}, on the reader's connection, in its
     * snapshot (#2242): an Export names its file by this id and reads this generation's rows in the same snapshot.
     */
    public static Optional<Generation> currentGeneration(Connection c, long tenant, String metric, int version) {
        return Jdbc.queryOne(c, "MetricReader.currentGeneration", "SELECT id, computed_at FROM core.metric_generation "
            + "WHERE tenant_id = ? AND metric = ? AND definition_version = ? AND current", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
                ps.setInt(3, version);
            }, rs -> new Generation(rs.getLong(1), Jdbc.instant(rs, 2)));
    }

    /** The version a metric view's comment carries. Under the lock, none or a malformed one is a fault, not a race. */
    public static int version(String comment, String view) {
        if (comment == null || !comment.startsWith(VERSION_PREFIX))
            throw new IllegalStateException(view + " carries no metric version");
        try {
            return Integer.parseInt(comment.substring(VERSION_PREFIX.length()));
        } catch (NumberFormatException e) {
            throw new IllegalStateException(view + " carries no metric version", e);
        }
    }
}
