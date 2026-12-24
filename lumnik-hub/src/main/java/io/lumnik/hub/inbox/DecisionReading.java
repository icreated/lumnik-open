package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.view.ViewFilter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A decision's condition as its stored evidence holds it (#2222, spec §6), read once here with the {@code when:}
 * grammar's own parser so no client has to: per condition, the column, the operator, the observed value with its
 * unit and definition, the operand and the operator that ends it; then, as {@code cited}, every other value the
 * evidence holds — what its message shows (#2305). Neutral — no words, no language — and additive: the
 * evidence is not touched. Everything comes from the evidence, nothing from the metric or the Process as they stand
 * now. All or nothing: a reading missing one condition would say the wrong thing about when the group leaves.
 */
public final class DecisionReading {

    /** A numeric keeps every digit the decision wrote, its scale too (590.00 stays 590.00): never through a double. */
    private static final ObjectMapper JSON = Mappers.reading()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build();

    /** The operator that ends each one: {@code when:} has no {@code !=}, so the last two are words. */
    private static final Map<String, String> END = Map.of(
        ">", "<=", ">=", "<", "<", ">=", "<=", ">", "=", "not_equal", "~", "not_contains");

    /** The key a periodic value's window is held under, in the evidence and in its reading (#2304). */
    static final String WINDOW = "window";

    /** The key an unfolded definition's parts are held under, in the evidence and in its reading (#2362). */
    static final String PARTS = "parts";

    private DecisionReading() {}

    /**
     * #2362: a cited value without its {@code parts}, in place; whether it held them. They say its definition again, cut
     * up for the app's « Pourquoi », a periodic formula's window last: the model and the explanation check read the
     * definition alone, as before them.
     */
    static boolean withoutParts(JsonNode value) {
        return value instanceof ObjectNode o && o.remove(PARTS) != null;
    }

    /** A stored evidence's text read with this exact reader (#2223's check); null when null, blank or malformed. */
    static JsonNode tree(String json) {
        if (json == null) return null;
        try {
            JsonNode node = JSON.readTree(json);
            return node == null || node.isMissingNode() ? null : node;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Every value {@code evidence} cites, in its order: its {@code values}, then — a window an Entity joins (#2304) —
     * those of its joined {@code metrics} and its {@code formulas}.
     */
    static List<JsonNode> citedValues(JsonNode evidence) {
        List<JsonNode> cited = new ArrayList<>();
        evidence.path("values").forEach(cited::add);
        for (JsonNode metric : evidence.path("metrics")) metric.path("values").forEach(cited::add);
        evidence.path("formulas").forEach(cited::add);
        return cited;
    }

    /** The reading of a stored evidence's text, or null when there is none to give (spec §6's omissions). */
    public static ObjectNode of(String evidenceJson) {
        JsonNode evidence = tree(evidenceJson);
        return evidence == null ? null : of(evidence);
    }

    /** The reading of an evidence already read with {@link #tree}; null when there is none to give. */
    static ObjectNode of(JsonNode evidence) {
        JsonNode condition = evidence.path("condition");
        if (!condition.isArray()) return null;
        Map<String, JsonNode> values = byColumn(evidence.path("values"));
        ArrayNode conditions = JSON.createArrayNode();
        Set<String> named = new HashSet<>();
        for (JsonNode text : condition) {
            ObjectNode read = text.isTextual() ? condition(text.asText(), values, named) : null;
            if (read == null) return null;
            conditions.add(read);
        }
        ObjectNode reading = JSON.createObjectNode();
        reading.put("match", "all");
        reading.put("endsWhen", "any");
        reading.set("conditions", conditions);
        ArrayNode cited = cited(evidence.path("values"), named);
        if (!cited.isEmpty()) reading.set("cited", cited);
        return reading;
    }

    /**
     * #2305: each value the evidence cites that no condition names — what its message and its fields show — in the
     * evidence's order, with its value, unit and definition, so a reader can inspect what the message states.
     */
    private static ArrayNode cited(JsonNode values, Set<String> named) {
        ArrayNode cited = JSON.createArrayNode();
        if (!values.isArray()) return cited;
        Set<String> seen = new HashSet<>(named);
        for (JsonNode v : values) {
            if (!v.isObject() || !v.path("column").isTextual() || !seen.add(v.get("column").asText())) continue;
            ObjectNode read = JSON.createObjectNode();
            read.put("column", v.get("column").asText());
            copy(v, read);
            cited.add(read);
        }
        return cited;
    }

    /** The evidence's {@code values} by column; empty when they are not a list of objects naming one. */
    private static Map<String, JsonNode> byColumn(JsonNode values) {
        Map<String, JsonNode> byColumn = new HashMap<>();
        if (!values.isArray()) return byColumn;
        for (JsonNode v : values)
            if (v.isObject() && v.path("column").isTextual()) byColumn.putIfAbsent(v.get("column").asText(), v);
        return byColumn;
    }

    /**
     * One condition read, or null when it does not parse or names a column the evidence holds no value of; the columns
     * it names are added to {@code named}.
     */
    private static ObjectNode condition(String text, Map<String, JsonNode> values, Set<String> named) {
        ViewFilter f;
        try {
            f = ViewFilter.parseProcessCondition(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
        JsonNode observed = values.get(f.column());
        if (observed == null) return null;
        named.add(f.column());
        if (f.operandColumn() != null) named.add(f.operandColumn());
        ObjectNode operand = JSON.createObjectNode();
        if (f.clock() != null) {
            // a subject's own duration is read with it, as a column operand is: absent, nothing is read
            if (f.clock().column() != null && values.get(f.clock().column()) == null) return null;
            operand.put("kind", "clock");   // #2409: written one way, as the watch's fingerprint writes it
            operand.put("value", f.clock().text());
        } else if (f.operandColumn() != null) {
            JsonNode other = values.get(f.operandColumn());
            if (other == null) return null;
            operand.put("kind", "column");
            operand.put("column", f.operandColumn());
            copy(other, operand);
        } else {
            operand.put("kind", f.ordering() ? f.operandType().name().toLowerCase(Locale.ROOT) : "text");
            operand.put("value", f.value());
        }
        ObjectNode read = JSON.createObjectNode();
        read.put("column", f.column());
        read.put("operator", f.op());
        copy(observed, read);
        read.set("operand", operand);
        read.put("endOperator", END.get(f.op()));
        return read;
    }

    /**
     * A {@code values} entry's value, unit and definition, as the evidence wrote them (an absent one is null); and a
     * periodic value's {@code window} (#2304) and an unfolded definition's {@code parts} (#2362), only when it has
     * them: a reading of any other value is as before.
     */
    private static void copy(JsonNode entry, ObjectNode into) {
        for (String field : new String[]{"value", "unit", "definition"}) {
            JsonNode node = entry.get(field);
            into.set(field, node == null ? NullNode.getInstance() : node.deepCopy());
        }
        for (String field : new String[]{WINDOW, PARTS})
            if (entry.has(field)) into.set(field, entry.get(field).deepCopy());
    }
}
