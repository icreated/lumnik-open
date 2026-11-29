package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.text.Text;
import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.manifest.ManifestSurface;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Parses a kind:Process YAML manifest — structural refusals only; the condition honesty
 * (columns/domains) is ProcessConditionResolver's job at apply time. The emit type must stay
 * inside the decision.* taxonomy so the governed event namespace cannot be polluted.
 */
public class ProcessManifestParser {

    private static final String TRIGGER = "data.row.changed";
    /** A materialised metric published a new result (#2212). */
    private static final String METRIC_TRIGGER = "metric.published";

    // The closed inventory (C3). Kept beside parse() on purpose: a field added there without a key
    // added here is the drift that would make this check cry wolf, and the tests pin both halves.
    // apiVersion is DECLARED though parse() ignores it: every shipped manifest carries the
    // apps.lumnik.io/v1 envelope (docs/demo/wow-customer/*.yaml among them), so refusing it
    // would cry wolf on the WOW demo itself — the very failure mode the C3 verdict named.
    private static final String METADATA = "metadata";

    private static final Set<String> ROOT_KEYS = Set.of("apiVersion", "kind", METADATA, "spec");
    private static final Set<String> METADATA_KEYS = Set.of("name");
    private static final Set<String> SPEC_KEYS = Set.of("scope", "on", "when", "emit");
    private static final Set<String> ON_KEYS = Set.of("event", "table", "metric");
    private static final Set<String> EMIT_KEYS = Set.of("type", "message", "fields", "key");

    private static final ManifestSurface SURFACE = ManifestSurface.builder()
        .group("", "root", ROOT_KEYS)
        .group(METADATA, "metadata", METADATA_KEYS)
        .group("spec", "spec", SPEC_KEYS)
        .group("spec.on", "spec.on", ON_KEYS)
        .group("spec.emit", "spec.emit", EMIT_KEYS)
        .build();

    /**
     * Every key the manifest declares that this parser does not honor, as dotted paths in document
     * order — empty when the manifest is clean, and empty when it does not parse at all (that is
     * {@link #parse}'s error to raise, not this check's). Reporting only; the apply door refuses.
     */
    public List<String> unknownKeys(String yaml) {
        return SURFACE.unknownKeys(yaml);
    }

    public List<String> unknownKeys(JsonNode root) {
        return SURFACE.unknownKeys(root);
    }

    /**
     * The honored surface, for a refusal that teaches — <b>derived</b> from the inventory above, so
     * the message can never contradict what is actually accepted. Hand-typed, it drifts on the first
     * edit, and the first casualty is {@code apiVersion}: accepted, unused, and easy to leave out of
     * a sentence.
     */
    public static String honoredSurface() {
        return SURFACE.honoredSurface();
    }

    /**
     * Parses once, catching broadly (SnakeYAML/Jackson raise a mix of checked and unchecked
     * failures for a null or malformed body — the existing message must fire for both; an empty
     * or blank-only body does not throw here at all, {@link #parse(JsonNode)} refuses it with its
     * ordinary "kind must be 'Process'" check instead). Package-visible so the door can call it
     * once and reuse the node for both parse() and unknownKeys().
     */
    JsonNode readTree(String yaml) {
        return SURFACE.readTree(yaml, "Process");
    }

    public ProcessManifest parse(String yaml) {
        return parse(readTree(yaml));
    }

    public ProcessManifest parse(JsonNode root) {
        if (!"Process".equals(ManifestKeys.text(root, "kind")))
            throw new IllegalArgumentException("kind must be 'Process'");
        JsonNode meta = root.path(METADATA);
        JsonNode spec = root.path("spec");

        // Split from the formerly-fused "metadata.name is required and must be a simple
        // identifier..." sentence — a blank name and a malformed one are different rules and now
        // get different messages (#579's message-drift table).
        String name = ManifestKeys.requiredText(meta, "name", "metadata.name");
        if (!name.matches("[a-z0-9-]+"))
            throw new IllegalArgumentException(
                "metadata.name must be a simple identifier (a-z, 0-9, -): " + name);

        String scope = ManifestKeys.scopeTag(ManifestKeys.requiredText(spec, "scope", "spec.scope"));
        JsonNode on = spec.path("on");
        String onEvent = ManifestKeys.text(on, "event");
        String onTable = ManifestKeys.text(on, "table");
        String onMetric = ManifestKeys.text(on, "metric");
        // the when (the event) stays apart from the what: a table for a row event, a metric for a publication
        switch (onEvent) {
            case TRIGGER -> {
                if (onMetric != null)
                    throw new IllegalArgumentException("spec.on.metric is for " + METRIC_TRIGGER + "; with " + TRIGGER
                        + " the Process names spec.on.table");
                if (Text.blank(onTable))
                    throw new IllegalArgumentException("spec.on.table is required (the raw table whose rows trigger)");
            }
            case METRIC_TRIGGER -> {
                if (Text.blank(onMetric))
                    throw new IllegalArgumentException("spec.on.metric is required with " + METRIC_TRIGGER
                        + " (the materialised metric whose publications trigger)");
                if (onTable != null)
                    throw new IllegalArgumentException("spec.on.table is for " + TRIGGER + "; with " + METRIC_TRIGGER
                        + " the Process names spec.on.metric");
            }
            case null, default -> throw new IllegalArgumentException(
                "spec.on.event must be '" + TRIGGER + "' or '" + METRIC_TRIGGER + "', got: " + onEvent);
        }
        List<String> when = new ArrayList<>();
        for (JsonNode w : spec.path("when")) when.add(w.asText());
        if (when.isEmpty())
            throw new IllegalArgumentException("spec.when must declare at least one condition");
        JsonNode emit = spec.path("emit");
        String emitType = ManifestKeys.text(emit, "type");
        if (emitType == null || !emitType.startsWith("decision."))
            throw new IllegalArgumentException(
                "spec.emit.type is required and must start with 'decision.' — the governed taxonomy");
        String emitMessage = ManifestKeys.requiredText(emit, "message", "spec.emit.message");
        String emitKey = emitKey(emit.path("key"));
        if (onMetric != null && emitKey != null)
            throw new IllegalArgumentException(
                "spec.emit.key is refused with spec.on.metric: the decision's subject is the metric's group");
        return new ProcessManifest(name, scope, onEvent, onTable, when, emitType, emitMessage,
            ManifestKeys.columnNames(emit.path("fields"), "spec.emit.fields"), emitKey, onMetric);
    }

    /** The decision's key column: absent or null is the row hash; anything else must be a column name. */
    private static String emitKey(JsonNode key) {
        if (key.isMissingNode() || key.isNull()) return null;
        if (!key.isTextual() || Text.blank(key.asText()))
            throw new IllegalArgumentException("spec.emit.key must be a column name");
        return key.asText();
    }
}
