package io.lumnik.hub.json;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.lumnik.common.json.Mappers;
import io.lumnik.testkit.sources.SourceTree;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2498: each decision {@link Mappers} states, held as Jackson 2 makes it. Jackson 3 makes each one otherwise. */
class MappersTest {

    private static final ObjectMapper CANONICAL = Mappers.canonical().build();
    /** With java.time's module, as {@code RowHasher} builds it. */
    private static final ObjectMapper WITH_TIME = Mappers.canonical().addModule(new JavaTimeModule()).build();

    @Test
    void canonicalWritesADateAsJackson2Does() throws Exception {
        assertThat(CANONICAL.writeValueAsString(new Timestamp(1734170000123L))).isEqualTo("1734170000123");
        assertThat(WITH_TIME.writeValueAsString(LocalDate.of(2024, 1, 15))).isEqualTo("[2024,1,15]");
    }

    @Test
    void canonicalWritesADurationAsSeconds() throws Exception {
        assertThat(WITH_TIME.writeValueAsString(Duration.ofSeconds(3600, 5))).isEqualTo("3600.000000005");
    }

    /** A {@code jsonb} cell as pgJDBC hands it over: a bean, which a row hash writes whole. */
    @Test
    void canonicalNeverSortsABeansProperties() throws Exception {
        PGobject jsonb = new PGobject();
        jsonb.setType("jsonb");
        jsonb.setValue("{\"a\": 1}");

        assertThat(CANONICAL.writeValueAsString(jsonb))
            .isEqualTo("{\"type\":\"jsonb\",\"value\":\"{\\\"a\\\": 1}\",\"null\":false}");
    }

    // ── reading ──────────────────────────────────────────────────────────────────────────────────

    record Rec(String a, int n) {}

    private static final ObjectMapper READING = Mappers.reading().build();
    private static final ObjectMapper TOLERANT = Mappers.tolerant().build();

    /** A tree keeps Jackson 2's decimal, its trailing zeros dropped; Jackson 3 keeps them (#2591). A cursor's keyset value is one. */
    @Test
    void aTreeDropsADecimalsTrailingZeros() {
        assertThat(READING.valueToTree(new BigDecimal("12.50")).decimalValue())
            .isEqualTo(new BigDecimal("12.5"));
    }

    @Test
    void readingRefusesAnUnknownProperty() {
        assertThatThrownBy(() -> READING.readValue("{\"a\":\"x\",\"n\":1,\"zz\":2}", Rec.class))
            .isInstanceOf(UnrecognizedPropertyException.class);
    }

    @Test
    void readingGivesAMissingOrNullPrimitiveItsDefault() throws Exception {
        assertThat(READING.readValue("{\"a\":\"x\",\"n\":null}", Rec.class)).isEqualTo(new Rec("x", 0));
        assertThat(READING.readValue("{\"a\":\"x\"}", Rec.class)).isEqualTo(new Rec("x", 0));
    }

    @Test
    void readingIgnoresTextAfterTheValue() throws Exception {
        assertThat(READING.readValue("{\"a\":\"x\",\"n\":1} x", Rec.class)).isEqualTo(new Rec("x", 1));
        assertThat(READING.readTree("{\"a\":1} x")).isEqualTo(READING.readTree("{\"a\":1}"));
    }

    /** #2613: strict() refuses text after the value and an unknown property; a missing primitive is its default. */
    @Test
    void strictRefusesTextAfterTheValueAndAnUnknownProperty() throws Exception {
        ObjectMapper strict = Mappers.strict().build();
        assertThatThrownBy(() -> strict.readTree("{\"a\": 1} {}")).hasMessageContaining("Trailing token");
        assertThatThrownBy(() -> strict.readValue("{\"a\":\"x\",\"n\":1,\"zz\":2}", Rec.class))
            .isInstanceOf(UnrecognizedPropertyException.class);
        assertThat(strict.readValue("{\"a\":\"x\"}", Rec.class)).isEqualTo(new Rec("x", 0));
    }

    /** A later hub's property this one does not know, ignored; a primitive an older one did not write, 0. */
    @Test
    void tolerantIgnoresAnUnknownPropertyAndGivesAMissingPrimitiveItsDefault() throws Exception {
        assertThat(TOLERANT.readValue("{\"a\":\"x\",\"zz\":2}", Rec.class)).isEqualTo(new Rec("x", 0));
    }

    /**
     * #2613: tolerant() ignores text after the value, as reading() does. Jackson 2 ignores it by default; on Jackson 3,
     * which refuses it, this holds only while tolerant() sets that switch itself.
     */
    @Test
    void tolerantIgnoresTextAfterTheValue() throws Exception {
        assertThat(TOLERANT.readValue("{\"a\":\"x\",\"n\":1} x", Rec.class)).isEqualTo(new Rec("x", 1));
    }

    // ── the rule held in one place ───────────────────────────────────────────────────────────────

    private static final Pattern BUILDS_A_MAPPER = Pattern.compile(
        "new\\s+ObjectMapper\\s*\\(|new\\s+JsonMapper\\s*\\(|JsonMapper\\s*\\.\\s*builder\\s*\\(");

    private static final String MAPPERS = "lumnik-common/src/main/java/io/lumnik/common/json/Mappers.java";

    /** Who may build a JSON mapper without {@link Mappers}, and why, by path from the reactor's root. */
    private static final Map<String, String> EXEMPT = Map.of(
        MAPPERS, "the one place the rules are stated",
        "lumnik-hub/src/main/java/io/lumnik/hub/export/DecisionSnapshotReader.java",
        "its own rules (keys sorted, exact decimals), same bytes on Jackson 2 and 3");

    /**
     * #2498: no other main source of the reactor builds a JSON mapper. One that did would take Jackson's defaults,
     * which Jackson 3 changes, at one site only.
     */
    @Test
    void noOtherMainSourceOfTheReactorBuildsAJsonMapper() throws IOException {
        assertThat(mainSourcesMatching(BUILDS_A_MAPPER, EXEMPT.keySet())).as("build JSON mappers through Mappers")
            .isEmpty();
    }

    /** The guard is not blind: its pattern sees every way the reactor built one. */
    @Test
    void theGuardSeesEachWayToBuildAMapper() {
        for (String line : List.of("new ObjectMapper()", "new ObjectMapper(JsonFactory.builder().build())",
            "new JsonMapper()", "JsonMapper.builder()")) {
            assertThat(BUILDS_A_MAPPER.matcher(line).find()).as(line).isTrue();
        }
        assertThat(BUILDS_A_MAPPER.matcher("Mappers.reading().build()").find()).isFalse();
        assertThat(BUILDS_A_MAPPER.matcher("YAMLMapper.builder()").find()).isFalse();
    }

    /**
     * #2613: the twenty switches {@code quarkus update} deletes where a call sets them to their Jackson 3 default
     * (quarkus-update-recipes 1.16.3, {@code jackson-2-3.yml}, {@code RemoveRedundantFeatureFlags}). On the day,
     * compare with the recipes release the rewrite runs: a switch it adds belongs here.
     */
    private static final List<String> SWITCHES = List.of("FAIL_ON_UNKNOWN_PROPERTIES", "FAIL_ON_NULL_FOR_PRIMITIVES",
        "FAIL_ON_TRAILING_TOKENS", "READ_ENUMS_USING_TO_STRING", "WRITE_ENUMS_USING_TO_STRING",
        "WRITE_DATES_AS_TIMESTAMPS", "WRITE_DURATIONS_AS_TIMESTAMPS", "FAIL_ON_EMPTY_BEANS",
        "SORT_PROPERTIES_ALPHABETICALLY", "ALLOW_FINAL_FIELDS_AS_MUTATORS", "DEFAULT_VIEW_INCLUSION",
        "USE_GETTERS_AS_SETTERS", "UNWRAP_ROOT_OBJECT_NODE", "WRITE_NULLS_AS_XSI_NIL", "AUTO_DETECT_XSI_TYPE",
        "WRITE_XML_SCHEMA_CONFORMING_FLOATS", "DECODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING",
        "READ_UNDEFINED_AS_EMBEDDED_OBJECT", "READ_SIMPLE_VALUE_AS_EMBEDDED_OBJECT",
        "ENCODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING");

    /** An {@code enable}, {@code disable} or {@code configure} naming one of {@link #SWITCHES}, in any argument. */
    private static final Pattern SETS_A_SWITCH_THE_REWRITE_DELETES = Pattern.compile(
        "\\.\\s*(?:enable|disable|configure)\\s*\\([^)]*\\b(?:" + String.join("|", SWITCHES) + ")\\b");

    /**
     * #2613: no main source but {@link Mappers} sets a switch the Jackson 3 rewrite deletes. Set on a Mappers builder
     * to reverse its choice, it would be deleted, and the builder's choice would stay.
     */
    @Test
    void noMainSourceButMappersSetsASwitchTheRewriteDeletes() throws IOException {
        assertThat(SWITCHES).hasSize(20).doesNotHaveDuplicates();
        assertThat(mainSourcesMatching(SETS_A_SWITCH_THE_REWRITE_DELETES, Set.of(MAPPERS)))
            .as("ask Mappers for the builder that has the choice (reading(), tolerant(), strict()), or say a date's"
                + " form on its field (@JsonFormat(shape = STRING))").isEmpty();
    }

    /** The guard is not blind: it sees each call the rewrite deletes, and leaves the calls it keeps. */
    @Test
    void theSwitchGuardSeesEachCallTheRewriteDeletes() {
        for (String call : List.of(".enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)",
            ".disable(FAIL_ON_UNKNOWN_PROPERTIES)", ".configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)",
            ".disable(SerializationFeature.INDENT_OUTPUT, SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)",
            ". disable ( MapperFeature.SORT_PROPERTIES_ALPHABETICALLY )")) {
            assertThat(SETS_A_SWITCH_THE_REWRITE_DELETES.matcher(call).find()).as(call).isTrue();
        }
        for (String call : List.of(".with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)",
            ".enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)",
            ".enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)")) {
            assertThat(SETS_A_SWITCH_THE_REWRITE_DELETES.matcher(call).find()).as(call).isFalse();
        }
    }

    /** A module the root pom declares. */
    private static final Pattern MODULE = Pattern.compile("<module>([^<]+)</module>");

    /**
     * Every main source of the reactor, by its path from the root, whose code (comments and imports out) matches. Not
     * blind, in either edition (#2650): it sweeps every module the root pom declares, which a count of modules could
     * not prove in both, and it finds each exempt source matching.
     */
    private static List<String> mainSourcesMatching(Pattern pattern, Set<String> exempt) throws IOException {
        Path root = SourceTree.reactorRoot();
        List<Path> sources = SourceTree.reactorMainRoots();
        assertThat(MODULE.matcher(Files.readString(root.resolve("pom.xml"))).results()
            .map(m -> root.resolve(m.group(1)).resolve("src/main/java")).filter(Files::isDirectory).toList())
            .as("the main sources of the modules the root pom declares").isNotEmpty().isSubsetOf(sources);
        List<String> found = new ArrayList<>();
        List<String> exemptFound = new ArrayList<>();
        for (Path src : sources) {
            try (Stream<Path> files = Files.walk(src)) {
                for (Path p : files.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                    String path = root.relativize(p).toString().replace(File.separatorChar, '/');
                    if (pattern.matcher(SourceTree.code(Files.readString(p))).find()) {
                        (exempt.contains(path) ? exemptFound : found).add(path);
                    }
                }
            }
        }
        assertThat(exemptFound).as("the exempt sources, each found doing what it is exempt for (also found: %s)", found)
            .containsExactlyInAnyOrderElementsOf(exempt);
        return found;
    }
}
