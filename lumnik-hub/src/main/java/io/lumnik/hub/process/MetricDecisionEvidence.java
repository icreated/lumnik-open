package io.lumnik.hub.process;

import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricValidator.Validated;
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
import java.util.List;
import java.util.Map;

/**
 * What a decision opened by a metric cites (#2213, spec §11): the generation it was read from, the whole group, the
 * condition as declared, the values the condition read — each with its unit and definition from the manifest, never
 * from text a model wrote — a margin where one means something, the last generation the group was definitely outside,
 * its disputed count, and its scope. Pure: what the evaluation already holds at an entry.
 */
public final class MetricDecisionEvidence {

    /** The digits a margin's threshold may hold on each side of the point, written plainly. */
    private static final int PLAIN_DIGITS = 38;

    private MetricDecisionEvidence() {}

    public static Map<String, Object> of(Fits f, StoredProcess p, long generation, Instant asOf, Instant computedAt,
                                         Change.Enter e) {
        Map<String, Object> point = e.point();
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("name", f.metric().name());
        // the metric's by, in its order (#2225): an array, which the outbox's jsonb keeps in order — the subject below
        // is an object, whose keys jsonb sorts by length; an immutable copy, written once with the decision
        metric.put("by", List.copyOf(f.v().m().by()));
        metric.put("title", f.v().m().title());
        metric.put("definition_version", f.metric().definitionVersion());
        metric.put("generation", generation);
        metric.put("as_of", asOf == null ? null : asOf.toString());
        metric.put("computed_at", computedAt.toString());

        Map<String, Object> subject = new LinkedHashMap<>();
        for (String key : MetricColumns.keys(f.v())) subject.put(key, point.get(key));

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("metric", metric);
        evidence.put("subject", subject);
        evidence.put("condition", p.when());
        evidence.put("values", values(f.v(), f.when(), point));
        Map<String, Object> margin = margin(f.when(), point);
        if (margin != null) evidence.put("margin", margin);
        evidence.put("entered_since", Map.of("last_outside_generation", e.enteredSince()));
        evidence.put("disputed", point.get(MetricCompiler.DISPUTED_COLUMN));
        evidence.put("scope", p.scope());
        return evidence;
    }

    /** Each column the condition reads, with its unit and its definition as the Ask cites them. */
    private static List<Map<String, Object>> values(Validated v, List<ViewFilter> when, Map<String, Object> point) {
        List<Map<String, Object>> values = new ArrayList<>();
        for (String column : WatchFingerprint.columnsRead(when)) {
            Column c = MetricColumns.column(v, column);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("column", column);
            value.put("value", point.get(column));
            value.put("unit", c.unit());
            value.put("definition", CitedColumn.words(c.definition(), c.meaning()));   // as the Ask cites it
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
