package io.lumnik.hub.process;

import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.Measure.Formula;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.StoredCitation.CitedColumn;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a decision opened by a metric cites (#2213, spec §11): the generation it was read from, the whole group, the
 * condition as declared, the values it shows — its condition's, its message's and its fields' (#2305), each with its
 * unit and definition from the manifest, a formula unfolded (#2303), never from text a model wrote — a margin where one
 * means something, the last generation the group was definitely outside, its disputed count, and its scope. Pure: what
 * the evaluation already holds at an entry.
 */
public final class MetricDecisionEvidence {

    /** The digits a margin's threshold may hold on each side of the point, written plainly. */
    private static final int PLAIN_DIGITS = 38;

    private MetricDecisionEvidence() {}

    /**
     * A metric's result as a decision cites it, what {@code lm inbox get} and the PWA read: its name and title, its
     * definition version, the generation, its {@code as_of} and {@code computed_at} as instants.
     */
    public static Map<String, Object> head(String name, String title, Object definitionVersion, Object generation, String asOf,
                                    String computedAt) {
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("name", name);
        metric.put("title", title);
        metric.put("definition_version", definitionVersion);
        metric.put("generation", generation);
        metric.put("as_of", asOf);
        metric.put("computed_at", computedAt);
        return metric;
    }

    public static Map<String, Object> of(Fits f, StoredProcess p, long generation, Instant asOf, Instant computedAt,
                                         Change.Enter e) {
        Map<String, Object> point = e.point();
        Map<String, Object> metric = head(f.metric().name(), f.v().m().title(), f.metric().definitionVersion(), generation,
            asOf == null ? null : asOf.toString(), computedAt.toString());
        // the metric's by, in its order (#2225): an array, which the outbox's jsonb keeps in order — the subject below
        // is an object, whose keys jsonb sorts by length; an immutable copy, written once with the decision
        metric.put("by", List.copyOf(f.v().m().by()));

        Map<String, Object> subject = new LinkedHashMap<>();
        for (String key : MetricColumns.keys(f.v())) subject.put(key, point.get(key));

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("metric", metric);
        evidence.put("subject", subject);
        evidence.put("condition", p.when());
        evidence.put("values", values(f.v(), cited(f.v(), f.when(), p), point));
        Map<String, Object> margin = margin(f.when(), point);
        if (margin != null) evidence.put("margin", margin);
        evidence.put("entered_since", Map.of("last_outside_generation", e.enteredSince()));
        evidence.put("disputed", point.get(MetricCompiler.DISPUTED_COLUMN));
        evidence.put("scope", p.scope());
        return evidence;
    }

    /**
     * What the decision shows (#2305), each column once: the condition's, then its message's, then its declared
     * fields'. A key the message or the fields name is the group's, cited in the subject; the disputed count is the
     * evidence's own {@code disputed}.
     */
    public static Set<String> cited(Validated v, List<ViewFilter> when, StoredProcess p) {
        Set<String> cited = new LinkedHashSet<>(WatchFingerprint.columnsRead(when));
        List<String> shown = new ArrayList<>(MessageTemplate.placeholders(p.emitMessage()));
        if (p.emitFields() != null) shown.addAll(p.emitFields());
        List<String> keys = MetricColumns.keys(v);
        for (String column : shown)
            if (!keys.contains(column) && !column.equals(MetricCompiler.DISPUTED_COLUMN)) cited.add(column);
        return cited;
    }

    /**
     * Each column cited, with its unit and its definition: a measure's unfolded (#2303) — a formula with every measure
     * it reads — any other as the Ask cites it.
     */
    public static List<Map<String, Object>> values(Validated v, Set<String> columns, Map<String, Object> point) {
        // the citation is built once, and only when a formula is cited: the only measure it unfolds
        StoredCitation citation = columns.stream().anyMatch(c -> v.m().measures().get(c) instanceof Formula)
            ? StoredCitation.of(v) : null;
        List<Map<String, Object>> values = new ArrayList<>();
        for (String column : columns) {
            Column c = MetricColumns.column(v, column);
            String unfolded = citation == null ? null : citation.unfolded(column);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("column", column);
            value.put("value", point.get(column));
            value.put("unit", c.unit());
            value.put("definition", unfolded != null ? unfolded : CitedColumn.words(c.definition(), c.meaning()));
            values.add(value);
        }
        return values;
    }

    /**
     * How far inside the group is, for one ordering filter against a number only (spec §11): a class, an equality, a
     * substring, several filters or a {@code {column}} operand have no universal margin, and none is invented. Null
     * when there is none.
     */
    private static Map<String, Object> margin(List<ViewFilter> when, Map<String, Object> point) {
        if (when.size() != 1) return null;
        ViewFilter filter = when.getFirst();
        BigDecimal threshold = filter.ordering() && filter.operandColumn() == null ? filter.numericOperand() : null;
        // written plainly, at most 38 digits each side of the point, the bound = compares by (#1338): 1e2 is 100, but
        // 1e-9999 or 1e9999, which compare, would write ten thousand digits into every decision
        if (threshold == null || threshold.scale() > PLAIN_DIGITS || threshold.precision() - threshold.scale() > PLAIN_DIGITS)
            return null;
        threshold = threshold.setScale(Math.max(threshold.scale(), 0));   // 1e2 is written 100, never 1E+2
        BigDecimal value = switch (point.get(filter.column())) {
            case BigDecimal d -> d;
            case Long count -> BigDecimal.valueOf(count);   // _disputed
            case null, default -> null;
        };
        if (value == null) return null;
        BigDecimal distance = filter.op().startsWith("<") ? threshold.subtract(value) : value.subtract(threshold);
        Map<String, Object> margin = new LinkedHashMap<>();
        margin.put("column", filter.column());
        margin.put("operator", filter.op());
        margin.put("threshold", threshold);
        margin.put("value", value);
        margin.put("distance_inside", distance.signum() == 0 ? BigDecimal.ZERO : distance);   // 0, never 0.00 or 0E-7
        return margin;
    }
}
