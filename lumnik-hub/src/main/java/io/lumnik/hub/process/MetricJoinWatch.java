package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.MetricJoiners.Joiner;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * #2288: what a metric's publication does to the row Processes on the Entities that join it. A publication deletes the
 * generation before it, so each join keeps a memory of its own, per tenant ({@code core.metric_join_memory}, V123): each
 * group's key and a digest of the values it maps — kept whether or not a Process watches, so one applied later compares
 * from the result its baseline read. The Entity's apply fills it from the current result when its joins change.
 *
 * <p>On a publication, a group whose values changed, that appeared or that disappeared reaches its rows through the
 * fan-out ({@link MetricReach}), and only those; the memory then moves to the current generation, group by group. A
 * first result, or a new definition version, fills the memory whole and silently, and the row Processes on the Entity
 * take a new baseline: what their rows were judged on read another result. Generations in quick succession merge: the
 * current one is compared and read.
 */
@ApplicationScoped
public class MetricJoinWatch {

    static final String NEW_DEFINITION = "a joined metric's definition changed";
    static final String FIRST_RESULT = "a joined metric's first result";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject MetricStore metrics;
    @Inject ProcessManifestStore processStore;

    /** The current generation a join reads, and its definition version. */
    private record Generation(long id, int definitionVersion) {}

    /** What a join's memory was last filled from. */
    private record Memory(int definitionVersion, long generationId) {}

    /** A group the publication changed: its key in hex, and its key values as the metric stored them. */
    private record Changed(String hexKey, String groupKey) {}

    /** {@code metric}'s publication for {@code tenant}: every Entity joining it. */
    public void onPublished(long tenant, String metric, long eventId) {
        List<Joiner> joiners = Jdbc.transaction(adminDs, "MetricJoinWatch.joiners", c -> {
            Optional<StoredMetric> stored = metrics.find(c, tenant, metric);
            return stored.isEmpty() ? List.<Joiner>of() : MetricJoiners.of(c, metric, stored.get().owner());
        });
        for (Joiner joiner : joiners) onJoiner(tenant, metric, eventId, joiner.entity());
    }

    private void onJoiner(long tenant, String metric, long eventId, String entityName) {
        String entity = entityName.toLowerCase(Locale.ROOT);
        String view = EntityViewCompiler.VIEW_PREFIX + entity;
        List<String> processes = processStore.findEnabledFor(tenant, view).stream()
            .map(ProcessManifestStore.StoredProcess::name).toList();
        Jdbc.transaction(adminDs, "MetricJoinWatch.compare", c -> {
            // the Entity as its apply left it: an apply changing its joins waits for this, and this for it
            EntityDefinitionLock.shared(c, entity);
            Jdbc.advisoryXactLock(c, "MetricJoinWatch.memory", "metric_join_memory:" + tenant + ":" + entity + ":" + metric);
            Optional<EntityManifest> stored = MetricJoiners.storedEntity(c, tenant, entity);
            Optional<EntityManifest.MetricJoin> join = stored.flatMap(m -> m.metricJoins().stream()
                .filter(j -> j.metric().equals(metric)).findFirst());
            if (join.isEmpty()) return;   // re-applied without it meanwhile
            // held until this commits: a publication meanwhile waits to delete it, so its points are read whole
            Optional<Generation> current = Jdbc.queryOne(c, "MetricJoinWatch.generation", "SELECT id, definition_version "
                + "FROM core.metric_generation WHERE tenant_id = ? AND metric = ? AND current AND joinable FOR SHARE", ps -> {
                    ps.setLong(1, tenant);
                    ps.setString(2, metric);
                }, rs -> new Generation(rs.getLong(1), rs.getInt(2)));
            if (current.isEmpty()) return;
            Optional<Memory> memory = Jdbc.queryOne(c, "MetricJoinWatch.memory", "SELECT definition_version, generation_id "
                + "FROM core.metric_join_memory WHERE tenant_id = ? AND entity = ? AND metric = ?",
                ps -> bindJoin(ps, 1, tenant, entity, metric), rs -> new Memory(rs.getInt(1), rs.getLong(2)));
            if (memory.isPresent() && memory.get().generationId() == current.get().id()) return;   // taken already
            String points = pointsByKey(join.get(), "?");
            header(c, tenant, entity, metric, current.get());
            if (memory.isEmpty() || memory.get().definitionVersion() != current.get().definitionVersion()) {
                forgetGroups(c, tenant, entity, metric);
                advance(c, tenant, entity, metric, current.get().id(), points, false);   // every group appears: a fill
                if (!processes.isEmpty())
                    RowWatchStore.resetAllOn(c, tenant, view, memory.isEmpty() ? FIRST_RESULT : NEW_DEFINITION);
                return;
            }
            List<Changed> changed = advance(c, tenant, entity, metric, current.get().id(), points, true);
            if (changed.isEmpty() || processes.isEmpty()) return;
            for (MetricReach reach : MetricReach.of(stored.get(), EntityViewCompiler.sources(c, stored.get()))) {
                if (!reach.metric().equals(metric)) continue;
                // one read per value of the reach's column: groups sharing it reach the same rows
                Map<String, Changed> byValue = new LinkedHashMap<>();
                for (Changed g : changed) byValue.putIfAbsent(reach.valueOf(g.groupKey()), g);
                List<String> targets = byValue.values().stream().map(g -> reach.workTarget(g.hexKey())).toList();
                List<String> groupKeys = byValue.values().stream().map(Changed::groupKey).toList();
                for (String process : processes) LookupFanOut.enqueueAll(c, tenant, process, eventId, targets, groupKeys);
            }
        });
    }

    /**
     * The memory of every tenant's join of {@code entity} filled again from each one's current result (its joins
     * changed on its apply): what the new baselines read, and what the next publication is compared with.
     */
    public static void refill(Connection c, String entity, List<EntityManifest.MetricJoin> joins) {
        String name = entity.toLowerCase(Locale.ROOT);
        forget(c, name);
        // one statement: the groups are those of the generations the headers name, one snapshot, whatever publishes meanwhile
        for (EntityManifest.MetricJoin j : joins)
            Jdbc.update(c, "MetricJoinWatch.refill", ("WITH h AS (INSERT INTO core.metric_join_memory (tenant_id, entity, "
                + "metric, definition_version, generation_id) SELECT tenant_id, ?, metric, definition_version, id FROM "
                + "core.metric_generation WHERE metric = ? AND current AND joinable RETURNING tenant_id, generation_id) "
                + "INSERT INTO core.metric_join_group (tenant_id, entity, metric, join_key, group_key, values_digest) "
                + "SELECT h.tenant_id, ?, ?, p.join_key, p.group_key, p.vd FROM h, LATERAL (%s) p")
                .formatted(pointsByKey(j, "h.generation_id")), ps -> {
                    ps.setString(1, name);
                    ps.setString(2, j.metric());
                    ps.setString(3, name);
                    ps.setString(4, j.metric());
                });
    }

    /** Forgets every tenant's memory of {@code entity}'s joins (its joins changed, or it was deleted). */
    public static void forget(Connection c, String entity) {
        Jdbc.update(c, "MetricJoinWatch.forgetEntity", "DELETE FROM core.metric_join_memory WHERE entity = ?",
            ps -> ps.setString(1, entity.toLowerCase(Locale.ROOT)));
    }

    /**
     * One generation's points by key, as the memory holds them: each key once, with its group's key values and the
     * sha256 of the values the join maps, as stored (exact decimals) — what a change is judged by. Two points on one key
     * (the view reads it unknown) are one group of unknown values, a fixed digest: never a change on every publication.
     * {@code generation} is the SQL that names the generation (a parameter, or a column).
     */
    private static String pointsByKey(EntityManifest.MetricJoin join, String generation) {
        StringBuilder values = new StringBuilder();
        for (String measure : join.map().keySet())
            values.append(values.isEmpty() ? "" : ", ").append(quoteLiteral(measure)).append(", k.measures -> ")
                .append(quoteLiteral(measure));
        return ("SELECT k.join_key, k.group_key, CASE WHEN k.points = 1 THEN sha256(convert_to(jsonb_build_object(%s)::text, "
            + "'UTF8')) ELSE sha256('unknown'::bytea) END AS vd FROM (SELECT pt.join_key, any_value(pt.group_key) AS "
            + "group_key, any_value(pt.measures) AS measures, count(*) AS points FROM core.metric_point pt WHERE "
            + "pt.generation_id = %s AND pt.join_key IS NOT NULL GROUP BY pt.join_key) k").formatted(values, generation);
    }

    /**
     * The memory moved to {@code generation}, group by group, in one statement over one read of its points: a group whose
     * values changed is rewritten, one that appeared added, one that disappeared removed. Returns them when
     * {@code report}; a fill, over an empty memory, reports nothing.
     */
    private static List<Changed> advance(Connection c, long tenant, String entity, String metric, long generation,
                                         String points, boolean report) {
        return Jdbc.query(c, "MetricJoinWatch.advance", ("WITH n AS (%s), o AS (SELECT join_key, values_digest FROM "
                + "core.metric_join_group WHERE tenant_id = ? AND entity = ? AND metric = ?), ch AS (SELECT "
                + "coalesce(n.join_key, o.join_key) AS join_key, n.group_key, n.vd, o.join_key IS NULL AS appeared FROM n "
                + "FULL JOIN o ON o.join_key = n.join_key WHERE n.vd IS DISTINCT FROM o.values_digest), upd AS (UPDATE "
                + "core.metric_join_group g SET group_key = ch.group_key, values_digest = ch.vd FROM ch WHERE g.tenant_id = ? "
                + "AND g.entity = ? AND g.metric = ? AND g.join_key = ch.join_key AND ch.vd IS NOT NULL), del AS (DELETE FROM "
                + "core.metric_join_group g USING ch WHERE g.tenant_id = ? AND g.entity = ? AND g.metric = ? AND "
                + "g.join_key = ch.join_key AND ch.vd IS NULL RETURNING g.join_key, g.group_key), ins AS (INSERT INTO "
                + "core.metric_join_group (tenant_id, entity, metric, join_key, group_key, values_digest) SELECT ?, ?, ?, "
                + "ch.join_key, ch.group_key, ch.vd FROM ch WHERE ch.appeared) SELECT encode(ch.join_key, 'hex'), "
                + "coalesce(ch.group_key, d.group_key)::text FROM ch LEFT JOIN del d ON d.join_key = ch.join_key WHERE %s")
                .formatted(points, report), ps -> {
                ps.setLong(1, generation);
                bindJoin(ps, 2, tenant, entity, metric);
                bindJoin(ps, 5, tenant, entity, metric);
                bindJoin(ps, 8, tenant, entity, metric);
                bindJoin(ps, 11, tenant, entity, metric);
            }, rs -> new Changed(rs.getString(1), rs.getString(2)));
    }

    /** The memory's header, now the current generation's. */
    private static void header(Connection c, long tenant, String entity, String metric, Generation current) {
        Jdbc.update(c, "MetricJoinWatch.header", "INSERT INTO core.metric_join_memory (tenant_id, entity, metric, "
                + "definition_version, generation_id) VALUES (?, ?, ?, ?, ?) ON CONFLICT (tenant_id, entity, metric) DO UPDATE "
                + "SET definition_version = EXCLUDED.definition_version, generation_id = EXCLUDED.generation_id", ps -> {
                    bindJoin(ps, 1, tenant, entity, metric);
                    ps.setInt(4, current.definitionVersion());
                    ps.setLong(5, current.id());
                });
    }

    private static void forgetGroups(Connection c, long tenant, String entity, String metric) {
        Jdbc.update(c, "MetricJoinWatch.forget", "DELETE FROM core.metric_join_group WHERE tenant_id = ? AND entity = ? "
            + "AND metric = ?", ps -> bindJoin(ps, 1, tenant, entity, metric));
    }

    private static void bindJoin(PreparedStatement ps, int first, long tenant, String entity, String metric)
        throws SQLException {
        ps.setLong(first, tenant);
        ps.setString(first + 1, entity);
        ps.setString(first + 2, metric);
    }
}
