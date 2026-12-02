package io.lumnik.hub.metric;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.COMPLETED;
import static io.lumnik.hub.connector.domain.ConnectorRunStatus.PARTIAL;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.tenant.ManifestOwner;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/**
 * What a generation was computed from (#2156): each table the metric's entity reads ({@link #reads}, through another
 * entity's view included) mapped to the newest landed run of this tenant that writes it, the rule
 * {@code ScopeFreshness} dates an answer with, per table instead of their maximum. A table no landed run wrote maps to
 * {@code null}, so a deleted writer and a forgotten source read differently. Read on the build's connection, in its
 * snapshot: a run that ends during the build is not in it.
 */
public final class MetricWatermark {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Per table: the newest Completed or Partial run with an end time, of a live connector of this tenant registered as
     * a writer of the table in {@code connector.dynamic_table}. The tenant is filtered by hand in every join, as
     * {@code ScopeFreshness} does, though the build's connection is RLS-bound to it as well.
     */
    static final String SQL = "SELECT q.t, newest.id, newest.ended_at FROM unnest(?::text[]) q(t) "
        + "LEFT JOIN LATERAL (SELECT r.id, r.ended_at FROM connector.dynamic_table dt "
        + "JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "JOIN connector.connector_run r ON r.tenant_id = ? AND r.connector_id = c.id "
        + "AND r.status IN ('" + COMPLETED.sqlValue() + "', '" + PARTIAL.sqlValue() + "') AND r.ended_at IS NOT NULL "
        + "WHERE dt.tenant_id = ? AND dt.table_schema = split_part(q.t, '.', 1) "
        + "AND dt.table_name = split_part(q.t, '.', 2) ORDER BY r.ended_at DESC LIMIT 1) newest ON true";

    private MetricWatermark() {}

    /** The run that last landed data in a table, and when it ended. */
    public record Landed(UUID run, Instant endedAt) {}

    /** Each source table, in name order, to its {@link Landed} run or {@code null}; {@code asOf} the newest end, or null. */
    public record Watermark(SortedMap<String, Landed> sources, Instant asOf) {

        /** {@code {"connector.t_a": {"run": "<uuid>", "endedAt": "<instant>"}, "connector.t_b": null}}, tables sorted. */
        public String json() {
            ObjectNode root = JSON.createObjectNode();
            sources.forEach((table, landed) -> {
                if (landed == null) {
                    root.putNull(table);
                } else {
                    root.putObject(table).put("run", landed.run().toString()).put("endedAt", landed.endedAt().toString());
                }
            });
            return root.toString();
        }
    }

    /**
     * The entity's own source tables, its {@code sources} then its {@code joins}, schema-qualified, in their own case:
     * another entity's view among them is not followed ({@link #reads} follows it).
     */
    public static List<String> tables(EntityManifest m) {
        List<String> tables = new ArrayList<>();
        m.sources().forEach(s -> tables.add(s.fqn()));
        m.joins().forEach(j -> tables.add(EntityViewCompiler.SCHEMA + "." + j.table()));
        return tables;
    }

    /**
     * What an entity reads all the way down: {@code entities}, itself then each entity whose view it reaches, lower-case,
     * once each; {@code tables}, the tables beneath them all, schema-qualified, in their own case, once each.
     */
    public record Reads(Set<String> entities, List<String> tables) {}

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
        if (!collect(c, tenant, entity.toLowerCase(Locale.ROOT), MetricWatermark::tables, entities, tables)) {
            return Optional.empty();
        }
        return Optional.of(new Reads(Collections.unmodifiableSet(entities), List.copyOf(tables)));
    }

    /**
     * The tables beneath {@code entity}'s {@code sources} only, each view followed as {@link #reads} follows it, never
     * a {@code joins} table: what an {@code over_time} series counts (#2248). Empty when the tenant reads no such entity.
     */
    static List<String> sourceTables(Connection c, long tenant, String entity) {
        Set<String> tables = new LinkedHashSet<>();
        collect(c, tenant, entity.toLowerCase(Locale.ROOT), m -> m.sources().stream().map(EntityManifest.Source::fqn)
            .toList(), new LinkedHashSet<>(), tables);
        return List.copyOf(tables);
    }

    /**
     * Adds {@code entity} and the tables {@code read} names of it and of each entity whose view they are; false,
     * adding nothing, when the tenant reads no such entity.
     */
    private static boolean collect(Connection c, long tenant, String entity, Function<EntityManifest, List<String>> read,
                                   Set<String> entities, Set<String> tables) {
        if (entities.contains(entity)) return true;
        Optional<String> yaml = Jdbc.queryOne(c, "MetricWatermark.reads", "SELECT yaml_text FROM "
            + "connector.entity_manifest WHERE name = ? AND " + ManifestOwner.READS, ps -> {
                ps.setString(1, entity);
                ps.setLong(2, tenant);
            }, rs -> rs.getString(1));
        if (yaml.isEmpty()) return false;
        entities.add(entity);
        for (String table : read.apply(PARSER.parse(yaml.get()))) {
            String inner = EntityViewCompiler.entityNameFromView(table);
            if (inner == null || !collect(c, tenant, inner.toLowerCase(Locale.ROOT), read, entities, tables)) {
                tables.add(table);
            }
        }
        return true;
    }

    /** The watermark of {@code sourceTables} ({@code schema.name}) for {@code tenant}, in {@code c}'s snapshot. */
    public static Watermark read(Connection c, long tenant, List<String> sourceTables) {
        record Source(String table, Landed landed) {}
        TreeMap<String, Landed> sources = new TreeMap<>();
        Jdbc.query(c, "MetricWatermark.read", SQL, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("text", sourceTables.toArray()));
            ps.setLong(2, tenant);   // the connectors
            ps.setLong(3, tenant);   // the runs
            ps.setLong(4, tenant);   // the writers
        }, rs -> {
            UUID run = rs.getObject(2, UUID.class);
            return new Source(rs.getString(1), run == null ? null : new Landed(run, Jdbc.instant(rs, 3)));
        }).forEach(s -> sources.put(s.table(), s.landed()));
        Instant asOf = sources.values().stream().filter(Objects::nonNull).map(Landed::endedAt).max(Instant::compareTo)
            .orElse(null);
        return new Watermark(Collections.unmodifiableSortedMap(sources), asOf);
    }
}
