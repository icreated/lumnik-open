package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.view.ViewFilter;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A decision's condition as its stored evidence holds it (#2222, spec §6), read once here with the {@code when:}
 * grammar's own parser so no client has to: per condition, the column, the operator, the observed value with its
 * unit and definition, the operand and the operator that ends it. Neutral — no words, no language — and additive: the
 * evidence is not touched. Everything comes from the evidence, nothing from the metric or the Process as they stand
 * now. All or nothing: a reading missing one condition would say the wrong thing about when the group leaves.
 */
public final class DecisionReading {

    /** A numeric keeps every digit the decision wrote, its scale too (590.00 stays 590.00): never through a double. */
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    /** The operator that ends each one: {@code when:} has no {@code !=}, so the last two are words. */
    private static final Map<String, String> END = Map.of(
        ">", "<=", ">=", "<", "<", ">=", "<=", ">", "=", "not_equal", "~", "not_contains");

    private DecisionReading() {}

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
        for (JsonNode text : condition) {
            ObjectNode read = text.isTextual() ? condition(text.asText(), values) : null;
            if (read == null) return null;
            conditions.add(read);
        }
        ObjectNode reading = JSON.createObjectNode();
        reading.put("match", "all");
        reading.put("endsWhen", "any");
        reading.set("conditions", conditions);
        return reading;
    }

    /** The evidence's {@code values} by column; empty when they are not a list of objects naming one. */
    private static Map<String, JsonNode> byColumn(JsonNode values) {
        Map<String, JsonNode> byColumn = new HashMap<>();
        if (!values.isArray()) return byColumn;
        for (JsonNode v : values)
            if (v.isObject() && v.path("column").isTextual()) byColumn.putIfAbsent(v.get("column").asText(), v);
        return byColumn;
    }

    /** One condition read, or null when it does not parse or names a column the evidence holds no value of. */
    private static ObjectNode condition(String text, Map<String, JsonNode> values) {
        ViewFilter f;
        try {
            f = ViewFilter.parseProcessCondition(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
        JsonNode observed = values.get(f.column());
        if (observed == null) return null;
        ObjectNode operand = JSON.createObjectNode();
        if (f.operandColumn() != null) {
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

    /** A {@code values} entry's value, unit and definition, as the evidence wrote them (an absent one is null). */
    private static void copy(JsonNode entry, ObjectNode into) {
        for (String field : new String[]{"value", "unit", "definition"}) {
            JsonNode node = entry.get(field);
            into.set(field, node == null ? NullNode.getInstance() : node.deepCopy());
        }
    }
}
