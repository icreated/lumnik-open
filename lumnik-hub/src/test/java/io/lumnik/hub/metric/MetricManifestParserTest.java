package io.lumnik.hub.metric;

import io.lumnik.hub.metric.AcrossMeasure.Axis;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.Measure.Aggregate;
import io.lumnik.hub.metric.Measure.CountColumn;
import io.lumnik.hub.metric.Measure.CountDistinct;
import io.lumnik.hub.metric.Measure.CountRows;
import io.lumnik.hub.metric.Measure.Filtered;
import io.lumnik.hub.metric.Measure.Formula;
import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

class MetricManifestParserTest {

    private final MetricManifestParser parser = new MetricManifestParser();

    private static final String SPEC_EXAMPLE = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: open_orders
        spec:
          scope: desk
          title: Commandes en cours
          description: Ce que le desk doit encore livrer.
          source:
            entity: AcmeOrder
          where:
            - status~cours
          by: [segment]
          measures:
            open_amount:   { sum: amount, unit: EUR }
            open_orders:   { count: rows }
            avg_basket:    { formula: open_amount / open_orders, unit: EUR }
        """;

    /** A valid manifest with the given lines substituted into the spec; {@code null} drops a line. */
    private static String yaml(String name, String scope, String title, String description, String entity,
                               String by, String measures) {
        StringBuilder b = new StringBuilder("apiVersion: apps.lumnik.io/v1\nkind: Metric\nmetadata:\n  name: ")
            .append(name).append("\nspec:\n  scope: ").append(scope).append("\n  title: ").append(title).append('\n');
        if (description != null) b.append("  description: ").append(description).append('\n');
        b.append("  source:\n    entity: ").append(entity).append('\n');
        if (by != null) b.append("  by: ").append(by).append('\n');
        b.append("  measures:\n").append(measures).append('\n');
        return b.toString();
    }

    private static final String ONE_MEASURE = "    n: { count: rows }";

    private static String withMeasures(String measures) {
        return yaml("m", "desk", "T", null, "E", null, measures);
    }

    private static String withBy(String by) {
        return yaml("m", "desk", "T", null, "E", by, ONE_MEASURE);
    }

    private void refused(String yaml, String... fragments) {
        assertThatThrownBy(() -> parser.parse(yaml)).isInstanceOf(IllegalArgumentException.class)
            .satisfies(e -> assertThat(e.getMessage()).contains(fragments));
    }

    @Test
    void parsesTheSpecExample() {
        MetricManifest m = parser.parse(SPEC_EXAMPLE);
        assertThat(m.name()).isEqualTo("open_orders");
        assertThat(m.scope()).isEqualTo("desk");
        assertThat(m.title()).isEqualTo("Commandes en cours");
        assertThat(m.description()).isEqualTo("Ce que le desk doit encore livrer.");
        assertThat(m.entity()).isEqualTo("AcmeOrder");
        assertThat(m.where()).containsExactly(ViewFilter.parse("status~cours"));
        assertThat(m.by()).containsExactly("segment");
        assertThat(m.grain()).isNull();
        assertThat(m.measures().keySet()).containsExactly("open_amount", "open_orders", "avg_basket");
        assertThat(m.measures().get("open_amount")).isEqualTo(new Aggregate("sum", new Column("amount"), "EUR"));
        assertThat(m.measures().get("open_orders")).isEqualTo(new CountRows());
        assertThat(m.measures().get("avg_basket")).isEqualTo(new Formula(
            new Binary('/', new MeasureRef("open_amount"), new MeasureRef("open_orders")), "EUR"));
    }

    @Test
    void parsesEveryMeasureFormAndTheGrain() {
        MetricManifest m = parser.parse(yaml("m", "desk", "T", null, "E", "[segment, {month: ordered_on}, city]", """
                a: { count: rows }
                b: { count: customer }
                c: { count_distinct: customer }
                d: { avg: qty * price, unit: EUR }
                e: { min: ordered_on }
                f: { max: amount, unit: EUR }
            """));
        assertThat(m.by()).containsExactly("segment", "city");
        assertThat(m.grain()).isEqualTo(new Grain("month", "ordered_on"));
        assertThat(m.measures().get("b")).isEqualTo(new CountColumn("customer"));
        assertThat(m.measures().get("c")).isEqualTo(new CountDistinct("customer"));
        assertThat(m.measures().get("d")).isInstanceOf(Aggregate.class);
        assertThat(m.measures().get("e")).isEqualTo(new Aggregate("min", new Column("ordered_on"), null));
        assertThat(((Aggregate) m.measures().get("f")).unit()).isEqualTo("EUR");
    }

    @Test
    void aBareMapIsAOneEntryList() {
        MetricManifest m = parser.parse(withBy("{ month: ordered_on }"));
        assertThat(m.by()).isEmpty();
        assertThat(m.grain()).isEqualTo(new Grain("month", "ordered_on"));
    }

    @Test
    void measureUnitIsNullForCountsAndNeverBlank() {
        assertThat(parser.parse(withMeasures(ONE_MEASURE)).measures().get("n")).isEqualTo(new CountRows());
    }

    @Test
    void refusesWrongApiVersionAndKind() {
        refused(SPEC_EXAMPLE.replace("apps.lumnik.io/v1", "apps.lumnik.io/v2"), "apiVersion");
        refused(SPEC_EXAMPLE.replace("apiVersion: apps.lumnik.io/v1\n", ""), "apiVersion");
        refused(SPEC_EXAMPLE.replace("kind: Metric", "kind: View"), "Metric");
    }

    static Stream<String> badNames() {
        return Stream.of("Open-Orders", "9x", "_x", "Open", "a b", "x".repeat(41), "apply");
    }

    static Stream<String> badMeasureNames() {
        return Stream.of("Open", "_x", "a-b", "a b", "x".repeat(64));
    }

    @ParameterizedTest
    @MethodSource("badNames")
    void refusesNamePattern(String name) {
        refused(yaml(name, "desk", "T", null, "E", null, ONE_MEASURE), "metadata.name");
    }

    /** The rule of a path's name too, refused under the path's own field. */
    @ParameterizedTest
    @MethodSource("badNames")
    void refusesNamePatternUnderTheFieldItIsGiven(String name) {
        assertThatThrownBy(() -> MetricManifestParser.metricName(name, "name"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageMatching("name[: ].*");
    }

    /** The one name the shape allows and the doors do not: the refusal says why. */
    @Test
    void theNameApplyIsReservedAndSaysWhy() {
        assertThatThrownBy(() -> parser.parse(yaml("apply", "desk", "T", null, "E", null, ONE_MEASURE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metadata.name: 'apply' is reserved (it is the apply door's own path)");
    }

    @Test
    void acceptsFortyCharacterName() {
        assertThat(parser.parse(yaml("x".repeat(40), "desk", "T", null, "E", null, ONE_MEASURE)).name()).hasSize(40);
    }

    @Test
    void refusesNoMeasure() {
        refused(withMeasures("    {}").replace("measures:\n    {}", "measures: {}"), "spec.measures");
        refused(SPEC_EXAMPLE.replaceAll("(?s)  measures:.*", ""), "spec.measures");
    }

    /** A scalar is a wrong mapping, not a missing one: its size is 0, and it is refused as what it is. */
    @ParameterizedTest
    @ValueSource(strings = {"foo", "5", "[]", "[{ n: { count: rows } }]"})
    void refusesMeasuresThatAreNotAMapping(String measures) {
        refused(SPEC_EXAMPLE.replaceAll("(?s)  measures:.*", "  measures: " + measures + "\n"),
            "spec.measures must be a mapping of name to measure");
    }

    @Test
    void refusesSeventeenMeasures() {
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 17; i++) many.append("    m").append(i).append(": { count: rows }\n");
        refused(withMeasures(many.toString()), "spec.measures", "16");
        assertThat(parser.parse(withMeasures(many.toString().replace("    m16: { count: rows }\n", ""))).measures())
            .hasSize(16);
    }

    @Test
    void refusesFourByColumns() {
        refused(withBy("[a, b, c, d]"), "spec.by", "3");
    }

    @Test
    void refusesTwoGrains() {
        refused(withBy("[{month: a}, {year: b}]"), "spec.by", "one");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{hour: a}", "{month: a, year: b}", "[{}]", "{month: 5}", "month", "[[a]]", "[{month: \" a\"}]"})
    void refusesMalformedBy(String by) {
        refused(withBy(by), "spec.by");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sum: a", "avg: a", "formula: a", "min: a * b", "max: a + 1", "sum: a, unit: \"  \""})
    void unitRequiredOnSumAvgFormula(String body) {
        refused(withMeasures("    n: { " + body + " }"), "spec.measures.n", "unit");
    }

    @ParameterizedTest
    @ValueSource(strings = {"count: rows, unit: EUR", "count: a, unit: EUR", "count_distinct: a, unit: EUR",
        "count: rows, unit: \"\"", "count: rows, unit: \"  \""})
    void unitRefusedOnCounts(String body) {
        refused(withMeasures("    n: { " + body + " }"), "spec.measures.n", "unit");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{ }", "{ unit: EUR }", "{ sum: a, count: rows, unit: EUR }", "{ median: a }",
        "{ sum: a, unit: EUR, extra: 1 }", "5", "{ count: 5 }", "{ count: null }", "{ sum: [a], unit: EUR }"})
    void refusesMalformedMeasure(String body) {
        refused(withMeasures("    n: " + body), "spec.measures.n");
    }

    @ParameterizedTest
    @MethodSource("badMeasureNames")
    void refusesBadMeasureNames(String name) {
        refused(withMeasures("    \"" + name + "\": { count: rows }"), "spec.measures");
    }

    @Test
    void measureExpressionErrorsNameTheMeasure() {
        refused(withMeasures("    n: { sum: \"a +\", unit: EUR }"), "spec.measures.n.sum");
        refused(withMeasures("    n: { formula: \"sqrt(a)\", unit: EUR }"), "spec.measures.n.formula", "sqrt");
    }

    @Test
    void refusesUnknownKey() {
        String bad = SPEC_EXAMPLE.replace("  title:", "  titel:");
        assertThat(parser.unknownKeys(bad)).containsExactly("spec.titel");
        assertThat(parser.unknownKeys(SPEC_EXAMPLE)).isEmpty();
        assertThat(parser.unknownKeys(SPEC_EXAMPLE.replace("entity:", "entty:"))).containsExactly("spec.source.entty");
        assertThat(MetricManifestParser.honoredSurface()).contains("measures", "source", "apiVersion");
    }

    @Test
    void aMeasureCarriesItsOwnWhere() {
        MetricManifest m = parser.parse(withMeasures("""
                factures:  { count: rows }
                a_l_heure: { count: rows, where: [jours_retard<=10] }
                en_retard: { sum: montant, unit: EUR, where: [jours_retard>10, " statut=payee "] }
                premiere:  { min: paye_le, where: [jours_retard<=10] }
            """));
        assertThat(m.measures().get("factures")).isEqualTo(new CountRows());
        assertThat(m.measures().get("a_l_heure"))
            .isEqualTo(new Filtered(new CountRows(), List.of(ViewFilter.parse("jours_retard<=10"))));
        assertThat(m.measures().get("en_retard")).isEqualTo(new Filtered(
            new Aggregate("sum", new Column("montant"), "EUR"),
            List.of(ViewFilter.parse("jours_retard>10"), ViewFilter.parse("statut=payee"))));
        assertThat(m.measures().get("premiere"))
            .isEqualTo(new Filtered(new Aggregate("min", new Column("paye_le"), null),
                List.of(ViewFilter.parse("jours_retard<=10"))));
    }

    @Test
    void refusesAMeasureWhereThatIsNotAListOfFilters() {
        refused(withMeasures("    n: { formula: a / b, unit: \"%\", where: [x>1] }"),
            "spec.measures.n", "a formula takes no where");
        refused(withMeasures("    n: { count: rows, where: [] }"), "spec.measures.n.where", "at least one filter");
        refused(withMeasures("    n: { count: rows, where: x>1 }"), "spec.measures.n.where", "list of filters");
        refused(withMeasures("    n: { count: rows, where: [x>1, nonsense] }"), "spec.measures.n.where[1]");
        refused(withMeasures("    n: { count: rows, where: [\"  \"] }"), "spec.measures.n.where[0]");
        refused(withMeasures("    n: { count: rows, where: [5] }"), "spec.measures.n.where[0]");
        refused(withMeasures("    n: { where: [x>1] }"), "spec.measures.n", "declares no function");
    }

    /** A formula or a filtered measure is not a {@code Measure.Plain}: filtering one does not compile. */
    @Test
    void aFilteredMeasureHasAMeasureAndAFilter() {
        List<ViewFilter> where = List.of(ViewFilter.parse("x>1"));
        assertThatThrownBy(() -> new Filtered(new CountRows(), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Filtered(new CountRows(), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Filtered(null, where)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesWhereThatDoesNotParseNamingItsIndex() {
        refused(SPEC_EXAMPLE.replace("- status~cours", "- status~cours\n    - nonsense"), "spec.where[1]");
        refused(SPEC_EXAMPLE.replace("- status~cours", "- status~cours\n    - \"  \""), "spec.where[1]");
        refused(SPEC_EXAMPLE.replace("- status~cours", "- 5"), "spec.where[0]");
        refused(SPEC_EXAMPLE.replace("where:\n    - status~cours", "where: status~cours"), "spec.where");
    }

    static Stream<Arguments> blankAndPadded() {
        List<String> bad = List.of("null", "\"\"", "\"  \"", "\"   \"", "\" desk \"");
        List<String> fields = List.of("metadata.name", "spec.scope", "spec.source.entity", "measure name",
            "by entry", "grain column", "count column", "count_distinct column", "aggregate expression",
            "formula expression", "spec.title", "unit");
        return fields.stream().flatMap(f -> bad.stream().map(b -> Arguments.of(f, b)));
    }

    private static String forField(String field, String v) {
        return switch (field) {
            case "metadata.name" -> yaml(v, "desk", "T", null, "E", null, ONE_MEASURE);
            case "spec.scope" -> yaml("m", v, "T", null, "E", null, ONE_MEASURE);
            case "spec.source.entity" -> yaml("m", "desk", "T", null, v, null, ONE_MEASURE);
            case "spec.title" -> yaml("m", "desk", v, null, "E", null, ONE_MEASURE);
            case "unit" -> withMeasures("    n: { sum: a, unit: " + v + " }");
            case "measure name" -> withMeasures("    " + v + ": { count: rows }");
            case "by entry" -> withBy("[" + v + "]");
            case "grain column" -> withBy("[{month: " + v + "}]");
            case "count column" -> withMeasures("    n: { count: " + v + " }");
            case "count_distinct column" -> withMeasures("    n: { count_distinct: " + v + " }");
            case "aggregate expression" -> withMeasures("    n: { sum: " + v + ", unit: EUR }");
            default -> withMeasures("    n: { formula: " + v + ", unit: EUR }");
        };
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("blankAndPadded")
    void blankAndPaddedStringsAreRefusedNamingTheField(String field, String value) {
        // A padded identifier is refused, never stripped; free text is stripped (paddedFreeTextIsStripped). YAML cannot
        // spell a null measure-name key.
        if (field.equals("measure name") && value.equals("null")) return;
        boolean free = field.endsWith("expression") || field.equals("spec.title") || field.equals("unit");
        if (free && value.contains("desk")) return;
        String path = switch (field) {
            case "measure name" -> "spec.measures";
            case "by entry", "grain column" -> "spec.by";
            case "count column", "count_distinct column" -> "spec.measures.n";
            case "aggregate expression" -> "spec.measures.n.sum";
            case "formula expression" -> "spec.measures.n.formula";
            case "unit" -> "spec.measures.n.unit";
            default -> field;
        };
        refused(forField(field, value), path);
    }

    @Test
    void titleIsStrippedAndDescriptionBlankIsAbsent() {
        assertThat(parser.parse(yaml("m", "desk", "\" Orders \"", "\" About \"", "E", null, ONE_MEASURE)))
            .satisfies(m -> {
                assertThat(m.title()).isEqualTo("Orders");
                assertThat(m.description()).isEqualTo("About");
            });
        for (String blank : List.of("null", "\"\"", "\"   \"")) {
            assertThat(parser.parse(yaml("m", "desk", "T", blank, "E", null, ONE_MEASURE)).description()).isNull();
        }
        assertThat(parser.parse(yaml("m", "desk", "T", null, "E", null, ONE_MEASURE)).description()).isNull();
    }

    @Test
    void paddedFreeTextIsStripped() {
        assertThat(parser.parse(withMeasures("    n: { sum: a, unit: \" EUR \" }")).measures().get("n"))
            .isEqualTo(new Aggregate("sum", new Column("a"), "EUR"));
        assertThat(parser.parse(withMeasures("    n: { sum: \" a \", unit: EUR }")).measures().get("n"))
            .isEqualTo(new Aggregate("sum", new Column("a"), "EUR"));
        assertThat(parser.parse(SPEC_EXAMPLE.replace("- status~cours", "- \" status~cours \"")).where())
            .containsExactly(ViewFilter.parse("status~cours"));
    }

    /** YAML reads {@code unit: 100} as a number: refused as what it is, with the gesture that fixes it. */
    @ParameterizedTest
    @ValueSource(strings = {"100", "true", "1.5"})
    void aUnitThatIsNotTextAsksForQuotes(String unit) {
        refused(withMeasures("    n: { sum: a, unit: " + unit + " }"), "spec.measures.n.unit must be a string (quote it)");
        assertThat(parser.parse(withMeasures("    n: { sum: a, unit: \"100\" }")).measures().get("n"))
            .isEqualTo(new Aggregate("sum", new Column("a"), "100"));
    }

    /** A list or a mapping is no scalar to quote: it is not one unit. */
    @ParameterizedTest
    @ValueSource(strings = {"[EUR]", "[]", "{ code: EUR }"})
    void aUnitThatIsAListOrAMappingAsksForOneString(String unit) {
        assertThatThrownBy(() -> parser.parse(withMeasures("    n: { sum: a, unit: " + unit + " }")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.measures.n.unit must be a single string such as EUR");
    }

    @Test
    void refusesALongUnit() {
        refused(withMeasures("    n: { sum: a, unit: " + "x".repeat(17) + " }"), "spec.measures.n", "16");
        assertThat(parser.parse(withMeasures("    n: { sum: a, unit: " + "x".repeat(16) + " }")).measures()).hasSize(1);
    }

    @Test
    void emptyCollections() {
        refused(withMeasures("    {}").replace("measures:\n    {}", "measures: {}"), "spec.measures");
        assertThat(parser.parse(withBy("[]")).by()).isEmpty();
        assertThat(parser.parse(withBy("[]")).grain()).isNull();
        assertThat(parser.parse(SPEC_EXAMPLE.replace("- status~cours", "[]").replace("where:\n    []", "where: []"))
            .where()).isEmpty();
        assertThat(parser.parse(SPEC_EXAMPLE.replace("  where:\n    - status~cours\n", "")).where()).isEmpty();
    }

    /** {@code line} inserted into the spec, before its title. */
    private static String withSpecLine(String line) {
        return withMeasures(ONE_MEASURE).replace("  title:", line + "  title:");
    }

    static Stream<Arguments> materializeValues() {
        return Stream.of(Arguments.of("  materialize: true\n", true), Arguments.of("  materialize: false\n", false),
            Arguments.of("", false),
            // Jackson's YAML reader follows the 1.2 core schema: True/TRUE/False are booleans too (reported, not changed)
            Arguments.of("  materialize: True\n", true), Arguments.of("  materialize: TRUE\n", true),
            Arguments.of("  materialize: False\n", false));
    }

    /** #2156: exactly true or false, false when absent. */
    @ParameterizedTest
    @MethodSource("materializeValues")
    void materializeIsABoolean(String line, boolean expected) {
        assertThat(parser.parse(withSpecLine(line)).materialize()).isEqualTo(expected);
    }

    /** Anything but a YAML boolean is refused by its field, the value never echoed (#1090). */
    @ParameterizedTest
    @ValueSource(strings = {"\"true\"", "1", "null", "\"\"", "\"  true \""})
    void materializeRefusesAnythingButABoolean(String value) {
        assertThatThrownBy(() -> parser.parse(withSpecLine("  materialize: " + value + "\n")))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("spec.materialize must be true or false");
    }

    /** The flag is on the honored surface (#2156): the door no longer refuses it as an unknown key. */
    @Test
    void materializeIsAKnownKeyForTheDoor() {
        assertThat(parser.unknownKeys(withSpecLine("  materialize: true\n"))).isEmpty();
        assertThat(MetricManifestParser.honoredSurface()).contains("materialize");
    }

    /** Only the YAML booleans true and false: every other spelling is refused by its field. */
    @ParameterizedTest
    @ValueSource(strings = {"yes", "no", "on", "[true]", "{}", "\"true\"", "'true'", "\"\"", "\"   \"",
        "\" true\"", "~", "0", "1"})
    void materializeRefusesEveryOtherSpelling(String value) {
        assertThatThrownBy(() -> parser.parse(withSpecLine("  materialize: " + value + "\n")))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("spec.materialize must be true or false");
    }

    /** A key with no value at all is a YAML null: refused as the others. */
    @Test
    void materializeWithNoValueIsRefused() {
        assertThatThrownBy(() -> parser.parse(withSpecLine("  materialize:\n")))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("spec.materialize must be true or false");
    }

    // ── spec.across (#2161) ──────────────────────────────────────────────────────────────────────

    private static final String ACROSS_EXAMPLE = """
          across:
            within: [warehouse]
            weight:    { share: consumption_value }
            position:  { rank: consumption_value }
            abc_class: { preset: abc, of: consumption_value }
        """;

    /** {@code block}: the lines of {@code across:}, at the spec's indentation. */
    private MetricManifest parseAcross(String block) {
        return parser.parse(withSpecLine(block));
    }

    private Across across(String block) {
        return parseAcross(block).across();
    }

    @Test
    void parsesTheSpecAcrossExample() {
        Across a = across(ACROSS_EXAMPLE);
        assertThat(a.within()).containsExactly("warehouse");
        assertThat(a.declared()).isTrue();
        assertThat(a.entries().keySet()).containsExactly("weight", "position", "abc_class");
        assertThat(a.entries().get("weight")).isEqualTo(new Share("consumption_value"));
        assertThat(a.entries().get("position")).isEqualTo(new Rank("consumption_value"));
        assertThat(a.entries().get("abc_class")).isEqualTo(new Cut("consumption_value", Axis.WEIGHT,
            List.of(new BigDecimal("80"), new BigDecimal("95")), List.of("A", "B", "C")));
    }

    @Test
    void aManifestWithoutAcrossDeclaresNone() {
        assertThat(parser.parse(withMeasures(ONE_MEASURE)).across()).isSameAs(Across.NONE);
        assertThat(Across.NONE.declared()).isFalse();
        assertThat(parseAcross("  across:\n").across()).isSameAs(Across.NONE);
    }

    @Test
    void acrossIsOnTheHonoredSurface() {
        assertThat(parser.unknownKeys(withSpecLine(ACROSS_EXAMPLE))).isEmpty();
    }

    @Test
    void aPresetAndItsExplicitFormParseEqual() {
        assertThat(across("  across:\n    c: { preset: abc, of: m }\n"))
            .isEqualTo(across("  across:\n    c: { pareto: m, bounds: [80, 95], labels: [A, B, C] }\n"));
        assertThat(across("  across:\n    c: { preset: abc, of: m, bounds: [70, 90] }\n").entries().get("c"))
            .isEqualTo(new Cut("m", Axis.WEIGHT, List.of(new BigDecimal("70"), new BigDecimal("90")),
                List.of("A", "B", "C")));
        assertThat(across("  across:\n    c: { preset: abc, of: m, bounds: [50], labels: [HEAD, TAIL] }\n")
            .entries().get("c")).isEqualTo(new Cut("m", Axis.WEIGHT, List.of(new BigDecimal("50")),
                List.of("HEAD", "TAIL")));
    }

    /** {@code 80.0} and {@code 80} are one bound, so a preset equals its hand-written form whatever the writing. */
    @Test
    void boundsAreNormalisedWithoutTrailingZeros() {
        assertThat(across("  across:\n    c: { pareto: m, bounds: [80.0, 95], labels: [A, B, C] }\n"))
            .isEqualTo(across("  across:\n    c: { preset: abc, of: m }\n"));
        Cut cut = (Cut) across("  across:\n    c: { pareto: m, bounds: [80.0, 95.00], labels: [A, B, C] }\n")
            .entries().get("c");
        assertThat(cut.bounds().get(0).toPlainString()).isEqualTo("80");
        assertThat(cut.bounds().get(1).toPlainString()).isEqualTo("95");
        assertThat(cut.bounds().get(0)).isEqualTo(new BigDecimal("80"));
    }

    @Test
    void decimalBoundsAreKept() {
        assertThat(((Cut) across("  across:\n    c: { pareto: m, bounds: [79.5], labels: [A, B] }\n").entries()
            .get("c")).bounds()).containsExactly(new BigDecimal("79.5"));
    }

    /**
     * A bound's decimals are bounded before anything renders it: {@code 1E-100000000} is a few bytes and a hundred
     * million zeros once written out plain, so it is refused at its index, its value never in the message. The hub's
     * YAML reads a float as a double, where that value is already 0 (refused as out of range); a record, or a mapper
     * reading floats as decimals, keeps it whole, and {@code 1e-300} reaches the rule through the YAML as it is.
     */
    @Test
    void aBoundTakesAtMostFourDecimals() {
        String at = "spec.across.c.bounds[0]";
        assertThatThrownBy(() -> across("  across:\n    c: { pareto: m, bounds: [1e-100000000], labels: [A, B] }\n"))
            .isInstanceOf(IllegalArgumentException.class)
            .satisfies(e -> assertThat(e.getMessage()).startsWith(at).hasSizeLessThan(160));
        refused(withSpecLine("  across:\n    c: { pareto: m, bounds: [1e-300], labels: [A, B] }\n"), at, "4 decimals");
        refused(withSpecLine("  across:\n    c: { pareto: m, bounds: [80.12345], labels: [A, B] }\n"), at,
            "4 decimals");
        refused(withSpecLine("  across:\n    c: { pareto: m, bounds: [80, 99.00001], labels: [A, B, C] }\n"),
            "spec.across.c.bounds[1]", "4 decimals");
        assertThatThrownBy(() -> new Cut("m", Axis.WEIGHT, List.of(new BigDecimal("1E-100000000")), List.of("A", "B")))
            .isInstanceOf(IllegalArgumentException.class)
            .satisfies(e -> assertThat(e.getMessage()).contains("bounds[0]", "4 decimals").hasSizeLessThan(160));
        String fourDecimals = "  across:\n    c: { pareto: m, bounds: [1E+1, 99.99990], labels: [A, B, C] }\n";
        List<BigDecimal> kept = ((Cut) across(fourDecimals).entries().get("c")).bounds();
        assertThat(kept).extracting(BigDecimal::toPlainString).containsExactly("10", "99.9999");
    }

    private static final String FIVE = "  across:\n    a: {share: m}\n    b: {share: m}\n    c: {share: m}\n"
        + "    d: {share: m}\n    e: {share: m}\n";

    static Stream<Arguments> acrossRefusals() {
        String p = "spec.across";
        return Stream.of(
            Arguments.of("  across: [a]\n", p),
            Arguments.of("  across: 3\n", p),
            Arguments.of("  across: {}\n", p),
            Arguments.of("  across:\n    within: [w]\n", p),
            Arguments.of("  across:\n    within: w\n    a: {share: m}\n", p + ".within"),
            Arguments.of("  across:\n    within: []\n    a: {share: m}\n", p + ".within"),
            Arguments.of("  across:\n    within: [\"\"]\n    a: {share: m}\n", p + ".within[0]"),
            Arguments.of("  across:\n    within: [\"  \"]\n    a: {share: m}\n", p + ".within[0]"),
            Arguments.of("  across:\n    within: [\" w\"]\n    a: {share: m}\n", p + ".within[0]"),
            Arguments.of("  across:\n    within: [w, 3]\n    a: {share: m}\n", p + ".within[1]"),
            Arguments.of("  across:\n    within: [w, w]\n    a: {share: m}\n", p + ".within[1]"),
            // an entry name: the measure-name rule
            Arguments.of("  across:\n    Abc: {share: m}\n", p),
            Arguments.of("  across:\n    \" a\": {share: m}\n", p),
            Arguments.of("  across:\n    \"\": {share: m}\n", p),
            Arguments.of("  across:\n    a: share\n", p + ".a"),
            Arguments.of("  across:\n    a: {}\n", p + ".a"),
            Arguments.of("  across:\n    a: {share: m, rank: m}\n", p + ".a"),
            Arguments.of("  across:\n    a: {share: m, pareto: m, bounds: [80], labels: [A, B]}\n", p + ".a"),
            Arguments.of("  across:\n    a: {preset: abc, of: m, pareto: m}\n", p + ".a"),
            Arguments.of("  across:\n    a: {share: m, bounds: [80]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {rank: m, labels: [A]}\n", p + ".a.labels"),
            Arguments.of("  across:\n    a: {share: m, unit: EUR}\n", p + ".a.unit"),
            Arguments.of("  across:\n    a: {share: m, other: 1}\n", p + ".a.other"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80, 95]}\n", p + ".a.labels"),
            Arguments.of("  across:\n    a: {pareto: m, labels: [A, B, C]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [], labels: [A]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [10, 20, 30, 40, 50, 60, 70, 80, 90, 95],"
                + " labels: [A, B, C, D, E, F, G, H, I, J, K]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [95, 80], labels: [A, B, C]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80, 80], labels: [A, B, C]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [0, 80], labels: [A, B, C]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80, 100], labels: [A, B, C]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [-5, 80], labels: [A, B, C]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [\"80\", \"95\"], labels: [A, B, C]}\n",
                p + ".a.bounds[0]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80, \"80%\"], labels: [A, B, C]}\n",
                p + ".a.bounds[1]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: 80, labels: [A, B]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: A}\n", p + ".a.labels"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80, 95], labels: [A, B]}\n", p + ".a.labels"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [A, B, C]}\n", p + ".a.labels"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [A, A]}\n", p + ".a.labels[1]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [\"Class A\", B]}\n",
                p + ".a.labels[0]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [\"\", B]}\n", p + ".a.labels[0]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [A, 7]}\n", p + ".a.labels[1]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [A, ABCDEFGHIJKLMNOPQ]}\n",
                p + ".a.labels[1]"),
            // blank and padded strings, each string the parser reads
            Arguments.of("  across:\n    a: {preset: \" abc\", of: m}\n", p + ".a.preset"),
            Arguments.of("  across:\n    a: {preset: \"\", of: m}\n", p + ".a.preset"),
            Arguments.of("  across:\n    a: {preset: 3, of: m}\n", p + ".a.preset"),
            Arguments.of("  across:\n    a: {preset: xyz, of: m}\n", p + ".a.preset"),
            Arguments.of("  across:\n    a: {preset: abc, of: m, unit: EUR}\n", p + ".a.unit"),
            Arguments.of("  across:\n    a: {preset: abc}\n", p + ".a.of"),
            Arguments.of("  across:\n    a: {preset: abc, of: \"\"}\n", p + ".a.of"),
            Arguments.of("  across:\n    a: {preset: abc, of: \"   \"}\n", p + ".a.of"),
            Arguments.of("  across:\n    a: {preset: abc, of: \" m \"}\n", p + ".a.of"),
            Arguments.of("  across:\n    a: {preset: abc, of: 3}\n", p + ".a.of"),
            Arguments.of("  across:\n    a: {preset: abc, of: Bad}\n", p + ".a.of"),
            Arguments.of("  across:\n    a: {preset: abc, of: m, bounds: [95, 80]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {preset: abc, of: m, bounds: [80]}\n", p + ".a.labels"),
            Arguments.of("  across:\n    a: {share: \"\"}\n", p + ".a.share"),
            Arguments.of("  across:\n    a: {share: \"   \"}\n", p + ".a.share"),
            Arguments.of("  across:\n    a: {share: \" m \"}\n", p + ".a.share"),
            Arguments.of("  across:\n    a: {share: 3}\n", p + ".a.share"),
            Arguments.of("  across:\n    a: {share:}\n", p + ".a.share"),
            Arguments.of("  across:\n    a: {rank: \"\"}\n", p + ".a.rank"),
            Arguments.of("  across:\n    a: {rank: \"   \"}\n", p + ".a.rank"),
            Arguments.of("  across:\n    a: {rank: \" m \"}\n", p + ".a.rank"),
            Arguments.of("  across:\n    a: {pareto: \"\", bounds: [80], labels: [A, B]}\n", p + ".a.pareto"),
            Arguments.of("  across:\n    a: {pareto: \"   \", bounds: [80], labels: [A, B]}\n", p + ".a.pareto"),
            Arguments.of("  across:\n    a: {pareto: \" m \", bounds: [80], labels: [A, B]}\n", p + ".a.pareto"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [\" A\", B]}\n", p + ".a.labels[0]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [\"   \", B]}\n", p + ".a.labels[0]"),
            Arguments.of("  across:\n    a: {pareto: m, bounds: [80], labels: [A, \"B \"]}\n", p + ".a.labels[1]"),
            // quantile (#2191): pareto's grammar, its own name
            Arguments.of("  across:\n    a: {quantile: m, bounds: [25, 50]}\n", p + ".a.labels"),
            Arguments.of("  across:\n    a: {quantile: m, labels: [Q1, Q2]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {quantile: m, of: m, bounds: [50], labels: [Q1, Q2]}\n", p + ".a.of"),
            Arguments.of("  across:\n    a: {quantile: m, pareto: m, bounds: [50], labels: [Q1, Q2]}\n", p + ".a"),
            Arguments.of("  across:\n    a: {quantile: m, preset: abc, of: m}\n", p + ".a"),
            Arguments.of("  across:\n    a: {quantile: m, bounds: [75, 25], labels: [Q1, Q2, Q3]}\n", p + ".a.bounds"),
            Arguments.of("  across:\n    a: {quantile: m, bounds: [50], labels: [Q1, Q1]}\n", p + ".a.labels[1]"),
            Arguments.of("  across:\n    a: {quantile: \"\", bounds: [50], labels: [Q1, Q2]}\n", p + ".a.quantile"),
            Arguments.of("  across:\n    a: {quantile: \"   \", bounds: [50], labels: [Q1, Q2]}\n", p + ".a.quantile"),
            Arguments.of("  across:\n    a: {quantile: \" m \", bounds: [50], labels: [Q1, Q2]}\n", p + ".a.quantile"),
            Arguments.of("  across:\n    a: {quantile: 3, bounds: [50], labels: [Q1, Q2]}\n", p + ".a.quantile"),
            Arguments.of("  across:\n    a: {quantile: m, bounds: [50], labels: [\" Q1\", Q2]}\n", p + ".a.labels[0]"),
            Arguments.of(FIVE, p));
    }

    /** {@code quantile: m} is a cut by headcount: pareto's bounds and labels, read the same way (#2191). */
    @Test
    void aQuantileIsACutByHeadcount() {
        assertThat(across("  across:\n    q: { quantile: m, bounds: [25, 50.0, 75], labels: [Q1, Q2, Q3, Q4] }\n")
            .entries().get("q"))
            .isEqualTo(new Cut("m", Axis.HEADCOUNT, List.of(new BigDecimal("25"), new BigDecimal("50"),
                new BigDecimal("75")), List.of("Q1", "Q2", "Q3", "Q4")));
        refused(withSpecLine("  across:\n    q: { quantile: m, bounds: [1e-300], labels: [Q1, Q2] }\n"),
            "spec.across.q.bounds[0]", "4 decimals");
    }

    @Test
    void aQuantileNamesItsOwnKeys() {
        refused(withSpecLine("  across:\n    q: { quantile: m, of: m, bounds: [50], labels: [Q1, Q2] }\n"),
            "spec.across.q.of", "is not a key of quantile (quantile, bounds, labels)");
        refused(withSpecLine("  across:\n    q: { quantile: m, pareto: m, bounds: [50], labels: [Q1, Q2] }\n"),
            "spec.across.q", "exactly one of share, rank, pareto, quantile, preset");
        refused(withSpecLine("  across:\n    q: { unit: EUR }\n"),
            "spec.across.q", "none of share, rank, pareto, quantile or preset");
    }

    @ParameterizedTest
    @MethodSource("acrossRefusals")
    void acrossRefusesWhatItCannotRead(String block, String path) {
        assertThatThrownBy(() -> parseAcross(block)).isInstanceOf(IllegalArgumentException.class)
            .satisfies(e -> assertThat(e.getMessage()).startsWith(path));
    }

    @Test
    void anUnknownPresetNamesWhatExists() {
        refused(withSpecLine("  across:\n    a: {preset: xyz, of: m}\n"), "spec.across.a.preset",
            "is not a preset (abc)");
    }

    /** A pareto's unknown key names its keys in their written order, the same order on every boot. */
    @Test
    void anUnknownKeyOfAParetoNamesItsKeysInOrder() {
        refused(withSpecLine("  across:\n    a: {pareto: m, bounds: [80], labels: [A, B], unit: EUR}\n"),
            "spec.across.a.unit is not a key of pareto (pareto, bounds, labels)");
    }

    @Test
    void anAcrossBuiltByHandIsCheckedAsTheParserChecks() {
        assertThatThrownBy(() -> new Cut("m", Axis.WEIGHT, List.of(new BigDecimal("95"), new BigDecimal("80")),
            List.of("A", "B", "C"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Share(" m")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Across(List.of("w", "w"), new LinkedHashMap<>()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesNonYamlAndEmptyBodies() {
        refused("a: [", "kind:Metric");
        refused("", "Metric");
        refused("   ", "Metric");
    }

    // ── spec.over_time (#2248) ───────────────────────────────────────────────────────────────────

    private OverTime overTime(String block) {
        return parser.parse(withSpecLine(block)).overTime();
    }

    private void overTimeRefused(String block, String message) {
        assertThatThrownBy(() -> parser.parse(withSpecLine(block)))
            .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }

    @Test
    void overTimeParsesAnEntry() {
        OverTime o = overTime("""
              over_time:
                demande: { of: quantite, period: { week: ordered_on }, horizon: 12 }
            """);
        assertThat(o.entries()).containsExactly(entry("demande",
            new OverTime.Entry("demande", "quantite", new MetricManifest.Grain("week", "ordered_on"), 12)));
        assertThat(o.declared()).isTrue();
    }

    @Test
    void noOverTimeIsNone() {
        assertThat(parser.parse(withMeasures(ONE_MEASURE)).overTime()).isSameAs(OverTime.NONE);
    }

    @Test
    void overTimeRefusesAnUnknownKey() {
        overTimeRefused("""
              over_time:
                demande: { of: quantite, period: { week: ordered_on }, horizon: 12, every: 1 }
            """, "spec.over_time.demande.every is not a key of over_time (of, period, horizon, preset, bounds)");
    }

    @Test
    void overTimeHorizonIsOneTo104() {
        for (String h : new String[] {"0", "105", "1.5", "\"12\""})
            overTimeRefused("""
                  over_time:
                    demande: { of: quantite, period: { week: ordered_on }, horizon: %s }
                """.formatted(h), "spec.over_time.demande.horizon must be a whole number of periods from 1 to 104");
    }

    @Test
    void overTimePeriodTakesTheGrainUnits() {
        assertThatThrownBy(() -> parser.parse(withSpecLine("""
              over_time:
                demande: { of: quantite, period: { fortnight: ordered_on }, horizon: 12 }
            """))).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.over_time.demande.period").hasMessageContaining("day, week, month or year");
    }

    @Test
    void overTimeNeedsEachOfItsKeys() {
        overTimeRefused("""
              over_time:
                demande: { period: { week: ordered_on }, horizon: 12 }
            """, "spec.over_time.demande.of is required");
        overTimeRefused("""
              over_time:
                demande: { of: quantite, horizon: 12 }
            """, "spec.over_time.demande.period is required");
        overTimeRefused("""
              over_time:
                demande: { of: quantite, period: { week: ordered_on } }
            """, "spec.over_time.demande.horizon is required");
    }

    // ── preset: xyz (#2249) ──────────────────────────────────────────────────────────────────────

    @Test
    void anXyzPresetEntry() {
        OverTime.Entry e = overTime("""
              over_time:
                xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12 }
            """).entries().get("xyz");
        assertThat(e.preset()).isEqualTo(new SeriesPreset.Xyz(List.of(new BigDecimal("0.5"), BigDecimal.ONE)));
        OverTime.Entry bounded = overTime("""
              over_time:
                xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12, bounds: [0.4, 1.2] }
            """).entries().get("xyz");
        assertThat(((SeriesPreset.Xyz) bounded.preset()).bounds())
            .containsExactly(new BigDecimal("0.4"), new BigDecimal("1.2"));
        assertThat(overTime("""
              over_time:
                demande: { of: quantite, period: { week: ordered_on }, horizon: 12 }
            """).entries().get("demande").preset()).isNull();
    }

    /** A null {@code bounds} is an absent one, as a null key is everywhere in the grammar. */
    @Test
    void aNullBoundsIsAnAbsentOne() {
        OverTime.Entry e = overTime("""
              over_time:
                xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12, bounds: null }
            """).entries().get("xyz");
        assertThat(((SeriesPreset.Xyz) e.preset()).bounds()).containsExactly(new BigDecimal("0.5"), BigDecimal.ONE);
        assertThat(overTime("""
              over_time:
                demande: { of: quantite, period: { week: ordered_on }, horizon: 12, preset: null, bounds: ~ }
            """).entries().get("demande").preset()).isNull();
    }

    @Test
    void anXyzPresetRefusesWhatItCannotRead() {
        overTimeRefused("""
              over_time:
                xyz: { preset: abc, of: quantite, period: { week: ordered_on }, horizon: 12 }
            """, "spec.over_time.xyz.preset: 'abc' is not a preset of over_time (xyz)");
        overTimeRefused("""
              over_time:
                xyz: { of: quantite, period: { week: ordered_on }, horizon: 12, bounds: [0.5, 1] }
            """, "spec.over_time.xyz.bounds needs a preset (xyz)");
        overTimeRefused("""
              over_time:
                xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12, bounds: "0.5" }
            """, "spec.over_time.xyz.bounds must be a list of numbers");
        overTimeRefused("""
              over_time:
                xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12, bounds: ["0.5", 1] }
            """, "spec.over_time.xyz.bounds[0] must be a number, unquoted");
        overTimeRefused("""
              over_time:
                xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12, bounds: [1, 0.5] }
            """, "spec.over_time.xyz.bounds[1] must be greater than the one before: strictly increasing");
    }
}
