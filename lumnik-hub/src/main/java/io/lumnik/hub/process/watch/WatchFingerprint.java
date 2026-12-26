package io.lumnik.hub.process.watch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.metric.CompiledRules;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricColumns.Kind;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.view.ViewFilter;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.SequencedMap;
import java.util.Set;

/**
 * Whether two generations of a metric compare for one watch (#2211, spec §10): who is observed (the metric watched, the
 * entity it is computed over, its keys in order and its {@code within} partition), every column the condition reads
 * and everything those depend on, all the way down (each with its kind and its definition, a class with its labels),
 * and the condition, normalised: each filter as written, a number compared by value written by its value (a table of
 * bands: each band's name and lines, then the default's name, #2301). Not in
 * it: the title, a unit, the message, {@code fields}, {@code definition_version}, a column nothing in the condition
 * depends on. So an identical redeploy keeps every observation, and a change to who is observed or to what being
 * inside means starts a new baseline, which {@link #change} names. The rule of a periods entry the message or the
 * fields read alone is the watch's anchors' (#2304, {@link WatchTransition.Anchor}), not the fingerprint's.
 *
 * <p>Stored readable, as {@code jsonb}: equality is the JSON's, object fields in any order, as {@code jsonb} hands
 * them back.
 */
public record WatchFingerprint(JsonNode json) {

    private static final ObjectMapper JSON = Mappers.canonical().build();

    public WatchFingerprint {
        if (json == null || !json.isObject()) throw new IllegalArgumentException("a fingerprint is a JSON object");
    }

    /**
     * The columns a condition reads, each once, in condition order: each filter's column, then its {@code {column}}
     * operand, or the column holding a clock's duration (#2409). What a watch guards (spec §10) and what a decision
     * cites (§11) are the same columns.
     */
    public static List<String> columnsRead(List<ViewFilter> when) {
        Set<String> read = new LinkedHashSet<>();
        for (ViewFilter f : when) {
            read.add(f.column());
            if (f.operandColumn() != null) read.add(f.operandColumn());
            if (f.clock() != null && f.clock().column() != null) read.add(f.clock().column());
        }
        return List.copyOf(read);
    }

    /**
     * {@code rule} is the Process's, parsed; each column it names must be a column of the metric's row. A {@code when}
     * Process writes its condition, as it always has. A table of bands (#2301) writes, in its place, each band's name
     * and its lines in declared order, then the default's name: renaming a band or the default, or reordering the
     * bands, is a new baseline. Its columns are those of every band's lines. {@code rules} are those the metric's stored
     * version was compiled by ({@link CompiledRules}): a column whose figure follows one says so.
     */
    public static WatchFingerprint of(Validated v, Rule rule, List<String> rules) {
        if (!rule.table().declared()) return of(v, rule.conds(), rules);
        ObjectNode doc = JSON.createObjectNode();
        SequencedMap<String, Column> closure = observed(doc, v, rule.conds(), rules);
        ArrayNode bands = doc.putArray("bands");
        for (int i = 0; i < rule.lines().size(); i++)
            condition(bands.addObject().put("name", rule.table().bands().get(i).name()), rule.lines().get(i), closure);
        doc.put("default", rule.table().otherwise().name());
        return new WatchFingerprint(doc);
    }

    /** A {@code when} Process's fingerprint: {@code when} is its parsed condition. */
    private static WatchFingerprint of(Validated v, List<ViewFilter> when, List<String> rules) {
        ObjectNode doc = JSON.createObjectNode();
        condition(doc, when, observed(doc, v, when, rules));
        return new WatchFingerprint(doc);
    }

    /**
     * Writes who is observed, and every column {@code read} depends on, each with its kind and its definition, into
     * {@code doc}; returns those columns.
     */
    private static SequencedMap<String, Column> observed(ObjectNode doc, Validated v, List<ViewFilter> read,
                                                          List<String> rules) {
        doc.put("metric", v.m().name());
        doc.put("source", v.e().entity());
        MetricColumns.keys(v).forEach(doc.putArray("keys")::add);
        v.m().across().within().forEach(doc.putArray("within")::add);
        SequencedMap<String, Column> closure = MetricColumns.closure(v, columnsRead(read));
        ObjectNode columns = doc.putObject("columns");
        closure.forEach((name, c) -> {
            ObjectNode column = columns.putObject(name);
            column.put("kind", c.kind().stored());
            if (c.definition() != null) column.put("definition", c.definition());
            List<String> followed = CompiledRules.of(v, name, rules);
            if (!followed.isEmpty()) followed.forEach(column.putArray("rules")::add);
            if (!c.labels().isEmpty()) c.labels().forEach(column.putArray("labels")::add);
        });
        return closure;
    }

    /** The lines, each written as {@link ConditionText} writes it, sorted, under {@code condition}. */
    private static void condition(ObjectNode doc, List<ViewFilter> lines, SequencedMap<String, Column> closure) {
        lines.stream().map(f -> ConditionText.written(f, closure.get(f.column()).kind() == Kind.NUMBER)).sorted()
            .forEach(doc.putArray("condition")::add);
    }

    /** A fingerprint as the {@code jsonb} column returns it. */
    public static WatchFingerprint parse(String stored) {
        try {
            return new WatchFingerprint(JSON.readTree(stored));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("a stored fingerprint is not JSON", e);
        }
    }

    /** Compact JSON, for the {@code jsonb} column. */
    public String text() {
        try {
            return JSON.writeValueAsString(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a fingerprint could not be written", e);   // never for a tree
        }
    }

    /**
     * Null when this fingerprint and {@code before} compare; otherwise the first part that changed, in the order a
     * reader needs it: who is observed, then the condition, then the bands and their default, then each column this one
     * reads (in its order), then the ones only {@code before} read. A part missing from a parsed document reads as empty.
     */
    public String change(WatchFingerprint before) {
        if (!json.path("metric").equals(before.json.path("metric"))) return "the watched metric changed";
        if (!json.path("source").equals(before.json.path("source"))) return "the source of the metric changed";
        if (!part("keys").equals(before.part("keys"))) return "the keys of the metric changed";
        if (!part("within").equals(before.part("within"))) return "the within partition changed";
        if (!part("condition").equals(before.part("condition"))) return "the condition changed";
        if (!part("bands").equals(before.part("bands")) || !json.path("default").equals(before.json.path("default")))
            return "the bands changed";
        JsonNode mine = json.path("columns");
        JsonNode theirs = before.json.path("columns");
        Set<String> names = new LinkedHashSet<>();
        mine.fieldNames().forEachRemaining(names::add);
        theirs.fieldNames().forEachRemaining(names::add);
        for (String name : names) {
            JsonNode now = mine.get(name);
            JsonNode then = theirs.get(name);
            if (now != null && then != null && !now.path("kind").equals(then.path("kind")))
                return "the kind of " + name + " changed";
            if (now == null || !now.equals(then)) return "the definition of " + name + " changed";
        }
        return null;
    }

    private JsonNode part(String name) {
        JsonNode n = json.get(name);
        return n == null ? JSON.createArrayNode() : n;
    }
}
