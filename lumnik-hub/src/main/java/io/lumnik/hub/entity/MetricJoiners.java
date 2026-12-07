package io.lumnik.hub.entity;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.Measure;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.PointKey;
import io.lumnik.hub.tenant.ManifestOwner;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * #2288: what both applies ask of the metric joins stored hub-wide — the Entities that join a metric (its delete and its
 * re-apply keep what they read), and the cycle a join would close (a metric computed, through any chain of joins, over
 * the Entity that reads it).
 */
public final class MetricJoiners {

    private static final Logger LOG = Logger.getLogger(MetricJoiners.class);
    private static final EntityManifestParser PARSER = new EntityManifestParser();

    private MetricJoiners() {
    }

    /**
     * The lock of the graph metric joins draw between Entities and metrics, held until the commit: every apply that adds
     * an edge to it (an Entity joining a metric or reading another's view, a metric's apply) takes it first, before any
     * definition lock, so a cycle check always walks what the other applies committed.
     */
    public static void lockGraph(Connection c) {
        Jdbc.advisoryXactLock(c, "MetricJoiners.lockGraph", "metric_join_graph");
    }

    /** An Entity whose stored manifest joins the metric: its name as declared, its scopes, and that join. */
    public record Joiner(String entity, List<String> scopes, EntityManifest.MetricJoin join) {}

    /**
     * The Entities that join {@code metric}, in name order: its owner's only ({@code null} the shared ones), since an
     * Entity joins a metric of its own owner — so no tenant holds another's metric still, nor learns its Entities' names.
     */
    public static List<Joiner> of(Connection c, String metric, Long owner) {
        List<Joiner> joiners = new ArrayList<>();
        for (String yaml : Jdbc.query(c, "MetricJoiners.of", "SELECT yaml_text FROM connector.entity_manifest "
            + "WHERE (strpos(yaml_text, ?) > 0 OR strpos(yaml_text, ?) > 0) AND " + ManifestOwner.OWNED_BY
            + " ORDER BY name", ps -> {
                // the metric's name, however the YAML spells the join (quoted, tagged, an anchor), or any escape, which
                // always takes a backslash: a narrow read, every joiner in it; the parse decides
                ps.setString(1, metric);
                ps.setString(2, "\\");
                ManifestOwner.bind(ps, 3, owner);
            }, rs -> rs.getString(1))) {
            stored(yaml).ifPresent(m -> m.metricJoins().stream().filter(j -> j.metric().equals(metric))
                .forEach(j -> joiners.add(new Joiner(m.name(), m.scopes(), j))));
        }
        return joiners;
    }

    /**
     * The cycle {@code self} joining {@code metric}, computed over {@code over}, would close, as {@code A → m → B → …
     * → A}; empty when none does. Each Entity on the way continues through the metrics it joins, as {@code tenant} reads
     * them: another owner's metric is not this tenant's to follow.
     */
    public static Optional<String> cycle(Connection c, long tenant, MetricStore store, String self, String metric,
                                         String over) {
        List<String> path = new ArrayList<>(List.of(self, metric, over));
        return walk(c, tenant, store, self, path, new HashSet<>()) ? Optional.of(String.join(" → ", path)) : Optional.empty();
    }

    /**
     * The cycle {@code m}, as it is applied, would close through what it reads — another Entity's view, a metric and the
     * Entity it is computed over — and so on through what each of those reads, as stored; empty when none does. Asked of
     * every Entity's apply: one in the middle of a chain closes a cycle as well as the one that joins.
     */
    public static Optional<String> cycleFrom(Connection c, long tenant, MetricStore store, EntityManifest m) {
        Set<String> seen = new HashSet<>(Set.of(m.name().toLowerCase(Locale.ROOT)));
        for (List<String> step : reads(c, tenant, store, m)) {
            List<String> path = new ArrayList<>(List.of(m.name()));
            path.addAll(step);
            if (walk(c, tenant, store, m.name(), path, seen)) return Optional.of(String.join(" → ", path));
        }
        return Optional.empty();
    }

    private static boolean walk(Connection c, long tenant, MetricStore store, String self, List<String> path,
                                Set<String> seen) {
        String over = path.getLast();
        if (over.equalsIgnoreCase(self)) return true;
        if (!seen.add(over.toLowerCase(Locale.ROOT))) return false;
        Optional<EntityManifest> entity = storedEntity(c, tenant, over);
        if (entity.isEmpty()) return false;
        for (List<String> step : reads(c, tenant, store, entity.get())) {
            path.addAll(step);
            if (walk(c, tenant, store, self, path, seen)) return true;
            for (int i = 0; i < step.size(); i++) path.removeLast();
        }
        return false;
    }

    /**
     * What {@code e} reads, each as the steps of a path ending on an Entity: another Entity's view (its sources and table
     * joins), and each metric it joins followed by the Entity that metric is computed over.
     */
    private static List<List<String>> reads(Connection c, long tenant, MetricStore store, EntityManifest e) {
        List<List<String>> reads = new ArrayList<>();
        List<String> tables = new ArrayList<>(e.sources().stream().map(EntityManifest.Source::table).toList());
        e.joins().forEach(j -> tables.add(j.table()));
        for (String table : tables) {
            String read = EntityViewCompiler.entityNameFromView(EntityViewCompiler.SCHEMA + "." + table);
            if (read != null) reads.add(List.of(read));
        }
        for (EntityManifest.MetricJoin j : e.metricJoins())
            store.find(c, tenant, j.metric()).ifPresent(metric -> reads.add(List.of(j.metric(), metric.entity())));
        return reads;
    }

    /**
     * Why a key typed {@code keyType} does not meet the Entity's {@code column} typed {@code columnType}: they are not of
     * the same {@link PointKey.Kind} (a number or a text, a date, a date and time), so their canonical texts never meet;
     * empty when they are.
     */
    public static Optional<String> kindsDiffer(String key, String keyType, String column, String columnType) {
        PointKey.Kind keyKind = PointKey.kind(keyType);
        PointKey.Kind columnKind = PointKey.kind(columnType);
        return keyKind == columnKind ? Optional.empty() : Optional.of("on '" + column + "' is " + columnKind.said()
            + ", its key '" + key + "' is " + keyKind.said() + ": a key meets a column of the same kind");
    }

    /**
     * What makes {@code metric} unfit for {@code join} from an Entity in {@code scopes}, said of the metric ("it…"):
     * not materialised, grouped by a period, an {@code on} that is not exactly its {@code by}, a mapped measure it does
     * not have ({@code types}: its compute view's), scopes not exactly its own. Both applies ask it, the Entity's and
     * the metric's.
     */
    public static Optional<String> mismatch(MetricManifest metric, Map<String, String> types, List<String> scopes,
                                            EntityManifest.MetricJoin join) {
        if (!metric.materialize()) return Optional.of("it is not materialised (materialize: true)");
        if (metric.grain() != null) return Optional.of("it is grouped by a period: an Entity joins a metric grouped by columns only");
        if (!new HashSet<>(metric.by()).equals(join.on().keySet()))
            return Optional.of("on must map exactly its by " + metric.by() + " (on: " + new ArrayList<>(join.on().keySet()) + ")");
        List<String> measures = types.keySet().stream()
            .filter(col -> !metric.by().contains(col) && !col.startsWith("_")).sorted().toList();
        for (String measure : join.map().keySet())
            if (!measures.contains(measure))
                return Optional.of("'" + measure + "' is not a measure of it (known: " + measures + ")");
        if (!scopes.equals(List.of(metric.scope())))
            return Optional.of("the entity's scopes must be exactly its scope [" + metric.scope() + "] (entity: " + scopes + ")");
        return Optional.empty();
    }

    /** The measures a key without a point reads as 0: over no row, a count or a sum is 0, anything else unknown. */
    public static Set<String> zeroWhenAbsent(MetricManifest metric) {
        Set<String> zero = new HashSet<>();
        metric.measures().forEach((name, measure) -> {
            if (overNothingIsZero(measure)) zero.add(name);
        });
        return zero;
    }

    /** A count or a sum, filtered or not (#2299: its compiled form writes the same 0 over no passing row). */
    private static boolean overNothingIsZero(Measure measure) {
        return switch (measure) {
            case Measure.CountRows rows -> true;
            case Measure.CountColumn column -> true;
            case Measure.CountDistinct distinct -> true;
            case Measure.Aggregate aggregate -> "sum".equals(aggregate.fn());
            case Measure.Filtered filtered -> overNothingIsZero(filtered.measure());
            case Measure.Formula formula -> false;
        };
    }

    /**
     * The Entity {@code tenant} reads under {@code name} (its own or a shared one), as stored, on {@code c}; empty when
     * there is none, or when this hub cannot read it (it then joins nothing this hub could compile).
     */
    public static Optional<EntityManifest> storedEntity(Connection c, long tenant, String name) {
        return Jdbc.queryOne(c, "MetricJoiners.storedEntity", "SELECT yaml_text FROM connector.entity_manifest WHERE "
            + "name = ? AND " + ManifestOwner.READS, ps -> {
                ps.setString(1, name.toLowerCase(Locale.ROOT));
                ps.setLong(2, tenant);
            }, rs -> rs.getString(1)).flatMap(MetricJoiners::stored);
    }

    /** A stored manifest this hub cannot read joins nothing it could compile: skipped, said in the log. */
    private static Optional<EntityManifest> stored(String yaml) {
        try {
            return Optional.of(PARSER.parse(yaml));
        } catch (IllegalArgumentException unreadable) {
            LOG.warn("an Entity's stored definition cannot be read; its metric joins are not followed");
            return Optional.empty();
        }
    }
}
