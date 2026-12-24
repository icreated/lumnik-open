package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.PointKey;
import io.lumnik.hub.sql.JoinKeys;
import io.lumnik.hub.sql.ManagedIndex.Spec;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * One way a metric group's change reaches an Entity's fused rows (#2288): a metric join, seen from one of the Entity's
 * sources that gives its first {@code on} column and the whole match key. The group's value of that column selects the
 * source's rows that hold it, compared by its kind as the point's key is ({@link PointKey}) on the value as the view
 * aligns it: a number or a text by its normalised text, a date as a date, a date and time as its instant.
 *
 * <p>The first column only: the view fuses each column on its own (from several sources, or several rows of one), so a
 * row may read a pair no source row holds — but each of its values is one a row holds. Every row meeting the group's
 * first value is a candidate, and the view's read decides, as a lookup's are. The comparison is an expression the hub
 * indexes ({@link #index}), with the tenant first.
 *
 * @param target      which reach this is: {@code <Entity>:<source>:metric:<metric>}
 * @param metric      the joined metric
 * @param sourceTable the source's bare table name
 * @param matchKeys   the source's match key, column by column, as the view groups it
 * @param key         the metric's {@code by} column the reach meets: the join's first
 * @param column      its column's expression on the source, as indexed
 * @param bound       the group's value, an expression of {@code bk.v} (its text)
 */
record MetricReach(String target, String metric, String sourceTable, List<String> matchKeys, String key, String column,
                   String bound) implements Reach {

    private static final ObjectMapper JSON = Mappers.reading().build();

    /** Every reach of an Entity's metric joins: one from each source giving a join's first column and its match key. */
    static List<MetricReach> of(EntityManifest m, EntityViewCompiler.Sources catalog) {
        List<MetricReach> out = new ArrayList<>();
        if (m.resolution() != null) return out;
        for (EntityManifest.Source s : m.sources()) {
            if (m.match().stream().anyMatch(c -> EntityViewCompiler.sourceColumn(m, s, c) == null)) continue;   // fuses nothing
            for (EntityManifest.MetricJoin j : m.metricJoins()) {
                Map.Entry<String, String> first = j.on().entrySet().iterator().next();
                EntityViewCompiler.Aligned aligned = EntityViewCompiler.aligned(m, catalog, s, first.getValue());
                if (aligned == null) continue;   // this source does not give it
                PointKey.Kind kind = PointKey.kind(aligned.type());
                String column = kind == PointKey.Kind.VALUE ? JoinKeys.normalised(aligned.expression()) : aligned.expression();
                String bound = switch (kind) {
                    case VALUE -> JoinKeys.normalised("bk.v");
                    case DATE -> "bk.v::date";
                    // an instant, its text read in UTC (the fan-out's session): with an offset or naive, as the point's
                    // key reads it
                    case INSTANT -> "bk.v::timestamptz";
                };
                out.add(new MetricReach(m.name() + ":" + s.table() + ":metric:" + j.metric(), j.metric(), s.table(),
                    EntityViewCompiler.matchKeyExpressions(m, catalog, s.table()), first.getKey(), column, bound));
            }
        }
        return out;
    }

    /** The index that serves the reverse read: the tenant, then the key's expression. */
    @Override
    public Spec index() {
        return new Spec(EntityViewCompiler.SCHEMA, sourceTable, List.of("tenant_id", column));
    }

    /**
     * A fan-out work row's target for one group of this reach: one row per group of one publication, as the work rows
     * are unique on (process, event, target). {@code hexKey} is the group's {@code join_key} in hex.
     */
    String workTarget(String hexKey) {
        return target + GROUP + hexKey;
    }

    /** The reach a work row's target names: itself, or a metric reach's before its group. */
    static String reachOf(String workTarget) {
        int group = workTarget.indexOf(GROUP);
        return group < 0 ? workTarget : workTarget.substring(0, group);
    }

    private static final char GROUP = '#';

    /** The group's value, bound once, then the source's rows that hold it under an explicit tenant. */
    @Override
    public String fromWhere() {
        StringBuilder sql = new StringBuilder(" FROM (SELECT ?::text AS v) bk, ").append(EntityViewCompiler.SCHEMA)
            .append('.').append(quoteIdent(sourceTable)).append(" WHERE tenant_id = ? AND ").append(column).append(" = ")
            .append(bound);
        for (String k : matchKeys) sql.append(" AND (").append(k).append(") IS NOT NULL");
        return sql.toString();
    }

    /** The group's value of {@link #key}, as text; null when it has none. What a reverse read binds. */
    String valueOf(String groupKey) {
        JsonNode value;
        try {
            value = JSON.readTree(groupKey).get(key);
        } catch (Exception unreadable) {
            throw new IllegalStateException("a metric group's key is not a JSON object", unreadable);
        }
        return value == null || value.isNull() ? null : value.asText();
    }

    /** {@code groupKey} is the group's key as the metric stored it ({@code group_key}): its value of {@link #key}. */
    @Override
    public int bind(PreparedStatement ps, long tenant, String groupKey) throws SQLException {
        ps.setString(1, valueOf(groupKey));
        ps.setLong(2, tenant);
        return 3;
    }
}
