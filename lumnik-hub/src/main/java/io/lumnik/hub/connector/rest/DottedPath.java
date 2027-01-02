package io.lumnik.hub.connector.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.Set;

/**
 * A "plain dotted path" — {@code $.A.B.C} with no JsonPath operators ({@code [ ] * ..}), no
 * whitespace, and no empty segments. The XML readers' force-list ({@link #forceList}) can only walk such a
 * path, and the connector validator rejects anything else up front. Both sides share this one
 * predicate so the front-door rule and the runtime walk can never drift apart.
 */
public final class DottedPath {

    private DottedPath() {}

    /** True when {@code path} is {@code $.}-prefixed with no operators, whitespace, or empty segments. */
    public static boolean isPlain(String path) {
        if (path == null || !path.startsWith("$.")) return false;
        String p = path.substring(2);
        return !p.isBlank() && !p.startsWith(".") && !p.endsWith(".")
            && p.chars().noneMatch(Character::isWhitespace)
            && !p.contains("[") && !p.contains("*") && !p.contains("..");
    }

    /** The segments after the {@code $.} prefix, split on {@code .}. Requires an {@link #isPlain}
     *  path in full (not merely the {@code $.} prefix) — operators, whitespace, or empty segments are
     *  a call-site bug and fail fast rather than yielding a surprising segment array. */
    public static String[] segments(String path) {
        if (!isPlain(path)) {
            throw new IllegalArgumentException("segments() requires a plain dotted path ($.A.B), got: " + path);
        }
        return path.substring(2).split("\\.");
    }

    /** Coerce the node at a plain dotted {@code response_path} (after {@code $.}) to an array. No-op
     *  when the path uses JsonPath operators or is absent in the tree.
     *  <p>Only the TERMINAL segment is coerced: the walk descends through {@link ObjectNode}
     *  intermediates only, so if an intermediate path segment is itself a repeated (array) element
     *  the walk returns early and the force-list is a no-op for that branch (v1 limitation). */
    public static void forceList(ObjectNode root, String responsePath) {
        // Same predicate the connector validator enforces up front (validator==runtime): only a
        // plain dotted path can be walked here — anything else is a deliberate no-op.
        if (!DottedPath.isPlain(responsePath)) return;
        String[] segs = DottedPath.segments(responsePath);
        ObjectNode parent = root;
        for (int i = 0; i < segs.length - 1; i++) {
            JsonNode child = parent.get(segs[i]);
            if (!(child instanceof ObjectNode on)) return; // path absent → no items to coerce
            parent = on;
        }
        String leaf = segs[segs.length - 1];
        JsonNode leafNode = parent.get(leaf);
        // Only a row is coerced: an object. A scalar is no row, and a list of scalars would reach code that reads rows
        // as maps (review of #1758).
        if (leafNode != null && leafNode.isObject()) {
            ArrayNode arr = parent.arrayNode();
            arr.add(leafNode);
            parent.set(leaf, arr);
        }
    }

    /**
     * XML has no empty list: a source with no row writes the element that holds them, and none in it. The node at a plain
     * dotted {@code response_path} is then an empty list (#2887): its parent is there, and holds nothing but fields the
     * manifest names, such as a last-page flag. A parent that holds anything else is left as it is: the rows may be there
     * under another name, or an error, so the read says that the path reads nothing.
     *
     * @param named the paths the manifest names beside {@code responsePath}
     */
    public static JsonNode emptyList(JsonNode root, String responsePath, Collection<String> named) {
        if (!isPlain(responsePath)) return root;
        String[] segs = segments(responsePath);
        String holderPath = responsePath.substring(0, responsePath.lastIndexOf('.'));
        ObjectNode above = null;
        JsonNode holder = root;
        for (int i = 0; i < segs.length - 1; i++) {
            if (!(holder instanceof ObjectNode parent) || !parent.has(segs[i])) return root;
            above = parent;
            holder = parent.get(segs[i]);
        }
        String leaf = segs[segs.length - 1];
        if (holder.hasNonNull(leaf) || !holdsNothing(holder, holderPath, named)) return root;
        ObjectNode emptied = holder instanceof ObjectNode same ? same : JsonNodeFactory.instance.objectNode();
        emptied.putArray(leaf);
        if (above == null) return emptied;
        above.set(segs[segs.length - 2], emptied);
        return root;
    }

    private static boolean holdsNothing(JsonNode holder, String at, Collection<String> named) {
        if (!(holder instanceof ObjectNode object)) return blank(holder);
        return object.properties().stream().allMatch(field -> blank(field.getValue())
            || NIL.contains(field.getKey()) || named.contains(at + "." + field.getKey()));
    }

    private static boolean blank(JsonNode value) {
        return value.isNull() || value.isTextual() && value.asText().isBlank();
    }

    /** {@code xsi:nil}, as each reader spells it: it says that the element is empty. */
    private static final Set<String> NIL = Set.of("nil", "@nil");
}
