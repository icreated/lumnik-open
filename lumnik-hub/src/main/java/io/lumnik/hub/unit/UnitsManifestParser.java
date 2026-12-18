package io.lumnik.hub.unit;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.text.Text;
import io.lumnik.common.unit.Dimension;
import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.manifest.ManifestSurface;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.TreeSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Parses a kind: Units manifest (#2522). Every part of {@code spec.display} is optional, and reads as today's when left
 * out; so is {@code spec.display} itself when {@code spec.units} defines units (#2539). A refusal names the field's
 * path, never the refused value.
 */
public final class UnitsManifestParser {

    /** Stateless: the one instance every door shares. */
    public static final UnitsManifestParser INSTANCE = new UnitsManifestParser();

    static final String API_VERSION = "apps.lumnik.io/v1";

    private static final String DISPLAY = "spec.display";
    private static final String UNITS = "spec.units";
    private static final Set<String> DEFINITION_KEYS = Set.of("is", "aliases");

    /** A definition: a factor, spaces, a unit of the catalogue as written ({@code 900 L}, {@code 0.75 US gal}). */
    private static final Pattern IS = Pattern.compile("(\\d+(?:\\.\\d+)?) +(\\S(?:.*\\S)?)");

    /** The dimensions a figure is shown in: a currency is never converted (#2518), a count and a ratio have no unit to pick. */
    static final List<Dimension> SHOWN = Arrays.stream(Dimension.values())
        .filter(d -> d != Dimension.CURRENCY && d != Dimension.COUNT && d != Dimension.RATIO).toList();

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,62}");

    /**
     * The locales the JDK writes numbers for: a tag outside them would be formatted as some other one, in silence. A
     * copy, which takes a list with duplicates where {@code Set.of} would refuse it.
     */
    private static final Set<Locale> FORMATTED = Set.copyOf(Arrays.asList(Locale.getAvailableLocales()));

    private static final ManifestSurface SURFACE = ManifestSurface.builder()
        .group("", "root", Set.of("apiVersion", "kind", "metadata", "spec"))
        .group("metadata", "metadata", Set.of("name"))
        .group("spec", "spec", Set.of("display", "units"))
        .group(DISPLAY, DISPLAY, displayKeys())
        .build();

    private UnitsManifestParser() {}

    private static Set<String> displayKeys() {
        Set<String> keys = new LinkedHashSet<>(List.of("locale", "system"));
        keys.addAll(SHOWN.stream().map(UnitsManifestParser::key).collect(Collectors.toList()));
        return keys;
    }

    /** A dimension as {@code spec.display} names it: lower case. */
    static String key(Dimension d) {
        return d.name().toLowerCase(Locale.ROOT);
    }

    /** Every key the manifest carries that this parser does not honor, as dotted paths. */
    public List<String> unknownKeys(JsonNode root) {
        return SURFACE.unknownKeys(root);
    }

    /** The honored surface, derived from the inventory above so a refusal cannot contradict what is accepted. */
    public static String honoredSurface() {
        return SURFACE.honoredSurface();
    }

    public JsonNode readTree(String body) {
        return ManifestSurface.readTree(HubYaml.mapper(), body, "Units");
    }

    public UnitsManifest parse(String yaml) {
        return parse(readTree(yaml));
    }

    public UnitsManifest parse(JsonNode root) {
        if (!"Units".equals(ManifestKeys.text(root, "kind"))) throw new IllegalArgumentException("kind must be 'Units'");
        if (!API_VERSION.equals(ManifestKeys.text(root, "apiVersion")))
            throw new IllegalArgumentException("apiVersion must be '" + API_VERSION + "'");
        String name = name(ManifestKeys.strictText(root.path("metadata"), "name", "metadata.name"));
        JsonNode display = root.path("spec").path("display");
        List<UnitsManifest.Defined> units = definitions(root.path("spec").path("units"));
        if (display.isMissingNode() || display.isNull()) {
            if (units.isEmpty()) throw new IllegalArgumentException(DISPLAY + " or " + UNITS + " is required");
            return new UnitsManifest(name, UnitsManifest.DEFAULT, units);
        }
        if (!display.isObject()) throw new IllegalArgumentException(DISPLAY + " must be a mapping");
        return new UnitsManifest(name, new UnitsManifest.Display(locale(display), system(display),
            shown(display, UnitsManifest.vocabulary(units))), units);
    }

    private static String name(String value) {
        if (value == null) throw new IllegalArgumentException("metadata.name is required");
        if (!NAME.matcher(value).matches())
            throw new IllegalArgumentException("metadata.name must be lower-case letters, digits and -, start with a "
                + "letter, at most 63 characters");
        return value;
    }

    /**
     * The units a stored manifest defines, read alone: what append only keeps, whatever its display, applied by a hub
     * that read it otherwise (#2544 review). None when it defines none; refused when they cannot be read.
     */
    public Vocabulary storedUnits(String yaml) {
        return UnitsManifest.vocabulary(definitions(readTree(yaml).path("spec").path("units")));
    }

    /** The tag as the JDK writes it ({@code en-us} is {@code en-US}, {@code iw-IL} is {@code he-IL}). */
    private static String locale(JsonNode display) {
        String tag = ManifestKeys.strictText(display, "locale", DISPLAY + ".locale");
        if (tag == null) return UnitsManifest.DEFAULT.locale();
        Locale locale = Locale.forLanguageTag(tag);
        if (locale.getLanguage().isEmpty() || !FORMATTED.contains(locale))
            throw new IllegalArgumentException(DISPLAY + ".locale must be a language tag the hub writes numbers for, "
                + "such as fr-FR or en-US");
        return locale.toLanguageTag();
    }

    private static UnitSystem system(JsonNode display) {
        String written = ManifestKeys.strictText(display, "system", DISPLAY + ".system");
        if (written == null) return null;   // none chosen: every figure as stored, never metric by default
        for (UnitSystem s : UnitSystem.values()) if (s.written().equals(written)) return s;
        throw new IllegalArgumentException(DISPLAY + ".system must be metric, us or uk");
    }

    /**
     * Each dimension named, with the unit of it {@code vocabulary} knows under the name written: the catalogue's, or
     * one this manifest defines (#2542) — volumes shown in its tonneaux.
     */
    private static Map<Dimension, Unit> shown(JsonNode display, Vocabulary vocabulary) {
        Map<Dimension, Unit> units = new EnumMap<>(Dimension.class);
        for (Dimension d : SHOWN) {
            String path = DISPLAY + "." + key(d);
            String written = ManifestKeys.strictText(display, key(d), path);
            if (written == null) continue;
            Unit unit = known(written, path, "not a unit the hub knows", vocabulary);
            if (unit.dimension() != d)
                throw new IllegalArgumentException(path + ": a unit of " + unit.dimension().words() + ", not of "
                    + d.words());
            units.put(d, unit);
        }
        return units;
    }

    /**
     * The unit {@code written} names in {@code vocabulary} — the catalogue's, or the owner's own too — else a refusal
     * at {@code path}; {@code unknown} the words for none.
     */
    private static Unit known(String written, String path, String unknown, Vocabulary vocabulary) {
        return switch (vocabulary.lookup(written)) {
            case Lookup.Known k -> k.unit();
            case Lookup.NearMiss n -> throw new IllegalArgumentException(path + ": not a unit as the hub writes it — "
                + UnitWarnings.didYouMean(written, n, false));
            case Lookup.Ambiguous a -> throw new IllegalArgumentException(path + ": a unit that reads several ways ("
                + a.reads() + "): write one of them");
            case Lookup.Unknown u -> throw new IllegalArgumentException(path + ": " + unknown);
        };
    }

    /**
     * #2539: each unit the tenant names, a factor of a catalogue unit ({@code tonneau: { is: 900 L, aliases: [tonneaux]
     * }}); none when {@code spec.units} is absent. A name, an alias, is written as a name and given once; whether the
     * catalogue reads it is the apply's to judge ({@link UnitsStore#apply}), never a stored manifest's.
     */
    private static List<UnitsManifest.Defined> definitions(JsonNode units) {
        if (units.isMissingNode() || units.isNull()) return List.of();
        if (!units.isObject()) throw new IllegalArgumentException(UNITS + " must map each name to { is, aliases }");
        Set<String> given = new HashSet<>();
        List<UnitsManifest.Defined> out = new ArrayList<>();
        for (var e : units.properties()) {
            String name = e.getKey();
            String at = UNITS + "." + Text.clip(name, 40);
            refuseName(name, at, given);
            JsonNode def = e.getValue();
            if (!def.isObject()) throw new IllegalArgumentException(at + " must be { is, aliases }");
            def.fieldNames().forEachRemaining(key -> {
                if (!DEFINITION_KEYS.contains(key))
                    throw new IllegalArgumentException(at + "." + Text.clip(key, 40) + " is not a key of a unit ("
                        + String.join(", ", new TreeSet<>(DEFINITION_KEYS)) + ")");
            });
            String is = ManifestKeys.strictText(def, "is", at + ".is");
            if (is == null)
                throw new IllegalArgumentException(at + ".is is required: a factor and a unit of the catalogue, such as 900 L");
            Matcher m = IS.matcher(is);
            if (!m.matches())
                throw new IllegalArgumentException(at + ".is must be a factor and a unit of the catalogue, such as 900 L");
            Unit base = known(m.group(2), at + ".is", units.has(m.group(2))
                ? "a unit this manifest defines: define each on a unit of the catalogue" : "not a unit the hub knows",
                Vocabulary.CATALOGUE);
            List<String> aliases = aliases(def.path("aliases"), at, given);
            try {
                out.add(new UnitsManifest.Defined(Vocabulary.define(name, aliases, new BigDecimal(m.group(1)), base), is));
            } catch (IllegalArgumentException refused) {
                throw new IllegalArgumentException(at + ".is: " + refused.getMessage());
            }
        }
        return out;
    }

    private static List<String> aliases(JsonNode aliases, String at, Set<String> given) {
        if (aliases.isMissingNode() || aliases.isNull()) return List.of();
        if (!aliases.isArray()) throw new IllegalArgumentException(at + ".aliases must be a list of names");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < aliases.size(); i++) {
            String path = at + ".aliases[" + i + "]";
            if (!aliases.get(i).isTextual()) throw new IllegalArgumentException(path + " must be a string");
            refuseName(aliases.get(i).asText(), path, given);
            out.add(aliases.get(i).asText());
        }
        return out;
    }

    /** A name of a unit: written as one, not given yet in this manifest — then given. */
    private static void refuseName(String name, String path, Set<String> given) {
        Vocabulary.nameRefusal(name).ifPresent(why -> {
            throw new IllegalArgumentException(path + ": " + why);
        });
        if (!given.add(name)) throw new IllegalArgumentException(path + ": a name this manifest already gives");
    }
}
