package io.lumnik.hub.process;

import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.sql.TemporalText;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a decision on a row of an Entity joining a metric keeps of it (#2288, spec « Proof »): for each joined metric whose
 * columns the condition, the message or the declared fields read, the generation the row was read with — its id,
 * definition version, {@code as_of} and {@code computed_at}, from the row itself (the view's reserved columns), never
 * fetched again by an id a publication may have deleted since — and each value read, with its unit and its definition,
 * from that definition version, written now. Null when the row reads no joined metric.
 */
public final class MetricJoinEvidence {

    private MetricJoinEvidence() {
    }

    static Map<String, Object> of(Connection c, long tenant, ProcessConsumer.Rule rule, Map<String, Object> content) {
        // a row of a view joining no metric carries none of its reserved columns: nothing to read, nothing parsed
        if (content == null || content.keySet().stream().noneMatch(k -> k.startsWith("_") && k.endsWith("_generation")))
            return null;
        String entity = EntityViewCompiler.entityNameFromView(rule.process().onTable());
        if (entity == null) return null;
        Optional<EntityManifest> m = MetricJoiners.storedEntity(c, tenant, entity);
        if (m.isEmpty() || m.get().metricJoins().isEmpty()) return null;
        Set<String> read = new LinkedHashSet<>(WatchFingerprint.columnsRead(rule.conds()));
        read.addAll(MessageTemplate.placeholders(rule.process().emitMessage()));
        if (rule.process().emitFields() != null) read.addAll(rule.process().emitFields());
        List<Map<String, Object>> metrics = new ArrayList<>();
        for (EntityManifest.MetricJoin j : m.get().metricJoins()) {
            if (j.map().values().stream().noneMatch(read::contains)) continue;
            metrics.add(metric(c, tenant, j, read, content));
        }
        return metrics.isEmpty() ? null : Map.of("metrics", metrics);
    }

    private static Map<String, Object> metric(Connection c, long tenant, EntityManifest.MetricJoin j, Set<String> read,
                                              Map<String, Object> content) {
        String prefix = "_" + j.metric() + "_";
        Object version = content.get(prefix + "definition_version");
        StoredCitation citation = version == null ? null : MetricStore.definition(c, tenant, j.metric(),
            ((Number) version).intValue()).map(json -> StoredCitation.parse(j.metric(), json)).orElse(null);
        Map<String, Object> metric = MetricDecisionEvidence.head(j.metric(), citation == null ? null : citation.title(),
            version, content.get(prefix + "generation"), TemporalText.render(content.get(prefix + "as_of")),
            TemporalText.render(content.get(prefix + "computed_at")));
        metric.put("values", values(citation, j, read, content));
        return metric;
    }

    /**
     * Each joined value the row's Process read, with its unit and its definition from {@code citation} (null: neither
     * is known); a formula unfolded with every measure it reads (#2303), as a decision on a metric cites it.
     */
    public static List<Map<String, Object>> values(StoredCitation citation, EntityManifest.MetricJoin j, Set<String> read,
                                            Map<String, Object> content) {
        Map<String, CitedMeasure> cited = new LinkedHashMap<>();
        if (citation != null) citation.cited(j.map().keySet()).forEach(x -> cited.put(x.column(), x));
        List<Map<String, Object>> values = new ArrayList<>();
        j.map().forEach((measure, column) -> {
            if (!read.contains(column)) return;
            CitedMeasure x = cited.get(measure);
            String unfolded = citation == null ? null : citation.unfolded(measure);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("column", column);
            value.put("measure", measure);
            value.put("value", content.get(column));
            value.put("unit", x == null ? null : x.unit());
            value.put("definition", unfolded != null ? unfolded : x == null ? null : x.definition());
            values.add(value);
        });
        return values;
    }
}
