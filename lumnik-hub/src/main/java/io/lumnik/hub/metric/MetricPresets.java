package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.text.Text;

import java.util.Set;

/**
 * The domain words of {@code spec.across}, expanded into the explicit form before anything validates them (#2161).
 * A plain switch, no registry: one preset is not a family (the Kalashnikov rule). A shipped preset's expansion
 * never changes, {@code MetricPresetsTest} pins it: a recompile from the stored YAML runs under the same definition
 * version. A different convention is a new preset name.
 */
public final class MetricPresets {

    private MetricPresets() {}

    private static final Set<String> ABC_KEYS = Set.of("preset", "of", "bounds", "labels");

    /**
     * The entry's {@code preset} expanded to {@code { pareto, bounds, labels }}; what the entry gives for
     * {@code bounds} or {@code labels} is kept, never overwritten. {@code path} is the entry's manifest path.
     */
    static JsonNode expand(JsonNode entry, String path) {
        JsonNode name = entry.path("preset");
        if (!name.isTextual()) throw new IllegalArgumentException(path + ".preset must be a string");
        String preset = MetricManifestParser.identifier(name.asText(), path + ".preset");
        return switch (preset) {
            case "abc" -> abc(entry, path);
            default -> throw new IllegalArgumentException(
                path + ".preset: '" + Text.clip(preset, 40) + "' is not a preset (abc)");
        };
    }

    private static ObjectNode abc(JsonNode entry, String path) {
        for (var it = entry.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ABC_KEYS.contains(key))
                throw new IllegalArgumentException(path + "." + Text.clip(key, 40)
                    + " is not an input of preset abc (preset, of, bounds, labels)");
        }
        JsonNode of = entry.path("of");
        if (of.isMissingNode() || of.isNull()) throw new IllegalArgumentException(path + ".of is required");
        if (!of.isTextual()) throw new IllegalArgumentException(path + ".of must be a string");
        MetricManifestParser.measureRef(of.asText(), path + ".of");
        JsonNodeFactory f = JsonNodeFactory.instance;
        ObjectNode out = f.objectNode();
        out.set("pareto", of);
        out.set("bounds", entry.has("bounds") ? entry.get("bounds") : f.arrayNode().add(80).add(95));
        out.set("labels", entry.has("labels") ? entry.get("labels") : f.arrayNode().add("A").add("B").add("C"));
        return out;
    }
}
