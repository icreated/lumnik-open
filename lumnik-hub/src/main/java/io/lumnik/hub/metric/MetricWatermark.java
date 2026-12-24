package io.lumnik.hub.metric;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.COMPLETED;
import static io.lumnik.hub.connector.domain.ConnectorRunStatus.PARTIAL;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.tenant.ManifestOwner;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

/**
 * What a generation was computed from (#2156): each table the metric's entity reads ({@link #reads}, through another
 * entity's view included) mapped to the newest landed run of this tenant that writes it. A table no landed run wrote
 * maps to {@code null}, so a deleted writer and a forgotten source read differently. Each metric those entities join
 * (#2349) maps to the result their views read. With them, the data's date: the oldest of what the sources attest over
 * the same tables ({@link MetricCoverage#asOf}, #2343), never when a run ended, and of each joined result's. Read on
 * the build's connection, in its snapshot: a run that ends, or a result published, during the build is not in it.
 */
public final class MetricWatermark {

    private static final ObjectMapper JSON = Mappers.writing().build();

    /**
     * Per table: the newest Completed or Partial run with an end time, of a live connector of this tenant registered as
     * a writer of the table in {@code connector.dynamic_table}: the newest of each writer's own newest run, the head of
     * {@code idx_run_connector_ended} (V63, #2434). The tenant is filtered by hand in every join, though the build's
     * connection is RLS-bound to it as well. A run's tenant is checked on the head found, outside the probe, as
     * {@code MetricCoverage} does: a filter beside the probe would let the planner combine the writer's index with the
     * tenant's.
     */
    static final String SQL = "SELECT q.t, newest.id, newest.ended_at FROM unnest(?::text[]) q(t) "
        + "LEFT JOIN LATERAL (SELECT head.id, head.ended_at FROM connector.dynamic_table dt "
        + "JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "JOIN LATERAL (SELECT r.id, r.ended_at, r.tenant_id FROM connector.connector_run r "
        + "WHERE r.connector_id = c.id AND r.status IN ('" + COMPLETED.sqlValue() + "', '" + PARTIAL.sqlValue() + "') "
        + "AND r.ended_at IS NOT NULL ORDER BY r.ended_at DESC LIMIT 1) head ON head.tenant_id = ? "
        + "WHERE dt.tenant_id = ? AND dt.table_schema = split_part(q.t, '.', 1) "
        + "AND dt.table_name = split_part(q.t, '.', 2) ORDER BY head.ended_at DESC LIMIT 1) newest ON true";

    private MetricWatermark() {}

    /** The run that last landed data in a table, and when it ended. */
    public record Landed(UUID run, Instant endedAt) {}

    /**
     * #2349: the result of a joined metric an Entity's view reads, the tenant's current joinable generation;
     * {@code metric} is the metric's id (#2400).
     */
    public record Joined(long generation, Instant asOf, UUID metric) {}

    /** #2400: the data's date and the source that holds it, decided together ({@link #dateOf}). */
    public record Dated(Instant at, HeldBy heldBy) {}

    /** The key of the joined results in {@link Watermark#json} and {@code MetricMutations.Digest#json}: never a table's. */
    public static final String JOINED = "joined";

    /**
     * Each source table, in name order, to its {@link Landed} run or {@code null}; each metric an Entity read joins, in
     * name order, to its {@link Joined} result or {@code null} (#2349); {@code asOf} the data's date — the oldest of
     * the tables' ({@link MetricCoverage#asOf}) and each joined result's — or null when one of them has none;
     * {@code heldBy} the source holding it (#2400), null with it. Neither is in {@link #json}: the source moving alone
     * owes nothing.
     */
    public record Watermark(SortedMap<String, Landed> sources, SortedMap<String, Joined> joined, Instant asOf,
                            HeldBy heldBy) {

        /**
         * {@code {"connector.t_a": {"run": "<uuid>", "endedAt": "<instant>"}, "connector.t_b": null}}, tables sorted;
         * {@code "joined": {"<metric>": "<its result's as of>"}} beside them when an Entity read joins a metric, never
         * otherwise: a generation of a metric without one keeps its watermark. The result's generation is the digest's
         * ({@code MetricMutations.Digest}): a new one owes a build, its date moving alone advances this one.
         */
        public String json() {
            ObjectNode root = JSON.createObjectNode();
            sources.forEach((table, landed) -> {
                if (landed == null) {
                    root.putNull(table);
                } else {
                    root.putObject(table).put("run", landed.run().toString()).put("endedAt", landed.endedAt().toString());
                }
            });
            if (!joined.isEmpty()) {
                ObjectNode results = root.putObject(JOINED);
                joined.forEach((metric, j) -> results.put(metric, j == null || j.asOf() == null ? null : j.asOf().toString()));
            }
            return root.toString();
        }
    }

    /**
     * The entity's own source tables, its {@code sources} then its {@code joins} and its spans' readings, schema-qualified,
   * in their own case:
     * another entity's view among them is not followed ({@link #reads} follows it).
     */
    public static List<String> tables(EntityManifest m) {
        List<String> tables = new ArrayList<>();
        m.sources().forEach(s -> tables.add(s.fqn()));
        m.watchedJoins().forEach(j -> tables.add(EntityViewCompiler.SCHEMA + "." + j.table()));   // #2439: a span's too
        return tables;
    }

    /**
     * What an entity reads all the way down: {@code entities}, itself then each entity whose view it reaches, lower-case,
     * once each; {@code tables}, the tables beneath them all, schema-qualified, in their own case, once each;
     * {@code joined}, the metrics they join (#2288), in name order.
     */
    public record Reads(Set<String> entities, List<String> tables, SortedSet<String> joined) {}

    private static final EntityManifestParser PARSER = new EntityManifestParser();

    /**
     * {@link Reads} of {@code entity} for {@code tenant}: an Entity may read another's view ({@code v_<name>},
     * {@code EntityViewCompiler.requireIngested}), as a source or a lookup, whose rows change when that one's tables do.
     * Each view is followed to its entity's own sources and lookups, depth first, from the stored manifests as the
     * tenant reads them ({@link ManifestOwner#READS}), on {@code c}, in its transaction: never a cache. Entity names are
     * unique on the hub, so an entity met twice (a diamond, or a cycle) is read once. A view whose entity this tenant
     * does not read stays a table of its own name, which no writer records. Empty when the tenant reads no such entity.
     * The one answer to "which tables does this entity read" for the build, the sweep and the triggers.
     */
    public static Optional<Reads> reads(Connection c, long tenant, String entity) {
        Set<String> entities = new LinkedHashSet<>();
        Set<String> tables = new LinkedHashSet<>();
        SortedSet<String> joined = new TreeSet<>();
        if (!collect(c, tenant, entity.toLowerCase(Locale.ROOT), MetricWatermark::tables, entities, tables, joined)) {
            return Optional.empty();
        }
        return Optional.of(new Reads(Collections.unmodifiableSet(entities), List.copyOf(tables),
            Collections.unmodifiableSortedSet(joined)));
    }

    /**
     * The tables beneath {@code entity}'s {@code sources} only, each view followed as {@link #reads} follows it, never
     * a {@code joins} table: what an {@code over_time} series counts (#2248). Empty when the tenant reads no such entity.
     */
    public static List<String> sourceTables(Connection c, long tenant, String entity) {
        Set<String> tables = new LinkedHashSet<>();
        collect(c, tenant, entity.toLowerCase(Locale.ROOT), m -> m.sources().stream().map(EntityManifest.Source::fqn)
            .toList(), new LinkedHashSet<>(), tables, new TreeSet<>());
        return List.copyOf(tables);
    }

    /**
     * Adds {@code entity} and the tables {@code read} names of it and of each entity whose view they are, and the
     * metrics each of those entities joins; false, adding nothing, when the tenant reads no such entity.
     */
    private static boolean collect(Connection c, long tenant, String entity, Function<EntityManifest, List<String>> read,
                                   Set<String> entities, Set<String> tables, Set<String> joined) {
        if (entities.contains(entity)) return true;
        Optional<String> yaml = Jdbc.queryOne(c, "MetricWatermark.reads", "SELECT yaml_text FROM "
            + "connector.entity_manifest WHERE name = ? AND " + ManifestOwner.READS, ps -> {
                ps.setString(1, entity);
                ps.setLong(2, tenant);
            }, rs -> rs.getString(1));
        if (yaml.isEmpty()) return false;
        entities.add(entity);
        EntityManifest m = PARSER.parse(yaml.get());
        m.metricJoins().forEach(j -> joined.add(j.metric()));
        for (String table : read.apply(m)) {
            String inner = EntityViewCompiler.entityNameFromView(table);
            if (inner == null || !collect(c, tenant, inner.toLowerCase(Locale.ROOT), read, entities, tables, joined)) {
                tables.add(table);
            }
        }
        return true;
    }

    /**
     * The watermark of {@code tables} ({@code schema.name}) and of the result of each of {@code joined}, the metrics an
     * Entity read joins ({@link Reads#joined}, #2349), for {@code tenant}, in {@code c}'s snapshot.
     */
    public static Watermark read(Connection c, long tenant, List<String> tables, Collection<String> joined) {
        return read(c, tenant, tables, joined(c, tenant, joined));
    }

    /**
     * {@link #read} with the joined metrics' results already read ({@link #joined}): {@code MetricFreshness.live} reads
     * them once, for its watermark and its digest.
     */
    static Watermark read(Connection c, long tenant, List<String> tables, SortedMap<String, Joined> results) {
        record Source(String table, Landed landed) {}
        TreeMap<String, Landed> sources = new TreeMap<>();
        Jdbc.query(c, "MetricWatermark.read", SQL, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("text", tables.toArray()));
            ps.setLong(2, tenant);   // the connectors
            ps.setLong(3, tenant);   // the runs
            ps.setLong(4, tenant);   // the writers
        }, rs -> {
            UUID run = rs.getObject(2, UUID.class);
            return new Source(rs.getString(1), run == null ? null : new Landed(run, Jdbc.instant(rs, 3)));
        }).forEach(s -> sources.put(s.table(), s.landed()));
        Dated dated = oldest(MetricCoverage.asOf(c, tenant, tables).orElse(null), results);
        return new Watermark(Collections.unmodifiableSortedMap(sources), results,
            dated == null ? null : dated.at(), dated == null ? null : dated.heldBy());
    }

    /**
     * The data's date (#2343, #2349) over {@code tables} ({@code schema.name}) and the results of {@code joined}, for
     * {@code tenant}, in {@code c}'s snapshot: the oldest of what the tables' sources attest
     * ({@link MetricCoverage#asOf}) and each result's {@code as_of}, with the source that holds it (#2400); empty when
     * one of them has none. What every « data as of » over relations shows; a build dates its generation the same way
     * ({@link #read}).
     */
    public static Optional<Dated> dateOf(Connection c, long tenant, List<String> tables, Collection<String> joined) {
        return Optional.ofNullable(oldest(MetricCoverage.asOf(c, tenant, tables).orElse(null), joined(c, tenant, joined)));
    }

    /**
     * Each of {@code metrics} to the tenant's result an Entity's view joins ({@link MetricReader#joinedResult}), or
     * {@code null}, in name order; in {@code c}'s snapshot. What a live digest names of them too
     * ({@code MetricFreshness}).
     */
    static SortedMap<String, Joined> joined(Connection c, long tenant, Collection<String> metrics) {
        TreeMap<String, Joined> joined = new TreeMap<>();
        for (String metric : metrics) joined.put(metric, MetricReader.joinedResult(c, tenant, metric).orElse(null));
        return Collections.unmodifiableSortedMap(joined);
    }

    /**
     * #2349: the oldest of {@code tables} (their date) and each joined result's {@code asOf}; null when one of them has
     * none — a joined metric with no result, as a stream that attests nothing: never a fake date. #2400: with the
     * source that holds it ({@link #oldest(List)}), a joined result named as its metric, in name order.
     */
    static Dated oldest(Dated tables, Map<String, Joined> joined) {
        List<Dated> candidates = new ArrayList<>();
        candidates.add(tables);
        new TreeMap<>(joined).forEach((metric, j) -> candidates.add(j == null || j.asOf() == null ? null
            : new Dated(j.asOf(), new HeldBy.Metric(j.metric()))));
        return oldest(candidates);
    }

    /**
     * #2400, the one rule of which source holds a « data as of »: the oldest of {@code candidates}, each a source's date
     * in the canonical order — what the tables' streams attest first ({@link MetricCoverage#AS_OF} has already ordered
     * them by connector name, then endpoint name), then each metric read by name. The first in that order wins a tie.
     * Null when there is none, or one of them has no date: never a fake date.
     */
    public static Dated oldest(List<Dated> candidates) {
        if (candidates.isEmpty() || candidates.stream().anyMatch(Objects::isNull)) return null;
        Dated oldest = candidates.getFirst();
        for (Dated d : candidates) if (d.at().isBefore(oldest.at())) oldest = d;
        return oldest;
    }
}
