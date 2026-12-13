package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.text.Text;
import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.manifest.ManifestSurface;
import io.lumnik.hub.view.ClockOperand;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Parses a kind:Process YAML manifest — structural refusals only; the condition honesty
 * (columns/domains) is ProcessConditionResolver's job at apply time. The emit type must stay
 * inside the decision.* taxonomy so the governed event namespace cannot be polluted.
 */
public class ProcessManifestParser {

    /** A Process's name: a simple identifier (a-z, 0-9, -). An Export of decisions spells its Processes by it. */
    public static final String NAME_RX = "[a-z0-9-]+";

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
    private static final Set<String> SPEC_KEYS = Set.of("scope", "on", "when", "bands", "default", "descent", "emit",
        "roll", "hold", "held_by");
    private static final Set<String> HELD_BY_KEYS = Set.of("process", "key");
    private static final Set<String> ON_KEYS = Set.of("event", "table", "metric");
    private static final Set<String> EMIT_KEYS = Set.of("type", "message", "fields", "key", "members");
    private static final Set<String> MEMBERS_KEYS = Set.of("entity", "on", "when", "fields", "order", "limit");
    private static final Set<String> BAND_KEYS = Set.of("name", "when", "message", "fields", "from");
    // from is known on the default only to be refused by parse() in words of its own, never as an unknown key
    private static final Set<String> DEFAULT_KEYS = Set.of("name", "message", "fields", "from");

    private static final ManifestSurface SURFACE = ManifestSurface.builder()
        .group("", "root", ROOT_KEYS)
        .group(METADATA, "metadata", METADATA_KEYS)
        .group("spec", "spec", SPEC_KEYS)
        .group("spec.on", "spec.on", ON_KEYS)
        .group("spec.emit", "spec.emit", EMIT_KEYS)
        .group("spec.emit.members", "spec.emit.members", MEMBERS_KEYS)
        .group("spec.held_by", "spec.held_by", HELD_BY_KEYS)
        .group("spec.bands[]", "spec.bands[]", BAND_KEYS)
        .group("spec.default", "spec.default", DEFAULT_KEYS)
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
        if (!name.matches(NAME_RX))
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
        JsonNode emit = spec.path("emit");
        String emitType = ManifestKeys.text(emit, "type");
        BandTable bands = null;
        List<String> when = null;
        if (spec.has("bands")) {
            bands = bands(spec, emit);
        } else {
            when = lines(spec.path("when"), "spec.when");
            if (spec.has("default")) throw new IllegalArgumentException("spec.default is for spec.bands");
            if (spec.has("descent")) throw new IllegalArgumentException("spec.descent is for spec.bands");
        }
        if (emitType == null || !emitType.startsWith("decision."))
            throw new IllegalArgumentException(
                "spec.emit.type is required and must start with 'decision.' — the governed taxonomy");
        String emitMessage = bands != null ? null : ManifestKeys.requiredText(emit, "message", "spec.emit.message");
        String emitKey = emitKey(emit.path("key"));
        if (onMetric != null && emitKey != null)
            throw new IllegalArgumentException(
                "spec.emit.key is refused with spec.on.metric: the decision's subject is the metric's group");
        List<String> emitFields = bands != null ? List.of()
            : ManifestKeys.columnNames(emit.path("fields"), "spec.emit.fields");
        return new ProcessManifest(name, scope, onEvent, onTable, when, emitType, emitMessage, emitFields, emitKey,
            onMetric, Roll.parse(ManifestKeys.text(spec, "roll"), "spec.roll"), bands, hold(spec, bands, onMetric),
            members(emit.get("members"), onMetric), heldBy(spec.get("held_by"), name, onMetric));
    }

    /**
     * The parent Process holding this one's decisions (#2425), as written; null when absent. Whether the parent exists,
     * reads rows of an Entity matched by one column and holds no cycle is the apply's to answer.
     */
    private static HeldBy heldBy(JsonNode node, String name, String onMetric) {
        if (node == null || node.isNull()) return null;
        if (onMetric != null)
            throw new IllegalArgumentException(
                "spec.held_by is for a Process on rows: a metric's group is judged at each publication");
        String parent = ManifestKeys.requiredText(node, "process", "spec.held_by.process");
        if (!parent.matches(NAME_RX))
            throw new IllegalArgumentException("spec.held_by.process must be a Process's name (a-z, 0-9, -): " + parent);
        if (parent.equals(name))
            throw new IllegalArgumentException("spec.held_by.process names this Process: a Process cannot hold itself");
        return new HeldBy(parent, ManifestKeys.requiredText(node, "key", "spec.held_by.key"));
    }

    private static final String MEMBERS_ON =
        "spec.emit.members.on must pair one column of the members with one of the row: { zone: zone }";

    /**
     * The members a decision names (#2426), as written; null when absent. Whether the Entity, its columns and the lines
     * hold is the apply's to answer, against the cards; a metric's group decision cites its metric instead.
     */
    private static DecisionMembers members(JsonNode node, String onMetric) {
        if (node == null || node.isNull()) return null;
        if (onMetric != null)
            throw new IllegalArgumentException(
                "spec.emit.members is for a Process on rows: a metric's group decision cites its metric");
        String entity = ManifestKeys.requiredText(node, "entity", "spec.emit.members.entity");
        if (!entity.matches("[A-Za-z0-9_]+"))
            throw new IllegalArgumentException("spec.emit.members.entity must be an Entity's name (letters, digits, _): "
                + entity);
        JsonNode on = node.path("on");
        if (!on.isObject() || on.size() != 1) throw new IllegalArgumentException(MEMBERS_ON);
        var pair = on.fields().next();
        if (!pair.getValue().isTextual() || Text.blank(pair.getKey()) || Text.blank(pair.getValue().asText()))
            throw new IllegalArgumentException(MEMBERS_ON);
        List<String> when = node.has("when") ? lines(node.path("when"), "spec.emit.members.when") : List.of();
        List<String> fields = ManifestKeys.columnNames(node.path("fields"), "spec.emit.members.fields");
        if (fields.isEmpty())
            throw new IllegalArgumentException("spec.emit.members.fields must name at least one column of the members");
        JsonNode limit = node.get("limit");
        int max = DecisionMembers.DEFAULT_LIMIT;
        if (limit != null && !limit.isNull()) {
            if (!limit.isIntegralNumber() || limit.asLong() < 1 || limit.asLong() > DecisionMembers.MAX_LIMIT)
                throw new IllegalArgumentException("spec.emit.members.limit must be a whole number from 1 to "
                    + DecisionMembers.MAX_LIMIT);
            max = limit.asInt();
        }
        return new DecisionMembers(entity, pair.getKey(), pair.getValue().asText(), List.copyOf(when), fields,
            ManifestKeys.text(node, "order"), max);
    }

    /**
     * How long the {@code when} must hold before it decides (#2435), as written: a duration of minutes, hours or days,
     * or a column of the row holding one. Null when absent. A table of bands decides on each rise, and a metric's group
     * at each publication: neither holds one.
     */
    private static String hold(JsonNode spec, BandTable bands, String onMetric) {
        JsonNode node = spec.get("hold");
        if (node == null || node.isNull()) return null;
        if (bands != null) throw new IllegalArgumentException("spec.hold is for spec.when: a table of bands decides on each rise");
        if (onMetric != null)
            throw new IllegalArgumentException("spec.hold is for a Process on rows: a metric's group is judged at each publication");
        if (!node.isTextual() || ClockOperand.ago(node.asText()) == null)
            throw new IllegalArgumentException("spec.hold must be a duration: 30m, 2h, 1d or {column}m — minutes, hours or days");
        return node.asText();
    }

    /** A list of condition lines, as written; empty is refused under {@code path}. */
    private static List<String> lines(JsonNode node, String path) {
        List<String> lines = new ArrayList<>();
        for (JsonNode w : node) lines.add(w.asText());
        if (lines.isEmpty())
            throw new IllegalArgumentException(path + " must declare at least one condition");
        return lines;
    }

    /**
     * The table of bands a Process declares in place of a {@code when} (#2301), on rows or on a metric: its bands,
     * highest first, its default and its descent. The emit keeps its type and key (a metric's refuses a key: the group
     * is the key); each band carries its own message and fields.
     */
    private static BandTable bands(JsonNode spec, JsonNode emit) {
        if (spec.has("when"))
            throw new IllegalArgumentException(
                "spec.when and spec.bands are exclusive: a table declares its lines in each band");
        if (emit.has("message"))
            throw new IllegalArgumentException(
                "spec.emit.message is for spec.when: with spec.bands each band carries its message");
        if (emit.has("fields"))
            throw new IllegalArgumentException(
                "spec.emit.fields is for spec.when: with spec.bands each band carries its fields");
        JsonNode declaredBands = spec.path("bands");
        if (!declaredBands.isArray() || declaredBands.isEmpty())
            throw new IllegalArgumentException("spec.bands must list at least one band");
        // every name first: a band's from may name a band declared after it, or the default
        List<String> names = new ArrayList<>();
        for (int i = 0; i < declaredBands.size(); i++) {
            String at = "spec.bands[" + i + "].name";
            String name = bandName(declaredBands.get(i), at);
            if (names.contains(name)) throw new IllegalArgumentException(at + ": band " + name + " is named twice");
            names.add(name);
        }
        JsonNode none = spec.path("default");
        if (none.isMissingNode() || none.isNull())
            throw new IllegalArgumentException(
                "spec.default is required with spec.bands: it names the subjects in no band");
        String noneName = bandName(none, "spec.default.name");
        if (names.contains(noneName))
            throw new IllegalArgumentException(
                "spec.default.name: " + noneName + " is also a band; the default is the band of none");
        if (none.has("from"))
            throw new IllegalArgumentException(
                "spec.default.from is refused: a descent into no band decides as spec.descent says");
        BandTable.Descent descent = BandTable.Descent.parse(ManifestKeys.text(spec, "descent"), "spec.descent");
        List<BandTable.Band> bands = new ArrayList<>();
        for (int i = 0; i < declaredBands.size(); i++) {
            JsonNode band = declaredBands.get(i);
            String at = "spec.bands[" + i + "].";
            JsonNode from = band.path("from");
            bands.add(new BandTable.Band(names.get(i), lines(band.path("when"), at + "when"),
                ManifestKeys.requiredText(band, "message", at + "message"),
                ManifestKeys.columnNames(band.path("fields"), at + "fields"),
                from.isMissingNode() ? null : from(from, i, at + "from", names, noneName, descent)));
        }
        String noneMessage = ManifestKeys.text(none, "message");
        if (Text.blank(noneMessage)) noneMessage = null;   // optional: a blank message is no message
        if (descent == BandTable.Descent.DECIDE && noneMessage == null)
            throw new IllegalArgumentException(
                "spec.default.message is required with descent: decide — a descent into no band needs words");
        return new BandTable(bands, new BandTable.Band(noneName, List.of(), noneMessage,
            ManifestKeys.columnNames(none.path("fields"), "spec.default.fields")), descent);
    }

    /**
     * The bands a move into band {@code rank} decides from (#2401): a list of the table's band names ({@code names},
     * highest first) or the default's, each by the tier rule, once, never the band itself. Under
     * {@code descent: silent} it names a band below or the default: from bands above only, every move into it would
     * be a silent descent. A refusal begins with the band's name.
     */
    private static List<String> from(JsonNode node, int rank, String path, List<String> names, String noneName,
                                     BandTable.Descent descent) {
        String band = names.get(rank);
        String at = "band " + band + ": " + path;
        if (!node.isArray()) throw new IllegalArgumentException(at + " must be a list of band names");
        if (node.isEmpty()) throw new IllegalArgumentException(at + " must list at least one band");
        List<String> from = new ArrayList<>();
        for (int j = 0; j < node.size(); j++) {
            String name = name(node.get(j), at + "[" + j + "]");
            if (name.equals(band))
                throw new IllegalArgumentException(at + " names the band itself: a row in it does not move into it");
            if (!names.contains(name) && !name.equals(noneName))
                throw new IllegalArgumentException(
                    at + " names " + name + ": neither a band of the table nor the default");
            if (from.contains(name)) throw new IllegalArgumentException(at + " names " + name + " twice");
            from.add(name);
        }
        boolean onlyAbove = from.stream().allMatch(f -> names.contains(f) && names.indexOf(f) < rank);
        if (descent == BandTable.Descent.SILENT && onlyAbove)
            throw new IllegalArgumentException(at + " names only bands above it: a move from them is a descent, and a "
                + "descent decides only under descent: decide");
        return List.copyOf(from);
    }

    /** A band's name, or the default's: the period close's tier rule, never trimmed into one. */
    private static String bandName(JsonNode node, String path) {
        return name(node.path("name"), path);
    }

    /** A band name as written at {@code path} — a band's, the default's, an entry of a from — by the tier rule. */
    private static String name(JsonNode name, String path) {
        if (!name.isTextual() || !BandTable.NAME.matcher(name.asText()).matches())
            throw new IllegalArgumentException(path + ": " + BandTable.NAME_RULE);
        return name.asText();
    }

    /** The decision's key column: absent or null is the row hash; anything else must be a column name. */
    private static String emitKey(JsonNode key) {
        if (key.isMissingNode() || key.isNull()) return null;
        if (!key.isTextual() || Text.blank(key.asText()))
            throw new IllegalArgumentException("spec.emit.key must be a column name");
        return key.asText();
    }
}
