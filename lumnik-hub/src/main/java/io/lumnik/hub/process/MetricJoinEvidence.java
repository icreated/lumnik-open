package io.lumnik.hub.process;

import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.hub.entity.EntityFormulaCitation;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.entity.JoinedWindows.Cited;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.StoredCitation.Unfolded;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.view.ViewFilter;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What a decision on a row of an Entity joining a metric keeps of it (#2288, spec « Proof »): for each joined metric whose
 * columns the condition, the message or the declared fields read — for a table of bands (#2301), the lines the decision
 * shows and its band's message and fields ({@link BandDecision#cited}) — the generation the row was read with — its id,
 * definition version, {@code as_of} and {@code computed_at}, from the row itself (the view's reserved columns), never
 * fetched again by an id a publication may have deleted since — and each value read, with its unit and its definition,
 * from that definition version, written now. A formula of the Entity (#2300) reads its operands, transitively: they are
 * read too, so each metric it computed from has its own head — the vector of results read, never one {@code as_of} —
 * and the formula itself is cited under {@code formulas}, its definition unfolded with the same citations
 * ({@link EntityFormulaCitation}). Null when the row reads neither a joined metric nor a formula.
 */
public final class MetricJoinEvidence {

    private MetricJoinEvidence() {
    }

    /**
     * What one decide batch reads once, whatever number of its decisions read it: each stored Entity by name, each
     * metric's citation by its definition version (#2304), and the windows its rows hold, by their text. Keyed by what
     * names it, so no entry is ever read for another; made for one batch, and let go with it.
     */
    static final class Batch {

        private record Version(String metric, int version) {}

        private final Map<String, Optional<EntityManifest>> entities = new HashMap<>();
        private final Map<Version, Optional<StoredCitation>> citations = new HashMap<>();
        final JoinedWindows.Memo windows = new JoinedWindows.Memo();
    }

    /**
     * {@code shown}: the columns the decision shows — a {@code when} Process's every column, a table's those of the band
     * it decides on ({@link BandDecision#cited}); asked only once the stored Entity joins a metric or computes a
     * formula, so a decision on a plain table pays nothing for it. {@code batch}: what the decide batch this decision
     * belongs to read already, added to as this one reads.
     */
    static Map<String, Object> of(Connection c, long tenant, ProcessConsumer.Rule rule, Supplier<Set<String>> shown,
                                  Map<String, Object> content, Batch batch) {
        if (content == null) return null;
        // never judged by the row's reserved columns: a formula over the row alone joins no metric, so it carries none;
        // only the stored Entity says whether a column read is a formula
        String entity = EntityViewCompiler.entityNameFromView(rule.process().onTable());
        if (entity == null) return null;
        Optional<EntityManifest> m = batch.entities.computeIfAbsent(entity,
            name -> MetricJoiners.storedEntity(c, tenant, name));
        if (m.isEmpty() || (m.get().metricJoins().isEmpty() && m.get().formulas().isEmpty())) return null;
        Set<String> read = m.get().withFormulaOperands(shown.get());
        List<Map<String, Object>> metrics = new ArrayList<>();
        Map<String, StoredCitation> byMetric = new HashMap<>();
        for (EntityManifest.MetricJoin j : m.get().metricJoins()) {
            if (j.map().values().stream().noneMatch(read::contains)) continue;
            StoredCitation citation = citation(c, tenant, j, content, batch);
            byMetric.put(j.metric(), citation);
            metrics.add(metric(j, citation, read, content, batch.windows));
        }
        List<Map<String, Object>> formulas = EntityFormulaCitation.valuesOf(m.get(), read, content,
            EntityFormulaCitation.unfoldings(m.get(), read, byMetric), byMetric, batch.windows);
        if (metrics.isEmpty() && formulas.isEmpty()) return null;
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("metrics", metrics);
        if (!formulas.isEmpty()) evidence.put("formulas", formulas);
        return evidence;
    }

    /**
     * The columns a {@code when} Process reads, each part under the path of the manifest that cites it, in that order:
     * {@code spec.when}, {@code spec.emit.message}, {@code spec.emit.fields} (null: none) — what a refusal names.
     */
    static SequencedMap<String, List<String>> readSources(List<ViewFilter> when, String message, List<String> fields) {
        SequencedMap<String, List<String>> sources = new LinkedHashMap<>();
        sources.put("spec.when", WatchFingerprint.columnsRead(when));
        sources.put("spec.emit.message", MessageTemplate.placeholders(message));
        sources.put("spec.emit.fields", fields == null ? List.of() : fields);
        return sources;
    }

    /**
     * The citation of the definition version the row read of {@code j}'s metric, read once per batch; null: it read
     * none, or it is gone.
     */
    private static StoredCitation citation(Connection c, long tenant, EntityManifest.MetricJoin j,
                                           Map<String, Object> content, Batch batch) {
        Object version = content.get("_" + j.metric() + "_definition_version");
        if (version == null) return null;
        int at = ((Number) version).intValue();
        return batch.citations.computeIfAbsent(new Batch.Version(j.metric(), at),
            v -> MetricStore.citationAt(c, tenant, j.metric(), at)).orElse(null);
    }

    private static Map<String, Object> metric(EntityManifest.MetricJoin j, StoredCitation citation, Set<String> read,
                                              Map<String, Object> content, JoinedWindows.Memo windows) {
        String prefix = "_" + j.metric() + "_";
        Map<String, Object> metric = MetricDecisionEvidence.head(j.metric(), citation == null ? null : citation.title(),
            content.get(prefix + "definition_version"), content.get(prefix + "generation"),
            TemporalText.render(content.get(prefix + "as_of")),
            TemporalText.render(content.get(prefix + "computed_at")));
        metric.put("values", values(citation, j, read, content, windows));
        return metric;
    }

    /**
     * Each joined value the row's Process read, with its unit and its definition from {@code citation} (null: neither
     * is known); a formula unfolded with every measure it reads (#2303), as a decision on a metric cites it. A column of
     * a periods entry (#2304) is cited with the window its row was read with, as a decision on the metric cites it: its
     * definition followed by the window, and a {@code window} object; a row with none cites its rule alone.
     * {@code windows}: the windows its batch of rows holds, each read once.
     */
    public static List<Map<String, Object>> values(StoredCitation citation, EntityManifest.MetricJoin j, Set<String> read,
                                                   Map<String, Object> content, JoinedWindows.Memo windows) {
        Map<String, CitedMeasure> cited = new LinkedHashMap<>();
        if (citation != null) citation.cited(j.map().keySet()).forEach(x -> cited.put(x.column(), x));
        List<Map<String, Object>> values = new ArrayList<>();
        j.map().forEach((measure, column) -> {
            if (!read.contains(column)) return;
            CitedMeasure x = cited.get(measure);
            Unfolded unfolded = citation == null ? null : citation.unfolding(measure);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("column", column);
            value.put("measure", measure);
            value.put("value", content.get(column));
            value.put("unit", x == null ? null : x.unit());
            String definition = unfolded != null ? unfolded.definition() : x == null ? null : x.definition();
            Optional<Cited> window = JoinedWindows.of(content, j.metric(), citation, measure, windows);
            window.ifPresentOrElse(w -> w.window().cite(value, w.entry(), definition),
                () -> value.put("definition", definition));
            // #2369: the parts an unfolded definition joins, as a decision on the metric hands them (#2362)
            if (unfolded != null && !unfolded.parts().isEmpty()) {
                value.put(Unfolded.PARTS, unfolded.partsAfter(window.map(Cited::window).orElse(null)));
            }
            values.add(value);
        });
        return values;
    }
}
