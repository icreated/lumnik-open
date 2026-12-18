package io.lumnik.hub.lux;

import io.lumnik.hub.lux.VitalManifest.Direction;

import java.math.BigDecimal;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VitalManifestParserTest {

    private static final VitalManifestParser PARSER = VitalManifestParser.INSTANCE;

    private static final String SPEC_EXAMPLE = """
        apiVersion: apps.lumnik.io/v1
        kind: Vital
        metadata:
          name: overdue-share
        spec:
          metric: overdue_share
          measure: share
          owner: Credit management
          above:
            watch: 0.05
            critical: 0.10
        """;

    /** A valid manifest with the given lines replacing the header and the spec's body. */
    private static String yaml(String header, String specBody) {
        return header + "spec:\n" + specBody.indent(2);
    }

    private static final String HEADER = """
        apiVersion: apps.lumnik.io/v1
        kind: Vital
        metadata:
          name: overdue-share
        """;

    private static String withSpec(String specBody) {
        return yaml(HEADER, specBody);
    }

    private static String rule(String ruleBlock) {
        return withSpec("metric: overdue_share\nmeasure: share\n" + ruleBlock);
    }

    @Test
    void parsesTheSpecExample() {
        VitalManifest v = PARSER.parse(SPEC_EXAMPLE);

        assertThat(v.name()).isEqualTo("overdue-share");
        assertThat(v.metric()).isEqualTo("overdue_share");
        assertThat(v.measure()).isEqualTo("share");
        assertThat(v.direction()).isEqualTo(Direction.ABOVE);
        assertThat(v.watch()).isEqualByComparingTo("0.05");
        assertThat(v.critical()).isEqualByComparingTo("0.10");
        assertThat(v.owner()).isEqualTo("Credit management");
    }

    /** #2476: the unit the thresholds are written in, kept as written; absent, none. */
    @Test
    void aUnitIsKeptAsWritten() {
        assertThat(PARSER.parse(rule("unit: m3/h\nabove: {watch: 1, critical: 2}")).unit()).isEqualTo("m3/h");
        assertThat(PARSER.parse(SPEC_EXAMPLE).unit()).isNull();
    }

    /** A unit has a measure's shape: not blank, not padded, a text, at most 16 characters. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        'unit: ""'                  | spec.unit
        'unit: "  "'                | spec.unit
        'unit: " kg"'               | spec.unit
        'unit: 12'                  | spec.unit
        'unit: [kg]'                | spec.unit
        'unit: abcdefghijklmnopq'   | spec.unit is longer than 16 characters
        """)
    void aUnitOfAnotherShapeIsRefused(String line, String message) {
        assertThatThrownBy(() -> PARSER.parse(rule(line + "\nabove: {watch: 1, critical: 2}")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith(message);
    }

    /** #2489 review: a unit read per row is VitalFit's to judge — a vital stored with one still reads. */
    @Test
    void aUnitReadPerRowReads() {
        assertThat(PARSER.parse(rule("unit: \"{stock_unit}\"\nabove: {watch: 1, critical: 2}")).unit())
            .isEqualTo("{stock_unit}");
    }

    @Test
    void belowIsTheOtherDirection() {
        VitalManifest v = PARSER.parse(rule("below: {watch: 10, critical: 5}"));

        assertThat(v.direction()).isEqualTo(Direction.BELOW);
        assertThat(v.watch()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(v.critical()).isEqualByComparingTo("5");
        assertThat(v.owner()).isNull();
    }

    static Stream<Arguments> wrongEnvelopes() {
        String spec = "spec:\n  metric: m\n  measure: s\n  above: {watch: 1, critical: 2}\n";
        return Stream.of(
            Arguments.of("kind: Vital\nmetadata: {name: a}\n" + spec, "apiVersion"),
            Arguments.of("apiVersion: apps.lumnik.io/v2\nkind: Vital\nmetadata: {name: a}\n" + spec, "apiVersion"),
            Arguments.of("apiVersion: apps.lumnik.io/v1\nkind: Metric\nmetadata: {name: a}\n" + spec, "kind"),
            Arguments.of("apiVersion: apps.lumnik.io/v1\nmetadata: {name: a}\n" + spec, "kind"),
            Arguments.of("apiVersion: apps.lumnik.io/v1\nkind: Vital\n" + spec, "metadata.name"),
            Arguments.of("apiVersion: apps.lumnik.io/v1\nkind: Vital\nmetadata: {name: a}\n", "spec"));
    }

    @ParameterizedTest
    @MethodSource("wrongEnvelopes")
    void refusesAMissingOrWrongEnvelope(String yaml, String field) {
        assertThatThrownBy(() -> PARSER.parse(yaml))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(field);
    }

    @ParameterizedTest
    @MethodSource("malformedNames")
    void refusesMalformedNames(String name) {
        assertThatThrownBy(() -> VitalName.check(name, "metadata.name"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metadata.name");
    }

    static Stream<String> malformedNames() {
        return Stream.of(null, "", "   ", " x ", "X", "1a", "a_b", "a".repeat(64));
    }

    @Test
    void acceptsTheLongestName() {
        assertThat(VitalName.check("a".repeat(63), "metadata.name")).hasSize(63);
    }

    @Test
    void refusesBothOrNeitherDirection() {
        assertThatThrownBy(() -> PARSER.parse(rule("above: {watch: 1, critical: 2}\nbelow: {watch: 2, critical: 1}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.above");
        assertThatThrownBy(() -> PARSER.parse(rule("")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec declares neither");
    }

    static Stream<Arguments> nonNumericThresholds() {
        return Stream.of(
            Arguments.of("above: {watch: \"0.05\", critical: 0.1}", "spec.above.watch", "0.05"),
            Arguments.of("above: {watch: true, critical: 0.1}", "spec.above.watch", "true"),
            Arguments.of("above: {watch: 0.05}", "spec.above.critical", "zzz"),
            Arguments.of("above: {watch: 0.05, critical: \"x\"}", "spec.above.critical", "\"x\""),
            Arguments.of("below: {critical: 1}", "spec.below.watch", "zzz"));
    }

    @ParameterizedTest
    @MethodSource("nonNumericThresholds")
    void refusesNonNumericThresholds(String block, String field, String value) {
        assertThatThrownBy(() -> PARSER.parse(rule(block)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(field)
            .message().doesNotContain(value);
    }

    /** A threshold is the integrator's decimal, digit for digit and scale for scale: never read through a double. */
    @Test
    void keepsTheIntegratorsDecimalExactly() {
        VitalManifest v = PARSER.parse(rule("above: {watch: 0.0005, critical: 12345678901234567.25}"));

        assertThat(v.watch()).isEqualTo(new BigDecimal("0.0005"));
        assertThat(v.critical()).isEqualTo(new BigDecimal("12345678901234567.25"));
        assertThat(PARSER.parse(rule("above: {watch: 0.10, critical: 1.50}")).watch()).isEqualTo(new BigDecimal("0.10"));
    }

    /**
     * An exponent bomb (#1090): kept exact, {@code 1e-999999999} would hold a billion fraction digits for whatever
     * renders it plainly. A threshold has at most 64 digits on each side of the decimal point; the refusal names the
     * field, never the value.
     */
    @ParameterizedTest
    @ValueSource(strings = {"1e-999999999", "1e999999999", "1e-65", "1e64",
        "10000000000000000000000000000000000000000000000000000000000000000"})
    void refusesAThresholdOutOfRange(String number) {
        assertThatThrownBy(() -> PARSER.parse(rule("above: {watch: " + number + ", critical: 2}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.above.watch is out of range: at most 64 digits on each side of the decimal point");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e-64", "1e63", "9999999999999999999999999999999999999999999999999999999999999999"})
    void acceptsAThresholdAtTheBound(String number) {
        assertThat(PARSER.parse(rule("below: {watch: " + number + ", critical: -1}")).watch())
            .isEqualByComparingTo(new BigDecimal(number));
    }

    /** An infinity is no threshold: Jackson refuses it while reading the tree, as .nan. */
    @ParameterizedTest
    @ValueSource(strings = {".inf", "-.inf"})
    void refusesAnInfiniteThresholdAtRead(String infinity) {
        assertThatThrownBy(() -> PARSER.parse(rule("above: {watch: 0.05, critical: " + infinity + "}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("invalid kind:Vital manifest");
    }

    /** Jackson refuses .nan while reading the tree, before any field is judged: the shared door wrapper speaks. */
    @Test
    void refusesNotANumberAtRead() {
        assertThatThrownBy(() -> PARSER.parse(rule("above: {watch: .nan, critical: 0.1}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("invalid kind:Vital manifest");
    }

    @ParameterizedTest
    @ValueSource(strings = {"above: {watch: 0.10, critical: 0.10}", "above: {watch: 0.2, critical: 0.1}",
        "below: {watch: 5, critical: 10}", "below: {watch: 5, critical: 5}"})
    void refusesAnUnreachableWatch(String block) {
        String path = block.startsWith("above") ? "spec.above" : "spec.below";

        assertThatThrownBy(() -> PARSER.parse(rule(block)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(path + ": critical must be past watch");
    }

    static Stream<Arguments> badTexts() {
        Stream.Builder<Arguments> out = Stream.builder();
        for (String field : new String[] {"owner", "measure"})
            for (String value : new String[] {"", "   ", " x "})
                out.add(Arguments.of(field, value));
        out.add(Arguments.of("owner", "o".repeat(81)));
        return out.build();
    }

    @ParameterizedTest
    @MethodSource("badTexts")
    void refusesABlankOrPaddedOwnerOrMeasure(String field, String value) {
        String yaml = withSpec("metric: overdue_share\nmeasure: " + ("measure".equals(field) ? quote(value) : "share")
            + "\nowner: " + ("owner".equals(field) ? quote(value) : "ok")
            + "\nabove: {watch: 1, critical: 2}");

        assertThatThrownBy(() -> PARSER.parse(yaml))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec." + field)
            .message().doesNotContain(value.isBlank() ? "\u0000" : value.strip());
    }

    @Test
    void acceptsAnOwnerOfEightyCharacters() {
        VitalManifest v = PARSER.parse(rule("owner: " + "o".repeat(80) + "\nabove: {watch: 1, critical: 2}"));

        assertThat(v.owner()).hasSize(80);
    }

    @Test
    void refusesANonStringOwner() {
        assertThatThrownBy(() -> PARSER.parse(rule("owner: 12\nabove: {watch: 1, critical: 2}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.owner");
    }

    @Test
    void refusesAMalformedMetricName() {
        String yaml = withSpec("metric: \"Bad Name\"\nmeasure: share\nabove: {watch: 1, critical: 2}");

        assertThatThrownBy(() -> PARSER.parse(yaml))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.metric")
            .message().doesNotContain("Bad Name");
    }

    @Test
    void refusesAMissingMetricOrMeasure() {
        assertThatThrownBy(() -> PARSER.parse(withSpec("measure: share\nabove: {watch: 1, critical: 2}")))
            .hasMessage("spec.metric is required");
        assertThatThrownBy(() -> PARSER.parse(withSpec("metric: m\nabove: {watch: 1, critical: 2}")))
            .hasMessage("spec.measure is required");
    }

    @Test
    void unknownKeysAreListed() {
        var root = PARSER.readTree(rule("colour: red\nabove: {watch: 1, critical: 2}"));

        assertThat(PARSER.unknownKeys(root)).containsExactly("spec.colour");
        assertThat(PARSER.unknownKeys(PARSER.readTree(SPEC_EXAMPLE))).isEmpty();
    }

    @Test
    void honoredSurfaceNamesTheDeclaredKeys() {
        assertThat(VitalManifestParser.honoredSurface())
            .contains("spec {above, below, measure, metric, owner, unit}", "spec.above {critical, watch}",
                "spec.below {critical, watch}")
            .doesNotContain("colour");
    }

    private static String quote(String value) {
        return "\"" + value + "\"";
    }
}
