package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.text.Text;
import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.manifest.ManifestSurface;
import io.lumnik.hub.metric.AcrossMeasure.Axis;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;
import io.lumnik.hub.metric.Measure.Aggregate;
import io.lumnik.hub.metric.Measure.CountColumn;
import io.lumnik.hub.metric.Measure.CountDistinct;
import io.lumnik.hub.metric.Measure.CountRows;
import io.lumnik.hub.metric.Measure.Filtered;
import io.lumnik.hub.metric.Measure.Formula;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Parses a kind:Metric YAML manifest into a {@link MetricManifest}. Structural only: the entity's columns, the
 * types and the units' agreement are the apply door's to check. Identifiers (name, scope, entity, measure names,
 * column names) are refused when blank or padded, never stripped; free text (title, description, unit, a
 * {@code where} entry, an expression) is stripped.
 */
public class MetricManifestParser {

    /** Stateless: the one instance every door and the lifecycle share. */
    public static final MetricManifestParser INSTANCE = new MetricManifestParser();

    static final String API_VERSION = "apps.lumnik.io/v1";
    static final int MAX_MEASURES = 16;
    static final int MAX_BY_COLUMNS = 3;
    static final int MAX_UNIT = 16;
    static final int MAX_ACROSS = 4;
    /** {@code spec.over_time} entries per metric. */
    static final int MAX_OVER_TIME = 4;
    /** The most complete periods an {@code over_time} entry reads: two years of weeks. */
    static final int MAX_HORIZON = 104;
    /** {@code spec.periods} entries per metric. */
    static final int MAX_PERIODS = 4;
    /** Formulas in one {@code spec.periods} entry. */
    static final int MAX_PERIOD_FORMULAS = 16;
    static final int MAX_BOUNDS = 9;
    static final int MAX_BOUND_DECIMALS = 4;
    static final int MAX_LABEL = 16;

    private static final String METADATA = "metadata";
    private static final String SPEC = "spec";
    private static final String SPEC_BY = "spec.by";
    private static final String SPEC_MEASURES = "spec.measures";

    private static final Set<String> ROOT_KEYS = Set.of("apiVersion", "kind", METADATA, SPEC);
    private static final Set<String> METADATA_KEYS = Set.of("name");
    private static final Set<String> SPEC_KEYS =
        Set.of("scope", "title", "description", "source", "where", "by", "measures", "materialize", "across",
            "over_time", "periods", "durations");
    private static final Set<String> ACROSS_PRIMARY = Set.of("share", "rank", "pareto", "quantile", "preset");
    private static final Set<String> SOURCE_KEYS = Set.of("entity");

    private static final Pattern METRIC_NAME = Pattern.compile("[a-z][a-z0-9_]{0,39}");
    private static final Pattern MEASURE_NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9_]{1," + MAX_LABEL + "}");
    private static final Set<String> GRAINS = Set.of("day", "week", "month", "year");
    private static final Set<String> FUNCTIONS =
        Set.of("count", "count_distinct", "sum", "avg", "min", "max", "formula");

    private static final ManifestSurface SURFACE = ManifestSurface.builder()
        .group("", "root", ROOT_KEYS)
        .group(METADATA, "metadata", METADATA_KEYS)
        .group(SPEC, "spec", SPEC_KEYS)
        .group("spec.source", "spec.source", SOURCE_KEYS)
        .build();

    /** Every key the manifest carries that this parser does not honor, as dotted paths; empty when it does not parse. */
    public List<String> unknownKeys(String yaml) {
        return SURFACE.unknownKeys(yaml);
    }

    public List<String> unknownKeys(JsonNode root) {
        return SURFACE.unknownKeys(root);
    }

    /** The honored surface, derived from the inventory above so a refusal cannot contradict what is accepted. */
    public static String honoredSurface() {
        return SURFACE.honoredSurface();
    }

    /** Package-visible so a door can read once and reuse the node for {@link #parse(JsonNode)} and {@link #unknownKeys(JsonNode)}. */
    JsonNode readTree(String yaml) {
        return SURFACE.readTree(yaml, "Metric");
    }

    public MetricManifest parse(String yaml) {
        return parse(readTree(yaml));
    }

    public MetricManifest parse(JsonNode root) {
        if (!"Metric".equals(ManifestKeys.text(root, "kind")))
            throw new IllegalArgumentException("kind must be 'Metric'");
        if (!API_VERSION.equals(ManifestKeys.text(root, "apiVersion")))
            throw new IllegalArgumentException("apiVersion must be '" + API_VERSION + "'");
        JsonNode spec = root.path(SPEC);
        String name = metricName(identifierValue(root.path(METADATA).path("name"), "metadata.name"));
        String scope = ManifestKeys.scopeTag(identifierValue(spec.path("scope"), "spec.scope"));
        String title = title(free(spec, "title", "spec.title"));
        String description = free(spec, "description", "spec.description");
        String entity = identifierValue(spec.path("source").path("entity"), "spec.source.entity");

        By by = parseBy(spec.path("by"));
        return new MetricManifest(name, scope, title, description, entity, parseWhere(spec.path("where")),
            by.columns(), by.grain(), parseMeasures(spec.path("measures")), materialize(spec.path("materialize")),
            parseAcross(spec.path("across")), parseOverTime(spec.path("over_time")),
            parsePeriods(spec.path("periods")), parseDurations(spec.path("durations")));
    }

    /**
     * {@code spec.materialize} (#2156): a YAML boolean, false when absent.
     */
    private static boolean materialize(JsonNode v) {
        if (v.isMissingNode()) return false;
        if (!v.isBoolean()) throw new IllegalArgumentException("spec.materialize must be true or false");
        return v.booleanValue();
    }

    // ── spec.across ──────────────────────────────────────────────────────────────────────────────

    private static final String SPEC_ACROSS = "spec.across";

    /**
     * {@code spec.across} (#2161): an optional {@code within} list and up to {@link #MAX_ACROSS} named entries. A
     * preset is expanded first, then read as the explicit form. Structural only: the measures and keys are checked
     * by the validator.
     */
    private static Across parseAcross(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return Across.NONE;
        if (!node.isObject()) throw new IllegalArgumentException(SPEC_ACROSS + " must be a mapping of name to entry");
        List<String> within = List.of();
        LinkedHashMap<String, AcrossMeasure> entries = new LinkedHashMap<>();
        for (var it = node.fields(); it.hasNext(); ) {
            var field = it.next();
            if (field.getKey().equals("within")) {
                within = parseWithin(field.getValue());
                continue;
            }
            String name = acrossName(field.getKey());
            entries.put(name, parseAcrossEntry(field.getValue(), SPEC_ACROSS + "." + name));
        }
        if (entries.isEmpty()) throw new IllegalArgumentException(SPEC_ACROSS + " declares no entry");
        return new Across(within, entries);
    }

    private static List<String> parseWithin(JsonNode node) {
        String path = SPEC_ACROSS + ".within";
        if (!node.isArray()) throw new IllegalArgumentException(path + " must be a list of keys of the metric");
        if (node.isEmpty()) throw new IllegalArgumentException(path + " must not be empty: omit it for one population");
        List<String> within = new ArrayList<>();
        for (JsonNode k : node) within.add(columnValue(k, path + "[" + within.size() + "]"));
        return List.copyOf(within);
    }

    private static AcrossMeasure parseAcrossEntry(JsonNode entry, String path) {
        if (!entry.isObject())
            throw new IllegalArgumentException(path + " must be a mapping, e.g. { share: <measure> }");
        List<String> primary = new ArrayList<>();
        entry.fieldNames().forEachRemaining(k -> {
            if (ACROSS_PRIMARY.contains(k)) primary.add(k);
        });
        if (primary.isEmpty())
            throw new IllegalArgumentException(path
                + " declares none of share, rank, pareto, quantile or preset: exactly one");
        if (primary.size() > 1) throw new IllegalArgumentException(path + " declares both " + primary.get(0)
            + " and " + primary.get(1) + ": exactly one of share, rank, pareto, quantile, preset");
        String declared = primary.get(0);
        boolean preset = declared.equals("preset");
        JsonNode explicit = preset ? MetricPresets.expand(entry, path) : entry;
        String kind = preset ? "pareto" : declared;
        Axis axis = Axis.byKey(kind);
        List<String> keys = axis != null ? List.of(kind, "bounds", "labels") : List.of(kind);
        for (var it = explicit.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!keys.contains(key)) throw new IllegalArgumentException(path + "." + Text.clip(key, 40)
                + " is not a key of " + kind + " (" + String.join(", ", keys) + ")");
        }
        String of = measureRef(textValue(explicit.path(kind), path + "." + kind), path + "." + kind);
        return switch (kind) {
            case "share" -> new Share(of);
            case "rank" -> new Rank(of);
            case "pareto", "quantile" -> {
                List<BigDecimal> bounds = parseBounds(explicit.path("bounds"), path + ".bounds");
                yield new Cut(of, axis, bounds, parseLabels(explicit.path("labels"), bounds.size(), path + ".labels"),
                    preset ? entry.path("preset").asText() : null);
            }
            default -> throw new IllegalStateException(kind);
        };
    }

    private static List<BigDecimal> parseBounds(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) throw new IllegalArgumentException(path + " is required");
        if (!node.isArray()) throw new IllegalArgumentException(path + " must be a list of numbers");
        List<BigDecimal> bounds = new ArrayList<>();
        for (JsonNode b : node) {
            String at = path + "[" + bounds.size() + "]";
            if (!b.isNumber() || (b.isFloatingPointNumber() && !Double.isFinite(b.doubleValue())))
                throw new IllegalArgumentException(at + " must be a number (percentage points, unquoted)");
            bounds.add(b.decimalValue());
        }
        return bounds(bounds, path);
    }

    private static List<String> parseLabels(JsonNode node, int boundsCount, String path) {
        if (node.isMissingNode() || node.isNull()) throw new IllegalArgumentException(path + " is required");
        if (!node.isArray()) throw new IllegalArgumentException(path + " must be a list of labels");
        List<String> labels = new ArrayList<>();
        for (JsonNode l : node) labels.add(identifierValue(l, path + "[" + labels.size() + "]"));
        return labels(labels, boundsCount, path);
    }

    /**
     * 1 to {@link #MAX_BOUNDS} bounds, strictly increasing, each in ]0, 100[ with at most {@link #MAX_BOUND_DECIMALS}
     * decimals: the rule of the YAML and of a record. The decimals are checked first, on the value's scale, before
     * anything compares or writes it out: {@code 1E-100000000} is a few bytes, and a hundred million zeros in plain
     * text. Each is stored without trailing zeros, so {@code 80.0} and {@code 80} are one value.
     */
    static List<BigDecimal> bounds(List<BigDecimal> bounds, String path) {
        if (bounds == null || bounds.isEmpty()) throw new IllegalArgumentException(path + " must not be empty");
        if (bounds.size() > MAX_BOUNDS)
            throw new IllegalArgumentException(path + " takes at most " + MAX_BOUNDS + " values");
        BigDecimal previous = null;
        for (int i = 0; i < bounds.size(); i++) {
            BigDecimal b = bounds.get(i);
            String at = path + "[" + i + "]";
            if (b == null) throw new IllegalArgumentException(at + " is required");
            if (b.stripTrailingZeros().scale() > MAX_BOUND_DECIMALS)
                throw new IllegalArgumentException(at + " takes at most " + MAX_BOUND_DECIMALS
                    + " decimals (percentage points, as 99.5)");
            if (b.signum() <= 0 || b.compareTo(BigDecimal.valueOf(100)) >= 0)
                throw new IllegalArgumentException(at + " must lie between 0 and 100, both excluded");
            if (previous != null && b.compareTo(previous) <= 0)
                throw new IllegalArgumentException(at + " must be greater than the one before: strictly increasing");
            previous = b;
        }
        return bounds.stream().map(MetricManifestParser::plain).toList();
    }

    /** Without trailing zeros, and never in exponent form: {@code 80.0} is {@code 80}. */
    static BigDecimal plain(BigDecimal b) {
        BigDecimal s = b.stripTrailingZeros();
        return s.scale() < 0 ? s.setScale(0) : s;
    }

    /** One more label than bounds, each unique and a short code: the rule of the YAML and of a record. */
    static List<String> labels(List<String> labels, int boundsCount, String path) {
        if (labels == null || labels.size() != boundsCount + 1)
            throw new IllegalArgumentException(path + " must hold exactly one more label than bounds ("
                + (boundsCount + 1) + ")");
        for (int i = 0; i < labels.size(); i++) {
            String at = path + "[" + i + "]";
            String l = identifier(labels.get(i), at);
            if (!LABEL.matcher(l).matches())
                throw new IllegalArgumentException(at + " must be 1 to " + MAX_LABEL + " letters, digits or _");
        }
        distinct(labels, path);
        return List.copyOf(labels);
    }

    /** No value twice: the refusal is at the index of the second. */
    static void distinct(List<String> values, String path) {
        var seen = new HashSet<String>();
        for (int i = 0; i < values.size(); i++)
            if (!seen.add(values.get(i))) throw new IllegalArgumentException(path + "[" + i + "] is a duplicate");
    }

    /** A measure name as {@code of} reads it: not blank, not padded, the shape of a measure name. */
    static String measureRef(String of, String path) {
        identifier(of, path);
        if (!MEASURE_NAME.matcher(of).matches())
            throw new IllegalArgumentException(path + " is not a measure name (lower-case letters, digits and _, "
                + "start with a letter, at most 63 characters)");
        return of;
    }

    /** An entry's name: the measure-name rule, at the {@code spec.across} path. */
    static String acrossName(String name) {
        return entryName(SPEC_ACROSS, name);
    }

    /** At most {@link #MAX_ACROSS} entries: the rule of the YAML and of a caller building the record. */
    static void acrossCount(int n) {
        entryCount(SPEC_ACROSS, MAX_ACROSS, n);
    }

    /** An entry's name in {@code section}: the measure-name rule. */
    private static String entryName(String section, String name) {
        if (name == null || !MEASURE_NAME.matcher(name).matches())
            throw new IllegalArgumentException(section + ": '" + Text.clip(String.valueOf(name), 40)
                + "' is not an entry name (lower-case letters, digits and _, start with a letter, "
                + "at most 63 characters)");
        return name;
    }

    private static void entryCount(String section, int max, int n) {
        if (n > max) throw new IllegalArgumentException(section + " takes at most " + max + " entries");
    }

    // ── spec.durations ───────────────────────────────────────────────────────────────────────────

    static final String SPEC_DURATIONS = "spec.durations";
    private static final List<String> DURATIONS_KEYS = List.of("from", "to", "open");

    /**
     * {@code spec.durations} (#2330): up to {@link #MAX_MEASURES} named entries, each {@code from}, {@code to} and
     * {@code open}. Structural only: the columns, the collisions and {@code materialize} are the validator's.
     */
    private static Durations parseDurations(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return Durations.NONE;
        if (!node.isObject())
            throw new IllegalArgumentException(SPEC_DURATIONS + " must be a mapping of name to entry");
        LinkedHashMap<String, Durations.Duration> entries = new LinkedHashMap<>();
        for (var it = node.fields(); it.hasNext(); ) {
            var field = it.next();
            String name = durationsName(field.getKey());
            entries.put(name, parseDuration(name, field.getValue(), SPEC_DURATIONS + "." + name));
        }
        if (entries.isEmpty()) throw new IllegalArgumentException(SPEC_DURATIONS + " declares no duration");
        return new Durations(entries);
    }

    private static Durations.Duration parseDuration(String name, JsonNode entry, String path) {
        if (!entry.isObject())
            throw new IllegalArgumentException(path + " must be a mapping { from, to, open }");
        for (var it = entry.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!DURATIONS_KEYS.contains(key)) throw new IllegalArgumentException(path + "." + Text.clip(key, 40)
                + " is not a key of durations (" + String.join(", ", DURATIONS_KEYS) + ")");
        }
        for (String key : DURATIONS_KEYS)
            if (entry.path(key).isMissingNode() || entry.path(key).isNull())
                throw new IllegalArgumentException(path + "." + key + " is required");
        String from = columnValue(entry.path("from"), path + ".from");
        String to = columnValue(entry.path("to"), path + ".to");
        Durations.Open open = Durations.Open.ofStored(textValue(entry.path("open"), path + ".open"));
        if (open == null) throw new IllegalArgumentException(path + ".open must be coverage or empty");
        return new Durations.Duration(name, from, to, open);
    }

    /** A duration's name: the measure-name rule, at the {@code spec.durations} path. */
    static String durationsName(String name) {
        return durationName(name, SPEC_DURATIONS);
    }

    /**
     * A duration's name at {@code path}: the measure-name rule, a metric's and an Entity's (#2399) alike, so a metric's
     * closed duration ({@code open: empty}) pastes into an Entity's {@code durations} as is.
     */
    public static String durationName(String name, String path) {
        if (name == null || !MEASURE_NAME.matcher(name).matches())
            throw new IllegalArgumentException(path + ": '" + Text.clip(String.valueOf(name), 40)
                + "' is not a duration name (lower-case letters, digits and _, start with a letter, "
                + "at most 63 characters)");
        return name;
    }

    /** At most {@link #MAX_MEASURES} durations: the rule of the YAML and of a caller building the record. */
    static void durationsCount(int n) {
        if (n > MAX_MEASURES)
            throw new IllegalArgumentException(SPEC_DURATIONS + " declares more than " + MAX_MEASURES + " durations");
    }

    // ── spec.over_time ───────────────────────────────────────────────────────────────────────────

    static final String SPEC_OVER_TIME = "spec.over_time";
    /** The words {@code spec.over_time.<entry>.preset} takes, as a refusal names them. */
    private static final String SERIES_PRESETS = "xyz, sb";
    private static final List<String> OVER_TIME_KEYS = List.of("of", "period", "horizon", "preset", "bounds", "season");
    private static final List<String> SEASON_KEYS = List.of("from", "to");
    private static final List<String> OVER_TIME_REQUIRED = List.of("of", "period", "horizon");

    /**
     * {@code spec.over_time} (#2248): up to {@link #MAX_OVER_TIME} named entries, each {@code of} a measure, cut in a
     * {@code period} (the grain grammar) over {@code horizon} complete periods. Structural only: the measure, the period
     * column and {@code materialize} are the validator's.
     */
    private static OverTime parseOverTime(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return OverTime.NONE;
        if (!node.isObject())
            throw new IllegalArgumentException(SPEC_OVER_TIME + " must be a mapping of name to entry");
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        for (var it = node.fields(); it.hasNext(); ) {
            var field = it.next();
            String name = overTimeName(field.getKey());
            entries.put(name, parseOverTimeEntry(name, field.getValue(), SPEC_OVER_TIME + "." + name));
        }
        if (entries.isEmpty()) throw new IllegalArgumentException(SPEC_OVER_TIME + " declares no entry");
        return new OverTime(entries);
    }

    private static OverTime.Entry parseOverTimeEntry(String name, JsonNode entry, String path) {
        if (!entry.isObject())
            throw new IllegalArgumentException(path + " must be a mapping { of, period, horizon }");
        for (var it = entry.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!OVER_TIME_KEYS.contains(key)) throw new IllegalArgumentException(path + "." + Text.clip(key, 40)
                + " is not a key of over_time (" + String.join(", ", OVER_TIME_KEYS) + ")");
        }
        for (String key : OVER_TIME_REQUIRED)
            if (entry.path(key).isMissingNode() || entry.path(key).isNull())
                throw new IllegalArgumentException(path + "." + key + " is required");
        String of = measureRef(textValue(entry.path("of"), path + ".of"), path + ".of");
        JsonNode period = entry.path("period");
        if (!period.isObject()) throw new IllegalArgumentException(path + ".period must be one {day|week|month|year: column}");
        Grain grain = parseGrain(period, path + ".period");
        JsonNode h = entry.path("horizon");
        if (!h.isIntegralNumber() || !h.canConvertToInt())
            throw new IllegalArgumentException(path + ".horizon must be a whole number of periods from 1 to "
                + MAX_HORIZON);
        return new OverTime.Entry(name, of, grain, h.intValue(), parsePreset(entry, path),
            parseSeason(entry.path("season"), path + ".season"));
    }

    /** An entry's {@code season} (#2333): two months, each a whole number from 1 to 12; null when absent or null. */
    private static OverTime.Season parseSeason(JsonNode season, String path) {
        if (season.isMissingNode() || season.isNull()) return null;
        if (!season.isObject())
            throw new IllegalArgumentException(path + " must be a mapping { from, to } of two months, 1 to 12");
        for (var it = season.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!SEASON_KEYS.contains(key)) throw new IllegalArgumentException(path + "." + Text.clip(key, 40)
                + " is not a key of season (" + String.join(", ", SEASON_KEYS) + ")");
        }
        int from = month(season.path("from"), path + ".from");
        int to = month(season.path("to"), path + ".to");
        try {
            return new OverTime.Season(from, to);
        } catch (IllegalArgumentException refused) {
            throw new IllegalArgumentException(path + " " + refused.getMessage());
        }
    }

    private static int month(JsonNode month, String path) {
        if (month.isMissingNode() || month.isNull()) throw new IllegalArgumentException(path + " is required");
        if (!month.isIntegralNumber() || !month.canConvertToInt() || month.intValue() < 1 || month.intValue() > 12)
            throw new IllegalArgumentException(path + " must be a month, a whole number from 1 to 12");
        return month.intValue();
    }

    /**
     * An entry's {@code preset} (#2249), null without one; its {@code bounds} only with a preset that reads them. One
     * line per preset in the switch: the type carries the rest.
     */
    private static SeriesPreset parsePreset(JsonNode entry, String path) {
        JsonNode word = entry.path("preset");
        JsonNode bounds = entry.path("bounds");
        boolean noBounds = bounds.isMissingNode() || bounds.isNull();   // a null key is an absent one
        if (word.isMissingNode() || word.isNull()) {
            if (!noBounds) throw new IllegalArgumentException(path + ".bounds needs a preset (" + SERIES_PRESETS + ")");
            return null;
        }
        String preset = identifierValue(word, path + ".preset");
        return switch (preset) {
            case "xyz" -> new SeriesPreset.Xyz(noBounds ? SeriesPreset.Xyz.BOUNDS
                : SeriesPreset.Xyz.bounds(numbers(bounds, path + ".bounds"), path + ".bounds"));
            case "sb" -> new SeriesPreset.SyntetosBoylan(noBounds ? SeriesPreset.SyntetosBoylan.BOUNDS
                : SeriesPreset.SyntetosBoylan.bounds(numbers(bounds, path + ".bounds"), path + ".bounds"));
            default -> throw new IllegalArgumentException(
                path + ".preset: '" + Text.clip(preset, 40) + "' is not a preset of over_time (" + SERIES_PRESETS + ")");
        };
    }

    /** A list of plain numbers, each as written: what it may be is its reader's rule. */
    private static List<BigDecimal> numbers(JsonNode node, String path) {
        if (!node.isArray()) throw new IllegalArgumentException(path + " must be a list of numbers");
        List<BigDecimal> numbers = new ArrayList<>();
        for (JsonNode n : node) {
            if (!n.isNumber() || (n.isFloatingPointNumber() && !Double.isFinite(n.doubleValue())))
                throw new IllegalArgumentException(path + "[" + numbers.size() + "] must be a number, unquoted");
            numbers.add(n.decimalValue());
        }
        return numbers;
    }

    /** An entry's name: the measure-name rule, at the {@code spec.over_time} path. */
    static String overTimeName(String name) {
        return entryName(SPEC_OVER_TIME, name);
    }

    /** At most {@link #MAX_OVER_TIME} entries: the rule of the YAML and of a caller building the record. */
    static void overTimeCount(int n) {
        entryCount(SPEC_OVER_TIME, MAX_OVER_TIME, n);
    }

    /** A horizon is 1 to {@link #MAX_HORIZON} complete periods: the rule of the YAML and of a caller building the record. */
    static void horizon(int periods, String path) {
        if (periods < 1 || periods > MAX_HORIZON)
            throw new IllegalArgumentException(path + " must be a whole number of periods from 1 to " + MAX_HORIZON);
    }

    // ── spec.periods ─────────────────────────────────────────────────────────────────────────────

    static final String SPEC_PERIODS = "spec.periods";
    private static final List<String> PERIODS_KEYS = List.of("on", "period", "compare", "span", "measures", "formulas");
    private static final List<String> PERIODS_REQUIRED = List.of("on", "period", "compare", "measures");
    private static final List<String> PERIOD_UNITS = List.of("week", "month", "quarter", "year");
    private static final List<String> PERIODS_FORMULA_KEYS = List.of("formula", "unit");

    /**
     * {@code spec.periods} (#2304): up to {@link #MAX_PERIODS} named entries, each reading {@code measures} over the
     * current and the previous window of a {@code period}, with {@code formulas} over them. Structural only: the
     * measures, the {@code on} column, the operands and {@code materialize} are the validator's.
     */
    private static Periods parsePeriods(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return Periods.NONE;
        if (!node.isObject())
            throw new IllegalArgumentException(SPEC_PERIODS + " must be a mapping of name to entry");
        LinkedHashMap<String, Periods.Entry> entries = new LinkedHashMap<>();
        for (var it = node.fields(); it.hasNext(); ) {
            var field = it.next();
            String name = periodsName(field.getKey(), SPEC_PERIODS, "an entry");
            entries.put(name, parsePeriodsEntry(name, field.getValue(), SPEC_PERIODS + "." + name));
        }
        if (entries.isEmpty()) throw new IllegalArgumentException(SPEC_PERIODS + " declares no entry");
        return new Periods(entries);
    }

    private static Periods.Entry parsePeriodsEntry(String name, JsonNode entry, String path) {
        if (!entry.isObject())
            throw new IllegalArgumentException(path + " must be a mapping { on, period, compare, measures }");
        for (var it = entry.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!PERIODS_KEYS.contains(key)) throw new IllegalArgumentException(path + "." + Text.clip(key, 40)
                + " is not a key of periods (" + String.join(", ", PERIODS_KEYS) + ")");
        }
        for (String key : PERIODS_REQUIRED)
            if (entry.path(key).isMissingNode() || entry.path(key).isNull())
                throw new IllegalArgumentException(path + "." + key + " is required");
        String on = columnValue(entry.path("on"), path + ".on");
        String period = periodsPeriod(textValue(entry.path("period"), path + ".period"), path + ".period");
        Periods.Compare compare = Periods.Compare.ofStored(textValue(entry.path("compare"), path + ".compare"));
        if (compare == null) throw new IllegalArgumentException(path + ".compare must be complete or to_date");
        int span = 1;
        if (entry.has("span")) {
            JsonNode s = entry.get("span");
            if (!s.isIntegralNumber() || !s.canConvertToInt()) horizon(0, path + ".span");
            span = s.intValue();
            if (compare == Periods.Compare.TO_DATE)
                throw new IllegalArgumentException(periodsSpanWithToDate(path));
        }
        return new Periods.Entry(name, on, period, compare, span, periodsMeasures(entry.path("measures"), path),
            periodsFormulas(entry.path("formulas"), path));
    }

    private static List<String> periodsMeasures(JsonNode node, String path) {
        if (!node.isArray()) throw new IllegalArgumentException(path + ".measures must be a list of measure names");
        List<String> measures = new ArrayList<>();
        for (JsonNode m : node) {
            String at = path + ".measures[" + measures.size() + "]";
            measures.add(measureRef(textValue(m, at), at));
        }
        return measures;
    }

    private static LinkedHashMap<String, Periods.Formula> periodsFormulas(JsonNode node, String path) {
        LinkedHashMap<String, Periods.Formula> formulas = new LinkedHashMap<>();
        if (node.isMissingNode() || node.isNull()) return formulas;
        if (!node.isObject())
            throw new IllegalArgumentException(path + ".formulas must be a mapping of name to formula");
        periodsFormulaCount(path, node.size());
        for (var it = node.fields(); it.hasNext(); ) {
            var field = it.next();
            String name = periodsName(field.getKey(), path + ".formulas", "a formula");
            String at = path + ".formulas." + name;
            JsonNode f = field.getValue();
            if (!f.isObject()) throw new IllegalArgumentException(at + " must be a mapping { formula, unit }");
            for (var keys = f.fieldNames(); keys.hasNext(); ) {
                String key = keys.next();
                if (!PERIODS_FORMULA_KEYS.contains(key)) throw new IllegalArgumentException(at + "."
                    + Text.clip(key, 40) + " is not a key of a periods formula ("
                    + String.join(", ", PERIODS_FORMULA_KEYS) + ")");
            }
            formulas.put(name, new Periods.Formula(ManifestKeys.strictRequiredText(f, "formula", at + ".formula"),
                requireUnit(unit(f, at), at)));
        }
        return formulas;
    }

    /**
     * A periods name at {@code path}, {@code noun} what it names with its article ({@code an entry} at
     * {@code spec.periods}, {@code a formula} at an entry's {@code formulas}): the measure-name rule, which its columns
     * carry.
     */
    static String periodsName(String name, String path, String noun) {
        if (name == null || !MEASURE_NAME.matcher(name).matches())
            throw new IllegalArgumentException(path + ": " + (name == null ? noun + " name is required"
                : "'" + Text.clip(name, 40) + "' is not " + noun + " name (lower-case letters, digits and _, start with "
                    + "a letter, at most 63 characters)"));
        return name;
    }

    /** At most {@link #MAX_PERIODS} entries: the rule of the YAML and of a caller building the record. */
    static void periodsCount(int n) {
        entryCount(SPEC_PERIODS, MAX_PERIODS, n);
    }

    /** At most {@link #MAX_PERIOD_FORMULAS} formulas in the entry at {@code path}. */
    static void periodsFormulaCount(String path, int n) {
        if (n > MAX_PERIOD_FORMULAS)
            throw new IllegalArgumentException(path + ".formulas takes at most " + MAX_PERIOD_FORMULAS + " formulas");
    }

    /** A period is week, month, quarter or year, as written: the rule of the YAML and of a caller building the record. */
    static String periodsPeriod(String period, String path) {
        if (period == null || !PERIOD_UNITS.contains(period))
            throw new IllegalArgumentException(path + " must be " + String.join(", ", PERIOD_UNITS.subList(0, 3))
                + " or " + PERIOD_UNITS.get(3));
        return period;
    }

    /** A span counts complete periods, so a {@code to_date} entry, which compares part of one, takes none. */
    static String periodsSpanWithToDate(String path) {
        return path + ".span: a span reads complete periods; it is refused with compare: to_date";
    }

    // ── strings ──────────────────────────────────────────────────────────────────────────────────

    /** A text scalar that is not blank and not padded. */
    private static String identifierValue(JsonNode v, String path) {
        return identifier(textValue(v, path), path);
    }

    /** A present text scalar, as written. */
    private static String textValue(JsonNode v, String path) {
        if (v.isMissingNode() || v.isNull()) throw new IllegalArgumentException(path + " is required");
        if (!v.isTextual()) throw new IllegalArgumentException(path + " must be a string");
        return v.asText();
    }

    /**
     * An identifier present, not blank and not padded: the rule of the YAML and of a caller building the record — a
     * Vital's too (#2336).
     */
    public static String identifier(String s, String path) {
        if (s == null) throw new IllegalArgumentException(path + " is required");
        if (Text.blank(s)) throw new IllegalArgumentException(path + " must not be blank");
        if (!s.equals(s.strip()))
            throw new IllegalArgumentException(path + " must not start or end with spaces");
        return s;
    }

    /** {@link #metricName(String, String)} of {@code metadata.name}. */
    static String metricName(String name) {
        return metricName(name, "metadata.name");
    }

    /**
     * {@link #identifier}, and the shape of a metric's name: its view's name stays under 63 bytes, and it is none of
     * {@link MetricApplyResource#RESERVED_NAMES}, the doors' own literals under {@code /api/metrics}.
     */
    public static String metricName(String name, String path) {
        identifier(name, path);
        if (!METRIC_NAME.matcher(name).matches())
            throw new IllegalArgumentException(path + " must be lower-case letters, digits and _, "
                + "start with a letter, at most 40 characters");
        if (MetricApplyResource.RESERVED_NAMES.contains(name))
            throw new IllegalArgumentException(path + ": '" + name + "' is reserved (it is the apply door's own path)");
        return name;
    }

    private static String columnValue(JsonNode v, String path) {
        return column(textValue(v, path), path);
    }

    /**
     * {@link #identifier}, and a plain column name: the rule of the YAML and of a caller building the record — an Entity's
     * duration's too (#2399).
     */
    public static String column(String s, String path) {
        identifier(s, path);
        if (!SqlIdentifiers.isPlainIdentifier(s))
            throw new IllegalArgumentException(path + " is not a column name (letters, digits and _)");
        return s;
    }

    /** A title present and not blank: the rule of the YAML, once stripped, and of a caller building the record. */
    static String title(String title) {
        if (Text.blank(title)) throw new IllegalArgumentException("spec.title is required");
        return title;
    }

    /** A free-text scalar, stripped; null when absent or blank. */
    private static String free(JsonNode node, String field, String path) {
        String s = ManifestKeys.strictText(node, field, path);
        return Text.blank(s) ? null : s.strip();
    }

    // ── spec.where ───────────────────────────────────────────────────────────────────────────────

    private static List<ViewFilter> parseWhere(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return List.of();
        return filters(node, "spec.where");
    }

    /** A list of filters in {@code spec.where}'s grammar, each refusal naming its index under {@code where}. */
    private static List<ViewFilter> filters(JsonNode node, String where) {
        if (!node.isArray()) throw new IllegalArgumentException(where + " must be a list of filters");
        List<ViewFilter> filters = new ArrayList<>();
        int i = 0;
        for (JsonNode f : node) {
            String path = where + "[" + (i++) + "]";
            if (!f.isTextual()) throw new IllegalArgumentException(path + " must be a string");
            if (Text.blank(f.asText())) throw new IllegalArgumentException(path + " must not be blank");
            try {
                filters.add(ViewFilter.parse(f.asText().strip()));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(path + ": " + e.getMessage(), e);
            }
        }
        return List.copyOf(filters);
    }

    // ── spec.by ──────────────────────────────────────────────────────────────────────────────────

    /** {@code spec.by}: its plain columns, and its one time grain or null. */
    private record By(List<String> columns, Grain grain) {}

    private static By parseBy(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return new By(List.of(), null);
        List<JsonNode> entries = new ArrayList<>();
        if (node.isObject()) entries.add(node); // a bare map is a one-entry list
        else if (node.isArray()) node.forEach(entries::add);
        else throw new IllegalArgumentException(SPEC_BY + " must be a list of columns, or one {month: column}");
        List<String> columns = new ArrayList<>();
        Grain grain = null;
        int i = 0;
        for (JsonNode e : entries) {
            String path = SPEC_BY + (node.isArray() ? "[" + i + "]" : "");
            i++;
            if (e.isObject()) {
                if (grain != null) throw new IllegalArgumentException(SPEC_BY + " takes at most one time grain");
                grain = parseGrain(e, path);
            } else {
                columns.add(columnValue(e, path));
            }
        }
        if (columns.size() > MAX_BY_COLUMNS)
            throw new IllegalArgumentException(SPEC_BY + " takes at most " + MAX_BY_COLUMNS + " columns");
        return new By(List.copyOf(columns), grain);
    }

    private static Grain parseGrain(JsonNode e, String path) {
        if (e.size() != 1)
            throw new IllegalArgumentException(path + " must be one {day|week|month|year: column}");
        Map.Entry<String, JsonNode> only = e.fields().next();
        grainUnit(only.getKey(), path);
        return new Grain(only.getKey(), columnValue(only.getValue(), path + "." + only.getKey()));
    }

    /** A grain's unit is day, week, month or year: the rule of the YAML and of a caller building the record. */
    static void grainUnit(String unit, String path) {
        if (unit == null || !GRAINS.contains(unit))
            throw new IllegalArgumentException(path + ": the grain must be day, week, month or year");
    }

    // ── spec.measures ────────────────────────────────────────────────────────────────────────────

    private static LinkedHashMap<String, Measure> parseMeasures(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) measureCount(0);
        // before the count: a scalar's size is 0, and it is not a missing mapping but a wrong one
        if (!node.isObject())
            throw new IllegalArgumentException(SPEC_MEASURES + " must be a mapping of name to measure");
        measureCount(node.size());
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        for (var it = node.fields(); it.hasNext(); ) {
            var entry = it.next();
            String name = measureName(entry.getKey());
            measures.put(name, parseMeasure(entry.getValue(), SPEC_MEASURES + "." + name));
        }
        return measures;
    }

    /** A measure's name, the key of its output column: the rule of the YAML and of a caller building the record. */
    static String measureName(String name) {
        if (name == null) throw new IllegalArgumentException(SPEC_MEASURES + ": a measure name is required");
        if (!MEASURE_NAME.matcher(name).matches())
            throw new IllegalArgumentException(SPEC_MEASURES + ": '" + Text.clip(name, 40) + "' is not a measure "
                + "name (lower-case letters, digits and _, start with a letter, at most 63 characters)");
        return name;
    }

    /** At least one measure, at most {@link #MAX_MEASURES}: the rule of the YAML and of a caller building the record. */
    static void measureCount(int n) {
        if (n == 0) throw new IllegalArgumentException(SPEC_MEASURES + " must declare at least one measure");
        if (n > MAX_MEASURES)
            throw new IllegalArgumentException(SPEC_MEASURES + " takes at most " + MAX_MEASURES + " measures");
    }

    /** A measure, wrapped in {@link Filtered} when it carries its own {@code where} (#2299). */
    private static Measure parseMeasure(JsonNode m, String path) {
        Measure measure = parseFunction(m, path);
        if (!m.has("where")) return measure;
        if (!(measure instanceof Measure.Plain plain))
            throw new IllegalArgumentException(path + ": a formula takes no where; filter the measures it names");
        List<ViewFilter> where = filters(m.get("where"), path + ".where");
        if (where.isEmpty()) throw new IllegalArgumentException(path + ".where takes at least one filter");
        return new Filtered(plain, where);
    }

    private static Measure parseFunction(JsonNode m, String path) {
        if (!m.isObject()) throw new IllegalArgumentException(path + " must be a mapping, e.g. { count: rows }");
        String fn = null;
        for (var it = m.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (key.equals("unit") || key.equals("where")) continue;
            if (!FUNCTIONS.contains(key))
                throw new IllegalArgumentException(path + ": '" + Text.clip(key, 40) + "' is not a measure key "
                    + "(count, count_distinct, sum, avg, min, max, formula, unit, where)");
            if (fn != null)
                throw new IllegalArgumentException(path + " declares both " + fn + " and " + key + ": exactly one");
            fn = key;
        }
        if (fn == null) throw new IllegalArgumentException(path + " declares no function: exactly one of "
            + "count, count_distinct, sum, avg, min, max, formula");
        String fnPath = path + "." + fn;
        JsonNode value = m.path(fn);
        String unit = unit(m, path);
        return switch (fn) {
            case "count" -> {
                refuseUnit(unit, path);
                yield "rows".equals(value.asText()) && value.isTextual()
                    ? new CountRows() : new CountColumn(columnValue(value, fnPath));
            }
            case "count_distinct" -> {
                refuseUnit(unit, path);
                yield new CountDistinct(columnValue(value, fnPath));
            }
            case "formula" -> new Formula(expr(m, fn, fnPath, true), requireUnit(unit, path));
            case "sum", "avg" -> new Aggregate(fn, expr(m, fn, fnPath, false), requireUnit(unit, path));
            default -> { // min, max: a bare column may be a date, which has no unit; the compiler knows its type
                MetricExpr e = expr(m, fn, fnPath, false);
                yield new Aggregate(fn, e, e instanceof Column ? unit : requireUnit(unit, path));
            }
        };
    }

    private static MetricExpr expr(JsonNode measure, String fn, String path, boolean formula) {
        String text = ManifestKeys.strictRequiredText(measure, fn, path);
        try {
            return MetricExprParser.parse(text, formula);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(path + ": " + e.getMessage(), e);
        }
    }

    /**
     * The stripped unit, null when the measure carries no {@code unit} key. YAML reads {@code unit: 100} as a number
     * and {@code unit: true} as a boolean, so such a scalar asks for quotes; a list or a mapping is not one unit.
     */
    private static String unit(JsonNode m, String path) {
        if (!m.has("unit")) return null;
        JsonNode u = m.get("unit");
        if (u.isNull()) return unitText("", path);
        if (u.isContainerNode())
            throw new IllegalArgumentException(path + ".unit must be a single string such as EUR");
        if (!u.isTextual()) throw new IllegalArgumentException(path + ".unit must be a string (quote it)");
        return unitText(u.asText().strip(), path);
    }

    /** A unit not blank, not padded, at most {@link #MAX_UNIT} characters: the YAML's, once stripped, and a record's. */
    static String unitText(String unit, String path) {
        identifier(unit, path + ".unit");
        if (unit.length() > MAX_UNIT)
            throw new IllegalArgumentException(path + ".unit is longer than " + MAX_UNIT + " characters");
        return unit;
    }

    /** A unit this measure must carry, and {@link #unitText}'s shape. */
    public static String requireUnit(String unit, String path) {
        if (unit == null)
            throw new IllegalArgumentException(path + ".unit is required for this measure, e.g. EUR, kg or %");
        return unitText(unit, path);
    }

    private static void refuseUnit(String unit, String path) {
        if (unit != null) throw new IllegalArgumentException(path + ".unit is not allowed on a count");
    }
}
