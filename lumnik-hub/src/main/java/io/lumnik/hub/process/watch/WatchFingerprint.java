package io.lumnik.hub.process.watch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricColumns.Kind;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.SequencedMap;
import java.util.Set;

/**
 * Whether two generations of a metric compare for one watch (#2211, spec §10): who is observed (the metric watched, the
 * entity it is computed over, its keys in order and its {@code within} partition), every column the condition reads
 * and everything those depend on, all the way down (each with its kind and its definition, a class with its labels),
 * and the condition, normalised: each filter as written, a number compared by value written by its value. Not in
 * it: the title, a unit, the message, {@code fields}, {@code definition_version}, a column nothing in the condition
 * depends on. So an identical redeploy keeps every observation, and a change to who is observed or to what being
 * inside means starts a new baseline, which {@link #change} names.
 *
 * <p>Stored readable, as {@code jsonb}: equality is the JSON's, object fields in any order, as {@code jsonb} hands
 * them back.
 */
public record WatchFingerprint(JsonNode json) {

    private static final ObjectMapper JSON = new ObjectMapper();

    public WatchFingerprint {
        if (json == null || !json.isObject()) throw new IllegalArgumentException("a fingerprint is a JSON object");
    }

    /**
     * The columns a condition reads, each once, in condition order: each filter's column, then its {@code {column}}
     * operand. What a watch guards (spec §10) and what a decision cites (§11) are the same columns.
     */
    public static List<String> columnsRead(List<ViewFilter> when) {
        Set<String> read = new LinkedHashSet<>();
        for (ViewFilter f : when) {
            read.add(f.column());
            if (f.operandColumn() != null) read.add(f.operandColumn());
        }
        return List.copyOf(read);
    }

    /** {@code when} is the Process's parsed condition; each column it names must be a column of the metric's row. */
    public static WatchFingerprint of(Validated v, List<ViewFilter> when) {
        ObjectNode doc = JSON.createObjectNode();
        doc.put("metric", v.m().name());
        doc.put("source", v.e().entity());
        MetricColumns.keys(v).forEach(doc.putArray("keys")::add);
        v.m().across().within().forEach(doc.putArray("within")::add);
        SequencedMap<String, Column> closure = MetricColumns.closure(v, columnsRead(when));
        ObjectNode columns = doc.putObject("columns");
        closure.forEach((name, c) -> {
            ObjectNode column = columns.putObject(name);
            column.put("kind", c.kind().stored());
            if (c.definition() != null) column.put("definition", c.definition());
            if (!c.labels().isEmpty()) c.labels().forEach(column.putArray("labels")::add);
        });
        when.stream().map(f -> written(f, closure.get(f.column()).kind())).sorted()
            .forEach(doc.putArray("condition")::add);
        return new WatchFingerprint(doc);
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
     * reader needs it: who is observed, then the condition, then each column this one reads (in its order), then the
     * ones only {@code before} read. A part missing from a parsed document reads as empty.
     */
    public String change(WatchFingerprint before) {
        if (!json.path("metric").equals(before.json.path("metric"))) return "the watched metric changed";
        if (!json.path("source").equals(before.json.path("source"))) return "the source of the metric changed";
        if (!part("keys").equals(before.part("keys"))) return "the keys of the metric changed";
        if (!part("within").equals(before.part("within"))) return "the within partition changed";
        if (!part("condition").equals(before.part("condition"))) return "the condition changed";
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

    /**
     * A filter as written: {@code column op value}, a column operand as {@code {name}}. A plain decimal the evaluator
     * compares by value (an ordering, or {@code =} on a number column) is written by its value, so {@code 15.0} is
     * {@code 15}; on a text column {@code =} compares text, and {@code 01} stays {@code 01}.
     */
    private static String written(ViewFilter f, Kind kind) {
        String operand = f.operandColumn() != null ? "{" + f.operandColumn() + "}" : f.value();
        if (f.operandColumn() == null && ViewFilter.isNumeric(f.value()) && (f.ordering() || kind == Kind.NUMBER))
            operand = new BigDecimal(f.value().strip()).stripTrailingZeros().toPlainString();
        return f.column() + " " + f.op() + " " + operand;
    }
}
