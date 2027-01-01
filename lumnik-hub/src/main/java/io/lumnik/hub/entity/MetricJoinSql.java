package io.lumnik.hub.entity;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricDefinitionLock;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.PeriodColumns;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.metric.PointKey;
import io.lumnik.hub.tenant.ManifestOwner;

import java.sql.Connection;
import io.lumnik.hub.sql.JsonbSql;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * #2288: the SQL of an Entity's metric joins. The Entity's body is wrapped once; each metric join reads the tenant's
 * current generation of the metric (at most one, the partial unique index of V104) and that generation's points, from
 * {@code core.metric_generation} and {@code core.metric_point} — never the published view, which the metric's apply
 * drops. A row meets its point by the point's stored key ({@link PointKey}), looked up by index.
 */
public final class MetricJoinSql {

    private MetricJoinSql() {
    }

    /**
     * What a compile needs of one joined metric: its measures' types ({@code format_type}) and its manifest, which says
     * the rest — its {@code by}, the measures a key without a point reads as 0, the role of each column of a periods
     * entry (#2304).
     */
    record JoinedMetric(Map<String, String> types, MetricManifest manifest) {

        /** Its {@code by}, in order: the parts of a point's key. */
        List<String> by() {
            return manifest.by();
        }

        /** The measures a key without a point reads as 0 (a sum, a count). */
        Set<String> zeroWhenAbsent() {
            return MetricJoiners.zeroWhenAbsent(manifest);
        }
    }

    /**
     * The joined metrics of {@code m} that are materialised, by name; one that is not, or is gone, is absent — the apply's
     * preflight names it before a compile ever reads this. A metric whose compute view is gone meanwhile is compiled from
     * the measures' types it had: a reshape of its entity drops it and compiles it again after the views built on that
     * entity, so {@code metricTypes} holds them, taken before; an invalid one is compiled from what the Entity's view
     * read ({@code previousView}). A key needs no type here: the Entity meets it by its own columns' ({@link PointKey}).
     */
    static Map<String, JoinedMetric> read(Connection c, EntityManifest m, Map<String, String> previousView,
                                          Map<String, Map<String, String>> metricTypes) {
        Map<String, JoinedMetric> joined = new HashMap<>();
        for (EntityManifest.MetricJoin j : m.metricJoins()) {
            Jdbc.queryOne(c, "MetricJoinSql.read", "SELECT yaml_text FROM core.metric_manifest WHERE name = ? AND materialize",
                ps -> ps.setString(1, j.metric()), rs -> rs.getString(1))
                .map(MetricManifestParser.INSTANCE::parse)
                .ifPresent(metric -> joined.put(j.metric(),
                    new JoinedMetric(typesOf(c, metric, j, previousView, metricTypes), metric)));
        }
        return joined;
    }

    private static Map<String, String> typesOf(Connection c, MetricManifest metric, EntityManifest.MetricJoin j,
                                               Map<String, String> previousView, Map<String, Map<String, String>> metricTypes) {
        Map<String, String> types = EntityViewCompiler.columnTypesOf(c, MetricCompiler.computeViewName(metric.name()));
        if (!types.isEmpty()) return types;
        Map<String, String> before = metricTypes.getOrDefault(metric.name(), Map.of());
        if (!before.isEmpty()) return before;   // a reshape dropped it a moment ago: its types as they were
        Map<String, String> kept = new HashMap<>();
        j.map().forEach((measure, canonical) -> kept.put(measure, previousView.getOrDefault(canonical, "text")));
        return kept;
    }

    /**
     * What the apply of {@code m} requires, on the apply's transaction, after the Entity's own lock: no cycle through what
     * it reads, no metric's values, formula or span read through another Entity's view — asked of every Entity — then, for its own metric
     * joins, each metric's definition held shared until the commit (its write waits, against a delete or a re-apply), and per join a valid metric of the Entity's own owner that
     * {@link MetricJoiners#mismatch} finds nothing against, whose keys meet the Entity's columns.
     */
    static void preflight(Connection c, EntityManifest m, long tenant, MetricStore store, Set<String> callerScopes) {
        MetricDefinitionLock.sharedJoinedBy(c, m);
        // first of all: a metric of a scope a bound caller does not hold is answered as one that does not exist, before
        // any other answer could say something of it
        Map<String, StoredMetric> joined = new HashMap<>();
        for (EntityManifest.MetricJoin j : m.metricJoins())
            joined.put(j.metric(), store.find(c, tenant, j.metric())
                .filter(s -> callerScopes == null || callerScopes.contains(s.scope()))
                .orElseThrow(() -> new MetricJoinRefusedException("joins: metric '" + j.metric() + "' — no metric of that name")));
        MetricJoiners.cycleFrom(c, tenant, store, m).ifPresent(path -> {
            // a bound caller learns no name of the chain: it may pass through scopes it does not hold
            throw new MetricJoinRefusedException("joins: a cycle" + (callerScopes == null ? " — " + path : "")
                + ": a metric would be computed over an entity that reads it");
        });
        refuseMetricValuesReadThrough(c, m, tenant);
        if (m.metricJoins().isEmpty()) return;
        EntityViewCompiler.Sources sources = EntityViewCompiler.sources(c, m);
        for (EntityManifest.MetricJoin j : m.metricJoins()) {
            String at = "joins: metric '" + j.metric() + "'";
            StoredMetric stored = joined.get(j.metric());
            if (!Objects.equals(stored.owner(), ManifestOwner.of(tenant)))
                throw new MetricJoinRefusedException(at + " is shared: an Entity joins a metric of its own owner, a shared "
                    + "Entity a shared metric");
            if (stored.materialize() && !"valid".equals(stored.status()))
                // #2489: a metric waiting for its Entity's unit is not repaired by applying it again: say why
                throw new MetricJoinRefusedException(at + " is invalid: " + (stored.invalidReason() == null
                    ? "apply it again first" : stored.invalidReason()));
            MetricManifest metric = MetricManifestParser.INSTANCE.parse(stored.yaml());
            Map<String, String> types = EntityViewCompiler.columnTypesOf(c, MetricCompiler.computeViewName(j.metric()));
            MetricJoiners.mismatch(metric, types, m.scopes(), j).ifPresent(why -> {
                throw new MetricJoinRefusedException(at + ": " + why);
            });
            j.on().forEach((key, column) -> MetricJoiners.kindsDiffer(key, types.get(key), column,
                EntityViewCompiler.fusedType(m, sources, column)).ifPresent(why -> {
                    throw new MetricJoinRefusedException(at + ": " + why);
                }));
        }
    }

    /**
     * An Entity built on another's view maps none of that Entity's metric values: read through it, they would follow no
     * generation the reader can name (#2288, until a reader records it). Nor any of its formulas (#2300) or of its spans
     * (#2879), whose minutes move with the date their readings attest, a row changed or not.
     */
    static void refuseMetricValuesReadThrough(Connection c, EntityManifest m, long tenant) {
        for (ReadThrough read : readsThrough(c, m, tenant)) {
            String at = read.at() + " maps '" + read.column() + "'";
            String other = read.of().name();
            Optional<String> metric = read.of().metricOf(read.column());
            if (metric.isPresent())
                throw new MetricJoinRefusedException(at + ", which " + other + " joins from metric " + metric.get()
                    + ": an Entity does not read a metric's values through another yet");
            // #2300: a formula follows a joined column's limits
            if (read.of().formulaOf(read.column()).isPresent())
                throw new MetricJoinRefusedException(at + ", a formula of " + other + ", computed when its row is read: an"
                    + " Entity does not read another's formulas yet");
            if (read.ofASpan())
                throw new MetricJoinRefusedException(at + ", a span of " + other + ", which moves with the date its readings"
                    + " attest: an Entity does not read another's spans yet");
        }
    }

    /**
     * Whether one of {@code entities} reads another's span: applied before {@link #refuseMetricValuesReadThrough} refused
     * it (#2879). A run of the readings that changed no row moves what it reads.
     */
    public static boolean readsAnothersSpan(Connection c, long tenant, Collection<String> entities) {
        return entities.stream().map(e -> MetricJoiners.storedEntity(c, tenant, e)).flatMap(Optional::stream)
            .anyMatch(m -> readsThrough(c, m, tenant).stream().anyMatch(ReadThrough::ofASpan));
    }

    /** A column that an Entity's source or lookup, {@code at}, reads in the view of another, {@code of}. */
    private record ReadThrough(String at, String column, EntityManifest of) {

        boolean ofASpan() {
            return of.spanColumns().contains(column);
        }
    }

    private static List<ReadThrough> readsThrough(Connection c, EntityManifest m, long tenant) {
        List<ReadThrough> read = new ArrayList<>();
        for (int i = 0; i < m.sources().size(); i++) {
            EntityManifest.Source s = m.sources().get(i);
            readsThrough(c, tenant, s.table(), s.map().keySet(), "sources[" + i + "]", read);
        }
        for (EntityManifest.Join j : m.joins()) {
            List<String> columns = new ArrayList<>(j.map().keySet());
            columns.add(j.to());
            readsThrough(c, tenant, j.table(), columns, "joins: table " + j.table(), read);
        }
        return read;
    }

    private static void readsThrough(Connection c, long tenant, String table, Collection<String> columns, String at,
                                     List<ReadThrough> read) {
        String entity = EntityViewCompiler.entityNameFromView(EntityViewCompiler.SCHEMA + "." + table);
        if (entity == null) return;
        MetricJoiners.storedEntity(c, tenant, entity)
            .ifPresent(of -> columns.forEach(column -> read.add(new ReadThrough(at, column, of))));
    }

    /**
     * {@code body} (the fused view, its lookups joined) with each metric join's values and metadata after its columns,
     * each row's point looked up by its key on the index of V122.
     */
    static String wrap(EntityManifest m, String body, EntityViewCompiler.Sources sources) {
        StringBuilder select = new StringBuilder("WITH based AS (").append(body).append(")\nSELECT b.*");
        StringBuilder from = new StringBuilder("\nFROM based b");
        for (int k = 0; k < m.metricJoins().size(); k++) {
            EntityManifest.MetricJoin j = m.metricJoins().get(k);
            JoinedMetric metric = sources.metrics().get(j.metric());
            if (metric == null)
                throw new IllegalStateException("joins: metric " + j.metric() + " is not a materialised metric");
            String g = "mg" + k;
            String p = "mp" + k;
            // a group of nothing reads 0 only for a row that has its whole key: a row without one meets no group at all
            StringBuilder keyed = new StringBuilder();
            for (String column : j.on().values()) keyed.append(" AND b.").append(quoteIdent(column)).append(" IS NOT NULL");
            String noGroup = g + ".id IS NOT NULL AND " + p + ".generation_id IS NULL" + keyed;
            // a row that read one group, or none: never one of no result, an empty or an ambiguous key
            String oneOrNone = p + ".measures IS NOT NULL OR " + noGroup;
            Map<String, PeriodColumn> windows = MetricJoiners.windowColumns(j, metric.manifest());
            Map<String, String> absent = absentRead(j, metric.manifest(), g + ".windows");
            Set<String> zero = metric.zeroWhenAbsent();
            // a window's bounds, days and coverage are the generation's, equal for every point of it (#2304): read
            // once, in the generation's one row below, as the view types them, the absent case's own SQL
            List<String> ofTheGeneration = new ArrayList<>();
            for (Map.Entry<String, String> e : j.map().entrySet()) {
                String type = PointKey.family(typeOf(metric, e.getKey()));
                PeriodColumn window = windows.get(e.getValue());
                String value;
                if (window != null && window.role().ofTheGeneration()) {
                    String column = "w" + ofTheGeneration.size();
                    ofTheGeneration.add(", (" + absentRead(window, zero, "windows") + ")::" + type + " AS " + column);
                    value = "CASE WHEN " + oneOrNone + " THEN " + g + "." + column + " END";
                } else {
                    String read = "(" + p + ".measures ->> " + quoteLiteral(e.getKey()) + ")::" + type;
                    String whenAbsent = absent.containsKey(e.getValue()) ? "(" + absent.get(e.getValue()) + ")::" + type
                        : zero.contains(e.getKey()) ? "0::" + type : null;
                    value = whenAbsent == null ? read : "CASE WHEN " + noGroup + " THEN " + whenAbsent + " ELSE " + read
                        + " END";
                }
                select.append(", ").append(value).append(" AS ").append(quoteIdent(e.getValue()));
            }
            EntityManifest.MetricJoin.METADATA.forEach((suffix, column) -> select.append(", ").append(g).append('.')
                .append(column).append(" AS ").append(quoteIdent("_" + j.metric() + "_" + suffix)));
            boolean windowed = !absent.isEmpty();   // the generation's windows ride along, hidden, for a joined window
            if (windowed)
                select.append(", CASE WHEN ").append(oneOrNone).append(" THEN ").append(g).append(".windows END AS ")
                    .append(quoteIdent(EntityManifest.MetricJoin.windowsColumn(j.metric())));
            // the reader's own tenant, said once more beside RLS: a reader without one (the admin pool) joins nothing; a
            // generation built before its points carried a key reads as none (V122)
            from.append("\nLEFT JOIN (SELECT ").append(String.join(", ", EntityManifest.MetricJoin.METADATA.values()))
                .append(windowed ? ", windows" : "")
                .append(String.join("", ofTheGeneration))
                .append(" FROM core.metric_generation WHERE metric = ").append(quoteLiteral(j.metric()))
                .append(" AND current AND joinable AND tenant_id = NULLIF(current_setting('app.current_tenant', true), "
                    + "'')::bigint) ").append(g).append(" ON true");
            // the row's point, looked up by (generation, key) on the index: never the whole generation. Two points on
            // one key once canonical (1 and 1.0) read unknown, never the Entity's row twice; none, a group of nothing
            List<String> parts = new ArrayList<>();
            for (String key : metric.by()) {
                String column = j.on().get(key);
                parts.add(PointKey.canonical("b." + quoteIdent(column), EntityViewCompiler.fusedType(m, sources, column)));
            }
            from.append("\nLEFT JOIN LATERAL (SELECT min(pt.generation_id) AS generation_id, CASE WHEN count(*) = 1 THEN "
                + "min(pt.measures::text)::jsonb END AS measures FROM core.metric_point pt WHERE pt.generation_id = ")
                .append(g).append(".id AND pt.join_key = ").append(PointKey.digest(parts)).append(") ").append(p)
                .append(" ON true");
        }
        return select.append(from).toString();
    }

    /**
     * What a row with no group reads, per window column {@code join} maps (its Entity name, in the join's map order),
     * over {@code windows}, the SQL naming a generation's {@code windows}: the one place this is written, the view's
     * absent case and what a stored generation is judged by alike (#2304). A side reads 0 when the entry has complete
     * days and its measure is a count or a sum, unknown otherwise; a bound, {@code days} and the coverage read the
     * window; an entry's formula is unknown. Empty when the join maps no window column.
     */
    static Map<String, String> absentRead(EntityManifest.MetricJoin join, MetricManifest metric, String windows) {
        Set<String> zero = MetricJoiners.zeroWhenAbsent(metric);
        Map<String, String> read = new LinkedHashMap<>();
        MetricJoiners.windowColumns(join, metric)
            .forEach((column, c) -> read.put(column, absentRead(c, zero, windows)));
        return read;
    }

    /** One window column's {@link #absentRead}; {@code zero}: the measures a key without a point reads as 0. */
    private static String absentRead(PeriodColumn c, Set<String> zero, String windows) {
        String entry = "(" + windows + " -> " + quoteLiteral(c.entry()) + ")";
        return switch (c.role()) {
            case CURRENT, PREVIOUS -> zero.contains(c.of())
                ? "CASE WHEN (" + entry + " ->> 'days')::int > 0 THEN 0 END" : "NULL";
            case FORMULA -> "NULL";
            // the generation's own, the window's field it holds, as the view types it
            case BOUND, DAYS, COVERAGE -> "(" + entry + " ->> " + quoteLiteral(c.field()) + ")::" + c.sqlType();
        };
    }

    /**
     * {@link #absentRead} as one {@code jsonb} object by column, what a join's memory keeps to compare (#2304): the same
     * SQL as the view's absent case, never another; the coverage as an instant in UTC, whatever the session's zone, so
     * two reads compare alike. {@code NULL} when the join maps no window column, or {@code metric} is not read (null).
     */
    public static String absentObject(EntityManifest.MetricJoin join, MetricManifest metric, String windows) {
        if (metric == null) return "NULL::jsonb";
        Set<String> zero = MetricJoiners.zeroWhenAbsent(metric);
        List<String> pairs = new ArrayList<>();
        MetricJoiners.windowColumns(join, metric).forEach((column, c) -> {
            String sql = absentRead(c, zero, windows);
            boolean instant = c.role() == PeriodColumns.Role.COVERAGE;
            pairs.add(quoteLiteral(column) + ", " + (instant ? "(" + sql + ") AT TIME ZONE 'UTC'" : sql));
        });
        if (pairs.isEmpty()) return "NULL::jsonb";
        return JsonbSql.object(pairs);
    }

    private static String typeOf(JoinedMetric metric, String column) {
        String type = metric.types().get(column);
        if (type == null) throw new IllegalStateException("the metric has no column " + column);
        return type;
    }
}
