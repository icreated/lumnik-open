package io.lumnik.hub.period;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.process.BandTable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * What closing a period asks (#2302): its name, its tiers in priority order — each named and defined by one Process —
 * its default tier, and the close it corrects, if any. Read strictly: a key it does not know, a name outside the rule,
 * two tiers of one name or one Process, a default named as a tier are refused, the refusal naming the field.
 * Or (#2301) one {@code process} declaring a table of bands, in place of the tiers and the default: its bands are the
 * tiers, its default the default tier — then {@code tiers} is empty and {@code defaultTier} null.
 */
public record PeriodRequest(String name, List<TierRequest> tiers, String defaultTier, String replaces, String process) {

    private static final Set<String> KEYS = Set.of("name", "tiers", "default", "replaces", "process");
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
        if (body.has("process")) {
            if (body.has("tiers") || body.has("default"))
                throw new IllegalArgumentException(
                    "process: the tiers and the default come from its bands; leave tiers and default out");
            return new PeriodRequest(name, List.of(), null, replaces(body), text(body, "process", "process"));
        }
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
        return new PeriodRequest(name, tiers, defaultTier, replaces(body), null);
    }

    private static String replaces(JsonNode body) {
        return body.hasNonNull("replaces") ? name(body, "replaces") : null;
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
            throw new IllegalArgumentException(field + ": " + BandTable.NAME_RULE);
        return value;
    }

    /** A present, non-blank string, as written: the manifests' strict reading. */
    private static String text(JsonNode node, String key, String field) {
        return ManifestKeys.strictRequiredText(node, key, field);
    }
}
