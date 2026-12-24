package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.lumnik.hub.lux.VitalManifest.Direction;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.manifest.ManifestSurface;
import io.lumnik.hub.metric.MetricManifestParser;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * Parses a kind:Vital YAML manifest into a {@link VitalManifest}. Structural only: the metric and its fitness are the
 * apply door's. A refusal names the field's path, never the refused value.
 */
public final class VitalManifestParser {

    /** Stateless: the one instance every door shares. */
    public static final VitalManifestParser INSTANCE = new VitalManifestParser();

    static final String API_VERSION = "apps.lumnik.io/v1";
    static final int MAX_OWNER = 80;
    /** The digits a threshold may have on each side of the decimal point. */
    static final int MAX_DIGITS = 64;

    private static final String SPEC = "spec";
    private static final Set<String> THRESHOLD_KEYS = Set.of("watch", "critical");

    /**
     * The hub's YAML reading, its floats as written: a threshold is the integrator's decimal, digit for digit and scale
     * for scale (0.0005, 0.10, 12345678901234567.25), never one read through a double and judged rounded.
     */
    private static final YAMLMapper DECIMALS = HubYaml.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .build();

    private static final ManifestSurface SURFACE = ManifestSurface.builder()
        .group("", "root", Set.of("apiVersion", "kind", "metadata", SPEC))
        .group("metadata", "metadata", Set.of("name"))
        .group(SPEC, SPEC, Set.of("metric", "measure", "owner", "unit", "above", "below"))
        .group("spec.above", "spec.above", THRESHOLD_KEYS)
        .group("spec.below", "spec.below", THRESHOLD_KEYS)
        .build();

    private VitalManifestParser() {}

    /** Every key the manifest carries that this parser does not honor, as dotted paths. */
    public List<String> unknownKeys(JsonNode root) {
        return SURFACE.unknownKeys(root);
    }

    /** The honored surface, derived from the inventory above so a refusal cannot contradict what is accepted. */
    public static String honoredSurface() {
        return SURFACE.honoredSurface();
    }

    /**
     * Read once, so a door can reuse the node for {@link #parse(JsonNode)} and {@link #unknownKeys(JsonNode)}. Every
     * number is read as the decimal it is written as ({@link #DECIMALS}).
     */
    public JsonNode readTree(String body) {
        return ManifestSurface.readTree(DECIMALS, body, "Vital");
    }

    public VitalManifest parse(String yaml) {
        return parse(readTree(yaml));
    }

    public VitalManifest parse(JsonNode root) {
        if (!"Vital".equals(ManifestKeys.text(root, "kind")))
            throw new IllegalArgumentException("kind must be 'Vital'");
        if (!API_VERSION.equals(ManifestKeys.text(root, "apiVersion")))
            throw new IllegalArgumentException("apiVersion must be '" + API_VERSION + "'");
        JsonNode spec = root.path(SPEC);
        if (!spec.isObject()) throw new IllegalArgumentException("spec is required");
        String name = VitalName.check(text(root.path("metadata"), "name", "metadata.name"), "metadata.name");
        String metric = MetricManifestParser.metricName(text(spec, "metric", "spec.metric"), "spec.metric");
        String measure = MetricManifestParser.identifier(text(spec, "measure", "spec.measure"), "spec.measure");
        String owner = owner(spec);
        // #2476: what the thresholds are written in; a unit's shape is a measure's, its meaning the apply door's to judge
        String unit = ManifestKeys.strictText(spec, "unit", "spec.unit");
        if (unit != null) MetricManifestParser.requireUnit(unit, SPEC);   // its meaning is VitalFit's (#2489)

        boolean above = spec.has("above");
        boolean below = spec.has("below");
        if (above && below)
            throw new IllegalArgumentException("spec.above: spec declares both above and below: exactly one");
        if (!above && !below) throw new IllegalArgumentException("spec declares neither above nor below: exactly one");
        Direction direction = above ? Direction.ABOVE : Direction.BELOW;
        String path = above ? "spec.above" : "spec.below";
        JsonNode rule = spec.path(above ? "above" : "below");
        if (!rule.isObject()) throw new IllegalArgumentException(path + " must be a mapping { watch, critical }");
        BigDecimal watch = threshold(rule, "watch", path + ".watch");
        BigDecimal critical = threshold(rule, "critical", path + ".critical");
        int order = critical.compareTo(watch);
        if (above ? order <= 0 : order >= 0)
            throw new IllegalArgumentException(path + ": critical must be past watch");
        return new VitalManifest(name, metric, measure, direction, watch, critical, owner, unit);
    }

    private static String owner(JsonNode spec) {
        String owner = ManifestKeys.strictText(spec, "owner", "spec.owner");
        if (owner == null) return null;
        MetricManifestParser.identifier(owner, "spec.owner");
        if (owner.length() > MAX_OWNER)
            throw new IllegalArgumentException("spec.owner is longer than " + MAX_OWNER + " characters");
        return owner;
    }

    /** A present text scalar, as written. */
    private static String text(JsonNode node, String field, String path) {
        String value = ManifestKeys.strictText(node, field, path);
        if (value == null) throw new IllegalArgumentException(path + " is required");
        return value;
    }

    /**
     * A finite YAML number, unquoted, with at most {@link #MAX_DIGITS} digits on each side of the decimal point: kept
     * exact, a threshold is never an exponent to expand for whatever renders or computes with it (#1090).
     */
    private static BigDecimal threshold(JsonNode rule, String key, String path) {
        JsonNode v = rule.path(key);
        if (v.isMissingNode() || v.isNull()) throw new IllegalArgumentException(path + " is required");
        // every float is read as a decimal (DECIMALS); a double handed in a tree may still be infinite
        if (!v.isNumber() || !v.isBigDecimal() && v.isFloatingPointNumber() && !Double.isFinite(v.doubleValue()))
            throw new IllegalArgumentException(path + " must be a finite number, unquoted");
        BigDecimal number = v.decimalValue();
        if (Math.abs((long) number.scale()) > MAX_DIGITS || (long) number.precision() - number.scale() > MAX_DIGITS)
            throw new IllegalArgumentException(path + " is out of range: at most " + MAX_DIGITS
                + " digits on each side of the decimal point");
        return number;
    }
}
