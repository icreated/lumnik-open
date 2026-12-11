package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.TextNode;
import io.lumnik.common.text.Text;
import java.util.ArrayList;
import java.util.List;

/**
 * What a band descent states (#2327, #2301): the band it left, the band it reached — null on a descent into no band,
 * which the payload marks with its {@code membership} — and the lines of both bands, as written. A descent has no
 * {@code condition} in its evidence: its lines, which hold the thresholds, stand where a condition would, for the check
 * ({@link ExplanationCheck}). The model is given the move as one fact, in the answer's language ({@link #fact}), never
 * a line.
 */
record BandDescent(String left, String reached, List<String> lines, String fact) {

    /**
     * The descent a payload's {@code band} states, or null when it is no descent or does not state one whole. Its
     * {@link #fact} is written in {@code lang} ({@code fr}; anything else, English).
     */
    static BandDescent of(String bandJson, String lang) {
        JsonNode band = DecisionReading.tree(bandJson);
        if (band == null || !band.path("move").asText().equals("descent")) return null;
        JsonNode name = band.path("name");
        JsonNode from = band.path("from");
        if (!name.isTextual() || Text.blank(name.asText()) || !from.isTextual() || Text.blank(from.asText())) return null;
        List<String> lines = new ArrayList<>();
        if (!readLines(band.path("left"), lines) || lines.isEmpty() || !readLines(band.path("lines"), lines)) return null;
        String reached = band.path("membership").isArray() ? null : name.asText();
        return new BandDescent(from.asText(), reached, List.copyOf(lines), fact(from.asText(), reached, "fr".equals(lang)));
    }

    /**
     * The move as the hub words it, band names verbatim. A JSON null or an English "no band" for a descent into no band
     * was read, in French, as a band to name or as a band called « aucune bande » (#2327, real-model lane). The fact
     * holds no negation word: the model repeats it, and a clause naming the disputed rows may not hold one
     * ({@code ExplanationCheck#silentOnDispute}).
     */
    private static String fact(String left, String reached, boolean french) {
        if (reached == null) {
            return french ? "est descendu de " + left + " hors de toute bande" : "moved down from " + left + " out of every band";
        }
        return french ? "est descendu de " + left + " à " + reached : "moved down from " + left + " to " + reached;
    }

    /** Adds the {@code line} text of each entry of {@code entries}, once; false when it is not a list of lines. */
    private static boolean readLines(JsonNode entries, List<String> into) {
        if (!entries.isArray()) return false;
        for (JsonNode entry : entries) {
            if (!entry.path("line").isTextual()) return false;
            if (!into.contains(entry.get("line").asText())) into.add(entry.get("line").asText());
        }
        return true;
    }

    /** The lines as an evidence's {@code condition} holds them: what the check reads the thresholds from. */
    ArrayNode conditions() {
        ArrayNode conditions = JsonNodeFactory.instance.arrayNode();
        lines.forEach(conditions::add);
        return conditions;
    }

    /** What the model reads of the descent: its fact, one text. */
    TextNode forModel() {
        return TextNode.valueOf(fact);
    }
}
