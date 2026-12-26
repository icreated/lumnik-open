package io.lumnik.hub.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;

import java.util.List;
import java.util.Map;

/**
 * Jackson helpers: the null/blank tests of optional config fields read as nodes (the NullNode.asText()=="null" trap),
 * the reader of the JSON the hub keeps in its own columns, and the name a refusal gives a decoded value's type.
 */
public final class JsonNodes {

    private static final ObjectMapper JSON = Mappers.reading().build();

    private JsonNodes() {}

    /**
     * A stored {@code jsonb}'s text read as a tree, the one reader of what the hub keeps as JSON in its own columns (a
     * generation's windows, a row's, a watch's anchors). A corrupt text is the {@link JsonProcessingException} itself:
     * each caller says what that means of it, and keeps it as the cause when it refuses.
     */
    public static JsonNode read(String stored) throws JsonProcessingException {
        return JSON.readTree(stored);
    }

    /**
     * {@link #read} of a column the hub wrote itself: null for null, and a text that is no JSON is an
     * {@link IllegalStateException} saying {@code failure}, the parse failure its cause: the policy of the readers that
     * refuse a corrupt text (a generation's windows, a join memory's absent read, a watch's anchors); a caller words the
     * failure, never rethrows. A row's windows are read otherwise: a corrupt one cites its value by its rule alone.
     */
    public static JsonNode readStored(String stored, String failure) {
        if (stored == null) return null;
        try {
            return JSON.readTree(stored);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(failure, e);
        }
    }

    /** The one mapper of the hub's stored JSON, for a caller that converts a tree to a value. */
    public static ObjectMapper mapper() {
        return JSON;
    }

    /** True iff the node is present, textual, and not blank. */
    public static boolean nonBlank(JsonNode n) {
        return n != null && n.isTextual() && !n.asText().isBlank();
    }

    /**
     * True iff the node is absent — a null reference, a MissingNode, or a NullNode.
     *
     * <p>The last of the three is the one that catches people: YAML spells absence two ways, the key
     * missing and {@code parser:} with nothing after it, and only the first is a MissingNode. This is
     * {@code ConfigDefRunner}'s own reading (it takes present as non-null AND non-missing), so a
     * guard that asks {@code isMissingNode()} alone disagrees with the validator that let the
     * manifest through.
     */
    public static boolean absent(JsonNode v) {
        return v == null || v.isMissingNode() || v.isNull();
    }

    /**
     * True iff the node is {@link #absent} or its text value is blank — the predicate for a STRING
     * field. Non-textual scalar nodes (e.g. number/boolean) are treated as present (not blank).
     *
     * <p>Not interchangeable with {@code absent}: this one exists because {@code NullNode.asText()}
     * is the literal {@code "null"} (non-blank), and it must not be used on a BLOCK, because
     * {@code ObjectNode.asText()} is {@code ""} and it would call every present block blank.
     */
    public static boolean blankOrNull(JsonNode v) {
        return absent(v) || v.asText().isBlank();
    }

    /** The node's text when present and non-blank, else null — for optional string spec fields.
     *  Like its siblings, a null reference (node.get() on an absent field) means absent. */
    public static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
    }

    /** A decoded JSON value's type with its article, as a refusal names it — never its Java class (#2658). */
    /** A JSON node's kind in {@link #typeOf}'s words — {@code a list}, {@code an object} — never Jackson's enum name. */
    public static String kindOf(JsonNode node) {
        return switch (node.getNodeType()) {
            case ARRAY -> "a list";
            case OBJECT, POJO -> "an object";
            case STRING -> "a string";
            case NUMBER -> "a number";
            case BOOLEAN -> "a boolean";
            case NULL -> "null";
            case MISSING -> "nothing";
            case BINARY -> "a value of another kind";
        };
    }

    public static String typeOf(Object value) {
        return switch (value) {
            case null -> "null";
            case CharSequence _ -> "a string";
            case Number _ -> "a number";
            case Boolean _ -> "a boolean";
            case List<?> _ -> "a list";
            case Map<?, ?> _ -> "an object";
            default -> "a value of another kind";
        };
    }
}
