package io.lumnik.hub.period;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.manifest.ManifestKeys;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * What closing a period asks (#2302): its name, its tiers in priority order — each named and defined by one Process —
 * its default tier, and the close it corrects, if any. Read strictly: a key it does not know, a name outside the rule,
 * two tiers of one name or one Process, a default named as a tier are refused, the refusal naming the field.
 */
public record PeriodRequest(String name, List<TierRequest> tiers, String defaultTier, String replaces) {

    private static final Set<String> KEYS = Set.of("name", "tiers", "default", "replaces");
    private static final Set<String> TIER_KEYS = Set.of("name", "process");

    /** One tier asked: its name, and the Process whose condition defines it. */
    public record TierRequest(String name, String process) {}

    public PeriodRequest {
        tiers = List.copyOf(tiers);
    }

    /** The request in {@code body}; an {@link IllegalArgumentException} whose message starts with the field. */
    public static PeriodRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("body: an object is expected");
        unknownKeys(body, KEYS, "");
        String name = name(body, "name");
        JsonNode list = body.path("tiers");
        if (!list.isArray() || list.isEmpty())
            throw new IllegalArgumentException("tiers: a list of at least one {name, process} is expected");
        List<TierRequest> tiers = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Set<String> processes = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            JsonNode t = list.get(i);
            String at = "tiers[" + i + "]";
            if (!t.isObject()) throw new IllegalArgumentException(at + ": {name, process} is expected");
            unknownKeys(t, TIER_KEYS, at + ".");
            String tier = name(t, "name", at + ".name");
            String process = text(t, "process", at + ".process");
            if (!names.add(tier)) throw new IllegalArgumentException(at + ".name: tier " + tier + " is named twice");
            if (!processes.add(process))
                throw new IllegalArgumentException(at + ".process: process " + process + " defines two tiers");
            tiers.add(new TierRequest(tier, process));
        }
        String defaultTier = name(body, "default");
        if (names.contains(defaultTier))
            throw new IllegalArgumentException("default: " + defaultTier + " is also a tier; the default is the tier of none");
        String replaces = body.hasNonNull("replaces") ? name(body, "replaces") : null;
        return new PeriodRequest(name, tiers, defaultTier, replaces);
    }

    private static void unknownKeys(JsonNode node, Set<String> known, String prefix) {
        for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!known.contains(key)) throw new IllegalArgumentException(prefix + key + ": not a key of a period");
        }
    }

    private static String name(JsonNode node, String key) {
        return name(node, key, key);
    }

    /** A name under the close's rule, never trimmed into one. */
    private static String name(JsonNode node, String key, String field) {
        String value = text(node, key, field);
        if (!CloseSnapshot.NAME.matcher(value).matches())
            throw new IllegalArgumentException(field + ": lower-case letters, digits, - and _ (at most 63)");
        return value;
    }

    /** A present, non-blank string, as written: the manifests' strict reading. */
    private static String text(JsonNode node, String key, String field) {
        return ManifestKeys.strictRequiredText(node, key, field);
    }
}
