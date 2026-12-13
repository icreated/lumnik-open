package io.lumnik.hub.metric;

import io.lumnik.hub.metric.AcrossColumns.AcrossColumn;
import io.lumnik.hub.metric.AcrossColumns.Role;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricValidatorTest {

    private static final Map<String, String> TYPES = Map.ofEntries(
        Map.entry("amount", "numeric"), Map.entry("quantity", "integer"), Map.entry("ratio", "double precision"),
        Map.entry("status", "text"), Map.entry("segment", "text"), Map.entry("Segment", "text"),
        Map.entry("ordered_at", "timestamp with time zone"), Map.entry("due", "date"),
        Map.entry("seen", "timestamp without time zone"), Map.entry("flag", "boolean"));

    private static final EntityColumns ENTITY = new EntityColumns("AcmeOrder", Set.of("desk"), TYPES,
        Map.of("status", List.of("A", "B")), Set.of("amount"), null);

    private static LinkedHashMap<String, Measure> measures(Object... pairs) {
        LinkedHashMap<String, Measure> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], (Measure) pairs[i + 1]);
        return m;
    }

    private static Measure agg(String fn, String expr, String unit) {
        return new Measure.Aggregate(fn, MetricExprParser.parse(expr, false), unit);
    }

    private static Measure formula(String expr, String unit) {
        return new Measure.Formula(MetricExprParser.parse(expr, true), unit);
    }

    private static MetricManifest metric(String scope, String entity, List<String> where, List<String> by,
                                         Grain grain, LinkedHashMap<String, Measure> measures) {
        return new MetricManifest("m", scope, "T", null, entity,
            where.stream().map(ViewFilter::parse).toList(), by, grain, measures);
    }

    private static MetricManifest with(LinkedHashMap<String, Measure> measures) {
        return metric("desk", "AcmeOrder", List.of(), List.of(), null, measures);
    }

    private static MetricManifest by(List<String> by, Grain grain, LinkedHashMap<String, Measure> measures) {
        return metric("desk", "AcmeOrder", List.of(), by, grain, measures);
    }

    private static void refused(MetricManifest m, String... fragments) {
        assertThatThrownBy(() -> MetricValidator.validate(m, ENTITY)).isInstanceOf(IllegalArgumentException.class)
            .satisfies(e -> assertThat(e.getMessage()).contains(fragments));
    }

    /** A record the parser could not have built is refused at construction, before any validation. */
    private static void refusedAtBuild(ThrowingCallable build, String... fragments) {
        assertThatThrownBy(build).isExactlyInstanceOf(IllegalArgumentException.class)
            .satisfies(e -> assertThat(e.getMessage()).contains(fragments));
    }

    private static final LinkedHashMap<String, Measure> ONE = measures("n", new Measure.CountRows());

    @Test
    void acceptsTheSpecExample() {
        MetricManifest m = new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(ViewFilter.parse("status=A")), List.of("segment"), new Grain("month", "ordered_at"),
            measures("open_amount", agg("sum", "amount", "EUR"), "open_orders", new Measure.CountRows(),
                "avg_basket", formula("open_amount / open_orders", "EUR"),
                "last_order", agg("max", "due", null)));
        Validated v = MetricValidator.validate(m, ENTITY);
        assertThat(v.unitByMeasure()).containsOnly(Map.entry("open_amount", "EUR"), Map.entry("avg_basket", "EUR"));
        assertThat(v.kindByMeasure()).containsOnly(Map.entry("open_amount", MeasureKind.NUMBER),
            Map.entry("open_orders", MeasureKind.NUMBER), Map.entry("avg_basket", MeasureKind.NUMBER),
            Map.entry("last_order", MeasureKind.DATE));
        assertThat(v.e()).isSameAs(ENTITY);
    }

    private static Measure filtered(Measure measure, String... where) {
        return new Measure.Filtered((Measure.Plain) measure, List.of(where).stream().map(ViewFilter::parse).toList());
    }

    /** #2299: a filtered measure keeps the kind and the unit of the measure it wraps. */
    @Test
    void aFilteredMeasureKeepsItsKindAndUnit() {
        Validated v = MetricValidator.validate(with(measures("n", new Measure.CountRows(),
            "on_time", filtered(new Measure.CountRows(), "quantity<=10"),
            "late_amount", filtered(agg("sum", "amount", "EUR"), "quantity>10", "status=A"),
            "first_on_time", filtered(agg("min", "due", null), "quantity<=10"),
            "rate", formula("on_time / n * 100", "%"))), ENTITY);
        assertThat(v.kindByMeasure()).containsEntry("on_time", MeasureKind.NUMBER)
            .containsEntry("first_on_time", MeasureKind.DATE);
        assertThat(v.unitByMeasure()).containsEntry("late_amount", "EUR").containsEntry("rate", "%")
            .doesNotContainKey("on_time").doesNotContainKey("first_on_time");
    }

    /** A measure's filters are checked as spec.where's: the column, the domain, the operand's type. */
    @Test
    void aMeasuresWhereIsCheckedAsTheMetricsWhere() {
        refused(with(measures("t", filtered(new Measure.CountRows(), "nope<=10"))), "spec.measures.t.where[0]", "nope");
        refused(with(measures("t", filtered(new Measure.CountRows(), "quantity>1", "status=Z"))),
            "spec.measures.t.where[1]");
        refused(with(measures("t", filtered(new Measure.CountRows(), "flag>1"))), "spec.measures.t.where[0]", "flag");
        refused(with(measures("t", new Measure.Filtered(new Measure.CountRows(),
            List.of(new ViewFilter(" status", "=", "A"))))), "spec.measures.t.where[0]", "padded");
        refused(with(measures("t", filtered(agg("sum", "amout", "EUR"), "quantity>1"))), "spec.measures.t.sum", "amout");
    }

    /** A filtered count or sum still adds up period by period: over_time may read it. */
    @Test
    void overTimeReadsAFilteredCountOrSum() {
        for (Measure late : List.of(filtered(new Measure.CountRows(), "quantity>10"),
                filtered(agg("sum", "amount", "EUR"), "quantity>10")))
            assertThat(MetricValidator.validate(seriesMetric(true, null, measures("late", late), Across.NONE,
                overTime("trend", "late", new Grain("week", "due"), 4)), ENTITY).overTime()).isNotEmpty();
        refused(seriesMetric(true, null, measures("late", filtered(agg("avg", "amount", "EUR"), "quantity>10")),
            Across.NONE, overTime("trend", "late", new Grain("week", "due"), 4)), "not a sum or a count");
    }

    @Test
    void refusesUnknownColumn() {
        refused(with(measures("t", agg("sum", "amout", "EUR"))), "spec.measures.t.sum", "amout");
        refused(with(measures("t", new Measure.CountColumn("nope"))), "spec.measures.t.count", "nope");
        refused(with(measures("t", new Measure.CountDistinct("nope"))), "spec.measures.t.count_distinct", "nope");
        refused(by(List.of("segment", "nope"), null, ONE), "spec.by[1]", "nope");
        refused(by(List.of(), new Grain("month", "nope"), ONE), "spec.by.month", "nope");
    }

    @Test
    void columnsAreMatchedExactly() {
        refused(with(measures("t", agg("sum", "AMOUNT", "EUR"))), "AMOUNT");
        refused(with(measures("t", new Measure.CountColumn("AMOUNT"))), "spec.measures.t.count");
    }

    @Test
    void refusesAnotherEntity() {
        refused(metric("desk", "Other", List.of(), List.of(), null, ONE), "spec.source.entity", "AcmeOrder");
        refusedAtBuild(() -> metric("desk", " AcmeOrder ", List.of(), List.of(), null, ONE), "spec.source.entity");
    }

    /** Entity names are case-insensitive on the hub, as its lock keys, its stored names and its view names are. */
    @Test
    void acceptsTheEntityUnderAnotherCase() {
        MetricValidator.validate(metric("desk", "acmeorder", List.of(), List.of(), null, ONE), ENTITY);
        MetricValidator.validate(metric("desk", "ACMEORDER", List.of(), List.of(), null, ONE), ENTITY);
    }

    @Test
    void refusesScopeTheEntityLacks() {
        refused(metric("finance", "AcmeOrder", List.of(), List.of(), null, ONE), "spec.scope", "finance", "AcmeOrder");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", " desk ", "DESK"})
    void refusesABlankPaddedOrUnknownScope(String scope) {
        // a malformed scope at construction, an unknown one at validation
        assertThatThrownBy(() -> MetricValidator.validate(metric(scope, "AcmeOrder", List.of(), List.of(), null, ONE),
            ENTITY)).isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("spec.scope");
    }

    @Test
    void refusesTextInSum() {
        refused(with(measures("t", agg("sum", "status", "EUR"))), "spec.measures.t.sum",
            "status is text in AcmeOrder", "lm connector delete", "--force", "parse-number");
        refused(with(measures("t", agg("avg", "amount + status", "EUR"))), "status is text in AcmeOrder");
        refused(with(measures("t", agg("max", "status", null))), "status is text in AcmeOrder");
    }

    @ParameterizedTest
    @ValueSource(strings = {"flag", "due", "ordered_at"})
    void refusesANonNumericColumnInArithmetic(String column) {
        refused(with(measures("t", agg("sum", column, "EUR"))), "spec.measures.t.sum", column, "numeric");
        refused(with(measures("t", agg("min", column + " + 1", "EUR"))), "spec.measures.t.min", column);
    }

    @Test
    void minMaxOverADateIsADateWithoutUnit() {
        Validated v = MetricValidator.validate(with(measures("first", agg("min", "due", null),
            "last", agg("max", "ordered_at", null), "seen", agg("max", "seen", null))), ENTITY);
        assertThat(v.kindByMeasure()).containsOnly(Map.entry("first", MeasureKind.DATE),
            Map.entry("last", MeasureKind.DATE), Map.entry("seen", MeasureKind.DATE));
        assertThat(v.unitByMeasure()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"EUR", "", "  "})
    void minMaxOverADateWithUnitRefused(String unit) {
        refused(with(measures("t", agg("min", "due", unit))), "spec.measures.t.unit", "date", "no unit");
    }

    @Test
    void minMaxOverANumberNeedsAUnit() {
        assertThat(MetricValidator.validate(with(measures("t", agg("max", "amount", "EUR"))), ENTITY)
            .kindByMeasure()).containsEntry("t", MeasureKind.NUMBER);
        refused(with(measures("t", agg("max", "amount", null))), "spec.measures.t.unit");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", " EUR ", "EUR "})
    void aRequiredUnitMustBeSetAndUnpadded(String unit) {
        refused(with(measures("t", agg("sum", "amount", unit))), "spec.measures.t.unit");
        refused(with(measures("a", agg("sum", "amount", "EUR"), "f", formula("a", unit))), "spec.measures.f.unit");
    }

    @Test
    void grainNeedsDateOrTimestamp() {
        for (String column : List.of("ordered_at", "due", "seen"))
            MetricValidator.validate(by(List.of(), new Grain("month", column), ONE), ENTITY);
        for (String column : List.of("amount", "status", "flag"))
            refused(by(List.of(), new Grain("month", column), ONE), "spec.by.month", column, "date or a timestamp");
    }

    @Test
    void atMostThreeColumnsPlusTheGrain() {
        MetricValidator.validate(by(List.of("segment", "status", "flag"), new Grain("year", "due"), ONE), ENTITY);
        refused(by(List.of("segment", "status", "flag", "quantity"), null, ONE), "spec.by", "3");
    }

    @Test
    void outputNamesUniqueCaseInsensitive() {
        refused(by(List.of("Segment"), null, measures("segment", new Measure.CountRows())),
            "segment", "already an output");
        refused(by(List.of("Month"), new Grain("month", "due"), ONE), "spec.by.month: 'month' is already an output");
        refused(by(List.of("segment", "segment"), null, ONE), "spec.by[1]", "segment");
        refused(by(List.of("segment", "Segment"), null, ONE), "spec.by[1]", "Segment");
        refused(by(List.of("_x"), null, ONE), "spec.by[0]: '_x' is reserved");
        refused(by(List.of("due"), new Grain("month", "DUE"), ONE), "due", "dimension and the grain");
        refused(by(List.of("due"), new Grain("month", "due"), ONE), "due", "dimension and the grain");
    }

    @Test
    void aGrainNameClashesWithAMeasure() {
        refused(by(List.of(), new Grain("month", "due"), measures("month", new Measure.CountRows())),
            "month", "already an output");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", " segment", "segment "})
    void aBlankOrPaddedNameIsRefused(String name) {
        refusedAtBuild(() -> by(List.of(name), null, ONE), "spec.by[0]");
        refusedAtBuild(() -> with(measures(name, new Measure.CountRows())), "spec.measures");
    }

    /** A measure's name is lower-case, so it clashes by case only with a {@code by} column; named once, clipped. */
    @Test
    void aMeasureNameClashesWithAColumnOfAnotherCase() {
        refused(by(List.of("N"), null, ONE), "spec.measures: 'n' is already an output name (spec.by[0])");
        refusedAtBuild(() -> with(measures("n", new Measure.CountRows(), "N", new Measure.CountRows())),
            "spec.measures: 'N' is not a measure name");
    }

    @Test
    void formulaCycleRefused() {
        refused(with(measures("a", formula("a + 1", "EUR"))), "spec.measures.a.formula", "a -> a");
        refused(with(measures("a", formula("b", "EUR"), "b", formula("a", "EUR"))), "a -> b -> a");
        refused(with(measures("a", formula("b", "EUR"), "b", formula("c", "EUR"), "c", formula("a", "EUR"))),
            "a -> b -> c -> a");
    }

    @Test
    void formulaReferencesUnknownMeasure() {
        refused(with(measures("a", formula("ghost * 2", "EUR"))), "spec.measures.a.formula", "ghost");
        refused(with(measures("amount", agg("sum", "amount", "EUR"), "a", formula("Amount", "EUR"))), "Amount");
    }

    @Test
    void aFormulaDoesNotDoArithmeticOnADate() {
        refused(with(measures("last", agg("max", "due", null), "a", formula("last + 1", "EUR"))),
            "spec.measures.a.formula", "last", "date");
    }

    @Test
    void formulasPropagateUnitsInAnyOrder() {
        Validated v = MetricValidator.validate(with(measures(
            "late", formula("big - open_amount", "EUR"),
            "big", formula("open_amount + paid", "EUR"),
            "open_amount", agg("sum", "amount", "EUR"),
            "paid", agg("sum", "quantity", "EUR"))), ENTITY);
        assertThat(v.unitByMeasure()).containsOnlyKeys("late", "big", "open_amount", "paid");
    }

    @Test
    void aMixedUnitFormulaIsRefusedWithItsPath() {
        refused(with(measures("a", agg("sum", "amount", "EUR"), "n", new Measure.CountRows(),
            "f", formula("a - n", "EUR"))), "spec.measures.f.formula", "a (EUR)", "n (no unit)");
    }

    @Test
    void declaredUnitMustMatchThePropagatedOne() {
        refused(with(measures("open_amount", agg("sum", "amount", "EUR"), "f", formula("open_amount", "kg"))),
            "spec.measures.f.unit", "open_amount is EUR");
    }

    @Test
    void whereGoesThroughViewFilter() {
        refused(metric("desk", "AcmeOrder", List.of("status=NOPE"), List.of(), null, ONE),
            "spec.where[0]", "'NOPE' is not an allowed value for status (allowed: A, B)");
        refused(metric("desk", "AcmeOrder", List.of("status=A", "ghost=1"), List.of(), null, ONE),
            "spec.where[1]: AcmeOrder has no column 'ghost'");
        assertThatThrownBy(() -> MetricValidator.validate(
            metric("desk", "AcmeOrder", List.of("ghost=1"), List.of(), null, ONE), ENTITY))
            .hasMessageNotContaining("spec.columns");
        refused(metric("desk", "AcmeOrder", List.of("flag>1"), List.of(), null, ONE), "spec.where[0]", "flag");
        MetricValidator.validate(metric("desk", "AcmeOrder", List.of("status=A", "amount>=10", "due>2026-01-01",
            "segment~gold"), List.of(), null, ONE), ENTITY);
    }

    @Test
    void whereMatchesAColumnExactly() {
        refused(metric("desk", "AcmeOrder", List.of("Status=A"), List.of(), null, ONE), "spec.where[0]: AcmeOrder has no column 'Status'");
        MetricManifest padded = new MetricManifest("m", "desk", "T", null, "AcmeOrder",
            List.of(new ViewFilter(" status", "=", "A")), List.of(), null, ONE);
        refused(padded, "spec.where[0]", "padded");
    }

    /** A filter built by hand is checked as the parser would build it: its value neither blank nor padded. */
    @ParameterizedTest
    @ValueSource(strings = {"", " open", "open "})
    void aHandBuiltWhereValueIsCheckedAsParsed(String value) {
        refused(where(new ViewFilter("status", "=", value)), "spec.where[0]: the filter's value must not");
    }

    /** One wording for the filter's column, ViewFilter's: absent is required, blank is blank. */
    @Test
    void aHandBuiltWhereColumnIsCheckedAsParsed() {
        refused(where(new ViewFilter(null, "=", "x")), "spec.where[0]: the filter's column is required");
        refused(where(new ViewFilter("  ", "=", "x")), "spec.where[0]: the filter's column must not be blank");
        refused(where(new ViewFilter("status", "!", "x")), "spec.where[0]: the filter's op must be one of");
    }

    private static MetricManifest where(ViewFilter f) {
        return new MetricManifest("m", "desk", "T", null, "AcmeOrder", List.of(f), List.of(), null, ONE);
    }

    /** A measure name is refused at construction in the parser's words, the name itself clipped, once. */
    @Test
    void aBadMeasureNameIsNamed() {
        refusedAtBuild(() -> with(measures(" total2", new Measure.CountRows())),
            "spec.measures: ' total2' is not a measure name");
        refusedAtBuild(() -> with(measures("", new Measure.CountRows())), "spec.measures: '' is not a measure name");
        refusedAtBuild(() -> with(measures(" " + "x".repeat(60), new Measure.CountRows())),
            "spec.measures: ' " + "x".repeat(38) + "…' is not a measure name");
    }

    /** A record is well-formed by construction: what the parser refuses, a caller building it by hand cannot build. */
    @Test
    void aRecordTheParserWouldRefuseCannotBeBuilt() {
        refusedAtBuild(() -> by(List.of(), new Grain("fortnight", "at"), ONE),
            "spec.by: the grain must be day, week, month or year");
        refusedAtBuild(() -> by(List.of(), new Grain(null, "at"), ONE), "spec.by: the grain must be");
        refusedAtBuild(() -> by(List.of(), new Grain("month", null), ONE), "spec.by.month is required");
        refusedAtBuild(() -> by(List.of(), new Grain("month", "a-b"), ONE), "spec.by.month is not a column name");
        refusedAtBuild(() -> by(List.of("a-b"), null, ONE), "spec.by[0] is not a column name");
        refusedAtBuild(() -> with(measures("Total", new Measure.CountRows())),
            "spec.measures: 'Total' is not a measure name");
        refusedAtBuild(() -> with(measures("t" + "x".repeat(63), new Measure.CountRows())),
            "spec.measures: 't" + "x".repeat(38) + "…' is not a measure name");
        refusedAtBuild(() -> with(measures("_x", new Measure.CountRows())),
            "spec.measures: '_x' is not a measure name");
        refusedAtBuild(() -> with(measures("n", null)), "spec.measures.n is required");
        refusedAtBuild(() -> with(measures(null, new Measure.CountRows())),
            "spec.measures: a measure name is required");
        refusedAtBuild(() -> new MetricManifest("Bad Name", "desk", "T", null, "AcmeOrder", List.of(), List.of(), null,
            ONE), "metadata.name must be lower-case");
        refusedAtBuild(() -> new MetricManifest(null, "desk", "T", null, "AcmeOrder", List.of(), List.of(), null,
            ONE), "metadata.name is required");
        for (String title : Arrays.asList(null, "", "  "))
            refusedAtBuild(() -> new MetricManifest("m", "desk", title, null, "AcmeOrder", List.of(), List.of(), null,
                ONE), "spec.title is required");
    }

    /** Each measure checks its own fields: an expression, a count's column, an aggregate's function. */
    @Test
    void aMeasureCannotBeBuiltWithoutItsFields() {
        refusedAtBuild(() -> new Measure.CountColumn(null), "count is required");
        refusedAtBuild(() -> new Measure.CountDistinct(null), "count_distinct is required");
        refusedAtBuild(() -> new Measure.Aggregate("sum", null, "EUR"), "sum's expression is required");
        refusedAtBuild(() -> new Measure.Aggregate(null, new MetricExpr.Column("amount"), "EUR"),
            "fn must be sum, avg, min or max");
        refusedAtBuild(() -> new Measure.Aggregate("count", new MetricExpr.Column("amount"), "EUR"),
            "fn must be sum, avg, min or max");
        refusedAtBuild(() -> new Measure.Formula(null, "EUR"), "formula's expression is required");
    }

    /** A count's column is the parser's column rule: present, not blank, not padded, a plain identifier. */
    @Test
    void aCountsColumnIsAPlainColumnName() {
        for (String column : Arrays.asList("", "  "))
            refusedAtBuild(() -> new Measure.CountColumn(column), "count must not be blank");
        refusedAtBuild(() -> new Measure.CountColumn(" a"), "count must not start or end with spaces");
        refusedAtBuild(() -> new Measure.CountColumn("a-b"), "count is not a column name");
        refusedAtBuild(() -> new Measure.CountDistinct(""), "count_distinct must not be blank");
        refusedAtBuild(() -> new Measure.CountDistinct("a "), "count_distinct must not start or end with spaces");
        refusedAtBuild(() -> new Measure.CountDistinct("a.b"), "count_distinct is not a column name");
        assertThat(new Measure.CountColumn("customer").column()).isEqualTo("customer");
    }

    /** A hand-built scope meets the scope-tag rule of the YAML path. */
    @Test
    void aScopeIsAScopeTag() {
        for (String scope : List.of("scope:sales", "a,b", "Desk", "1desk"))
            refusedAtBuild(() -> new MetricManifest("m", scope, "T", null, "AcmeOrder", List.of(), List.of(), null,
                ONE), "spec.scope: scope must be lowercase");
    }

    /** The title is stripped as the YAML path strips it: blank is refused, a padded one is stored stripped. */
    @Test
    void aTitleIsStripped() {
        assertThat(new MetricManifest("m", "desk", "  Orders ", null, "AcmeOrder", List.of(), List.of(), null, ONE)
            .title()).isEqualTo("Orders");
    }

    /** The zone is the entity's {@code sqlZone()}: null or blank is UTC, a padded one is stripped. */
    @Test
    void aBlankZoneIsUtcAndAPaddedOneIsStripped() {
        for (String zone : Arrays.asList(null, "", "   "))
            assertThat(new EntityColumns("E", null, null, null, null, zone).zone()).as("[" + zone + "]").isEqualTo("UTC");
        assertThat(new EntityColumns("E", null, null, null, null, " Europe/Paris ").zone()).isEqualTo("Europe/Paris");
    }

    @Test
    void whereAndByAreUnmodifiableCopiesWithoutNulls() {
        List<ViewFilter> where = new ArrayList<>(List.of(ViewFilter.parse("status=A")));
        List<String> by = new ArrayList<>(List.of("segment"));
        MetricManifest m = new MetricManifest("m", "desk", "T", null, "AcmeOrder", where, by, null, ONE);
        where.clear();
        by.clear();
        assertThat(m.where()).containsExactly(ViewFilter.parse("status=A"));
        assertThat(m.by()).containsExactly("segment");
        assertThatThrownBy(() -> m.by().add("x")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new MetricManifest("m", "desk", "T", null, "AcmeOrder",
            Arrays.asList(ViewFilter.parse("status=A"), null), List.of(), null, ONE))
            .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("spec.where[1] is required");
        assertThatThrownBy(() -> new MetricManifest("m", "desk", "T", null, "AcmeOrder",
            List.of(), Arrays.asList((String) null), null, ONE))
            .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("spec.by[0] is required");
    }

    /**
     * The parsed filter is checked, never glued back into text: {@code a< =x} is {@code <} with the value {@code =5},
     * which the text {@code amount<=5} would read as {@code <=} with {@code 5}, and accept.
     */
    @Test
    void whereIsCheckedAsParsedNotAsRebuiltText() {
        assertThatThrownBy(() -> ViewFilter.parse("amount< =5")).hasMessageContaining("'=5' is not a number");
        MetricManifest m = new MetricManifest("m", "desk", "T", null, "AcmeOrder",
            List.of(new ViewFilter("amount", "<", "=5")), List.of(), null, ONE);
        refused(m, "spec.where[0]", "'=5' is not a number or ISO date", "< needs an ordered value");
        MetricManifest quoted = new MetricManifest("m", "desk", "T", null, "AcmeOrder",
            List.of(new ViewFilter("status", "=", "'A'")), List.of(), null, ONE);
        refused(quoted, "spec.where[0]", "is quoted");
    }

    /** A record built by hand without measures is refused in the parser's words, never a NullPointerException. */
    @Test
    void noMeasuresIsRefusedCleanly() {
        refused(with(null), "spec.measures must declare at least one measure");
        refused(with(new LinkedHashMap<>()), "spec.measures must declare at least one measure");
    }

    @Test
    void theMeasuresAreAnUnmodifiableCopyInTheirOrder() {
        LinkedHashMap<String, Measure> declared = measures("b", new Measure.CountRows(), "a", new Measure.CountRows());
        MetricManifest m = with(declared);
        declared.put("c", new Measure.CountRows());
        assertThat(m.measures().keySet()).containsExactly("b", "a");
        assertThatThrownBy(() -> m.measures().put("d", new Measure.CountRows()))
            .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void countsOverAnyColumnKind() {
        MetricValidator.validate(with(measures("a", new Measure.CountColumn("status"),
            "b", new Measure.CountDistinct("flag"), "c", new Measure.CountRows())), ENTITY);
    }

    // ── spec.across (#2161) ──────────────────────────────────────────────────────────────────────

    private static final LinkedHashMap<String, Measure> ACROSS_MEASURES = measures(
        "revenue", agg("sum", "amount", "EUR"), "orders", new Measure.CountRows(),
        "last_order", agg("max", "due", null));

    private static Cut abc(String of) {
        return new Cut(of, AcrossMeasure.Axis.WEIGHT, List.of(new BigDecimal("80"), new BigDecimal("95")),
            List.of("A", "B", "C"));
    }

    private static Across across(List<String> within, Object... pairs) {
        LinkedHashMap<String, AcrossMeasure> entries = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) entries.put((String) pairs[i], (AcrossMeasure) pairs[i + 1]);
        return new Across(within, entries);
    }

    private static MetricManifest acrossMetric(List<String> by, Grain grain, LinkedHashMap<String, Measure> ms,
                                               Across across) {
        return new MetricManifest("m", "desk", "T", null, "AcmeOrder", List.of(), by, grain, ms, false, across);
    }

    private static MetricManifest acrossBySegment(Across across) {
        return acrossMetric(List.of("segment"), null, ACROSS_MEASURES, across);
    }

    @Test
    void aCutNamesItsSevenColumnsInOrder() {
        Validated v = MetricValidator.validate(acrossBySegment(across(List.of(), "abc_class", abc("revenue"))), ENTITY);
        assertThat(v.across()).extracting(AcrossColumn::column, AcrossColumn::unit, AcrossColumn::role).containsExactly(
            tuple("abc_class", null, Role.LABEL),
            tuple("abc_class_before", "%", Role.BEFORE),
            tuple("abc_class_count", null, Role.CLASS_COUNT),
            tuple("abc_class_count_share", "%", Role.CLASS_COUNT_SHARE),
            tuple("abc_class_share", "%", Role.CLASS_SHARE),
            tuple("abc_class_population", null, Role.CLASSIFIED),
            tuple("abc_class_unclassified", null, Role.UNCLASSIFIED));
    }

    @Test
    void shareAndRankNameTheirColumnsInDeclaredOrder() {
        Validated v = MetricValidator.validate(acrossBySegment(
            across(List.of(), "pct", new Share("revenue"), "pos", new Rank("orders"))), ENTITY);
        assertThat(v.across()).extracting(AcrossColumn::column, AcrossColumn::unit, AcrossColumn::role).containsExactly(
            tuple("pct", "%", Role.SHARE), tuple("pct_total", "EUR", Role.TOTAL),
            tuple("pos", null, Role.RANK), tuple("pos_population", null, Role.RANKED));
    }

    @Test
    void noAcrossNamesNoColumns() {
        assertThat(MetricValidator.validate(with(ONE), ENTITY).across()).isEmpty();
    }

    @Test
    void aShareOverACountHasNoTotalUnit() {
        Validated v = MetricValidator.validate(acrossBySegment(across(List.of(), "pct", new Share("orders"))), ENTITY);
        assertThat(v.across().get(1)).extracting(AcrossColumn::column, AcrossColumn::unit, AcrossColumn::role)
            .containsExactly("pct_total", null, Role.TOTAL);
        assertThat(v.across().get(1).meaning()).isEqualTo("the total of orders the share is taken of");
    }

    @Test
    void anEntryReadsAMeasureOfTheMetricThatIsANumber() {
        refused(acrossBySegment(across(List.of(), "pct", new Share("nope"))),
            "spec.across.pct", "'nope' is not a measure of this metric");
        refused(acrossBySegment(across(List.of(), "pct", new Share("last_order"))),
            "spec.across.pct", "'last_order' is a date; an across entry needs a number");
        refused(acrossBySegment(across(List.of(), "pos", new Rank("last_order"))), "spec.across.pos");
        refused(acrossBySegment(across(List.of(), "c", abc("last_order"))), "spec.across.c");
    }

    @Test
    void withinNamesKeysOfTheMetricAndNotAllOfThem() {
        refused(acrossBySegment(across(List.of("amount"), "pct", new Share("revenue"))),
            "spec.across.within", "'amount' is not a key of this metric");
        refused(acrossBySegment(across(List.of("segment"), "pct", new Share("revenue"))),
            "spec.across.within", "a strict subset");
        refused(acrossMetric(List.of(), null, ACROSS_MEASURES, across(List.of(), "pct", new Share("revenue"))),
            "spec.across", "needs at least one by column or a time grain");
    }

    @Test
    void withinOfAMetricWithAGrainAndADimensionMustNameTheGrain() {
        Grain month = new Grain("month", "ordered_at");
        refused(acrossMetric(List.of("segment"), month, ACROSS_MEASURES,
            across(List.of(), "pct", new Share("revenue"))), "spec.across.within", "must name month");
        refused(acrossMetric(List.of("segment"), month, ACROSS_MEASURES,
            across(List.of("segment"), "pct", new Share("revenue"))), "spec.across.within", "must name month");
        MetricValidator.validate(acrossMetric(List.of("segment"), month, ACROSS_MEASURES,
            across(List.of("month"), "pct", new Share("revenue"))), ENTITY);
    }

    @Test
    void aGrainOnlyMetricNeedsNoWithin() {
        MetricValidator.validate(acrossMetric(List.of(), new Grain("month", "ordered_at"), ACROSS_MEASURES,
            across(List.of(), "pct", new Share("revenue"))), ENTITY);
    }

    @Test
    void anEntryNameCollidingWithAnOutputNameIsRefusedNamingTheColumn() {
        refused(acrossBySegment(across(List.of(), "revenue", new Share("orders"))), "'revenue'", "already an output name");
        refused(acrossBySegment(across(List.of(), "segment", new Share("orders"))), "'segment'", "already an output name");
        refused(acrossBySegment(across(List.of(), "a", new Share("orders"), "a_total", new Share("orders"))),
            "'a_total'", "already an output name");
        // a companion of one entry against a measure and against another entry's companion
        LinkedHashMap<String, Measure> ms = measures("abc_class_count", new Measure.CountRows(),
            "revenue", agg("sum", "amount", "EUR"));
        refused(acrossMetric(List.of("segment"), null, ms, across(List.of(), "abc_class", abc("revenue"))),
            "'abc_class_count'", "already an output name");
        refused(acrossBySegment(across(List.of(), "x", abc("revenue"), "x_share", new Share("revenue"))),
            "'x_share'", "already an output name");
    }

    /** The grain's column is named after its unit: an entry named {@code month} is that column's name. */
    @Test
    void anEntryNamedLikeTheGrainsUnitIsRefusedNamingTheColumn() {
        refused(acrossMetric(List.of(), new Grain("month", "ordered_at"), ACROSS_MEASURES,
                across(List.of(), "month", new Share("revenue"))),
            "spec.across.month: 'month' is already an output name (spec.by.month)");
    }

    @Test
    void aCompanionClashingWithAKeyIgnoresCase() {
        MetricManifest m = acrossMetric(List.of("Segment"), null, ACROSS_MEASURES,
            across(List.of(), "segment", new Share("revenue")));
        refused(m, "'segment'", "already an output name");
    }

    @Test
    void aNameTooLongForItsCompanionsIsRefused() {
        String fifty = "a".repeat(50);
        MetricValidator.validate(acrossBySegment(across(List.of(), fifty, abc("revenue"))), ENTITY);
        refused(acrossBySegment(across(List.of(), "a".repeat(51), abc("revenue"))), "63 bytes", "_unclassified");
        refused(acrossBySegment(across(List.of(), "a".repeat(61), new Rank("revenue"))), "63 bytes", "_population");
        MetricValidator.validate(acrossBySegment(across(List.of(), "a".repeat(52), new Rank("revenue"))), ENTITY);
    }

    // ── a share of a total reads a measure that adds up (#2392) ──────────────────────────────────

    /** One measure of each kind: the ones that add up over groups, then those that do not. */
    private static final LinkedHashMap<String, Measure> EVERY_KIND = measures(
        "revenue", agg("sum", "amount", "EUR"), "orders", new Measure.CountRows(),
        "with_status", new Measure.CountColumn("status"),
        "late_revenue", filtered(agg("sum", "amount", "EUR"), "quantity>10"),
        "late_orders", filtered(new Measure.CountRows(), "quantity>10"),
        "avg_price", agg("avg", "amount", "EUR"), "cheapest", agg("min", "amount", "EUR"),
        "dearest", agg("max", "amount", "EUR"), "statuses", new Measure.CountDistinct("status"),
        "basket", formula("revenue / orders", "EUR"), "late_avg", filtered(agg("avg", "amount", "EUR"), "quantity>10"));

    private static MetricManifest everyKind(String entry, AcrossMeasure measure) {
        return acrossMetric(List.of("segment"), null, EVERY_KIND, across(List.of(), entry, measure));
    }

    private static Cut quantile(String of) {
        return new Cut(of, AcrossMeasure.Axis.HEADCOUNT, List.of(new BigDecimal("50")), List.of("TOP", "LOW"));
    }

    static Stream<String> addingUp() {
        return Stream.of("revenue", "orders", "with_status", "late_revenue", "late_orders");
    }

    /** A measure that does not add up, and what the refusal calls it. A distinct count does not add up over groups. */
    static Stream<Arguments> notAddingUp() {
        return Stream.of(Arguments.of("avg_price", "an average"), Arguments.of("cheapest", "a minimum"),
            Arguments.of("dearest", "a maximum"), Arguments.of("statuses", "a distinct count"),
            Arguments.of("basket", "a formula"), Arguments.of("late_avg", "an average"));
    }

    @ParameterizedTest
    @MethodSource("notAddingUp")
    void aShareOfAMeasureThatDoesNotAddUpIsRefusedNamingIt(String of, String what) {
        refused(everyKind("pct", new Share(of)),
            "spec.across.pct: share needs a measure that adds up (a sum or a count); '" + of + "' is " + what);
    }

    @ParameterizedTest
    @MethodSource("notAddingUp")
    void aParetoOfAMeasureThatDoesNotAddUpIsRefusedNamingIt(String of, String what) {
        refused(everyKind("abc_class", abc(of)),
            "spec.across.abc_class: pareto needs a measure that adds up (a sum or a count); '" + of + "' is " + what);
    }

    /** #2392: the refusal names what the integrator wrote: {@code preset: abc}, never the pareto it expands to. */
    @ParameterizedTest
    @MethodSource("notAddingUp")
    void aPresetOfAMeasureThatDoesNotAddUpIsRefusedNamingThePreset(String of, String what) {
        Cut preset = new Cut(of, AcrossMeasure.Axis.WEIGHT, List.of(new BigDecimal("80"), new BigDecimal("95")),
            List.of("A", "B", "C"), "abc");
        refused(everyKind("abc_class", preset), "spec.across.abc_class: preset: abc needs a measure that adds up "
            + "(a sum or a count); '" + of + "' is " + what);
    }

    /** A quantile orders an average as well as a sum: kept, with its count and count share, but no value share. */
    @ParameterizedTest
    @MethodSource("notAddingUp")
    void aQuantileOfAMeasureThatDoesNotAddUpHasNoShareColumn(String of, String what) {
        Validated v = MetricValidator.validate(everyKind("band", quantile(of)), ENTITY);
        assertThat(v.across()).extracting(AcrossColumn::column, AcrossColumn::role).containsExactly(
            tuple("band", Role.LABEL), tuple("band_before", Role.BEFORE), tuple("band_count", Role.CLASS_COUNT),
            tuple("band_count_share", Role.CLASS_COUNT_SHARE), tuple("band_population", Role.CLASSIFIED),
            tuple("band_unclassified", Role.UNCLASSIFIED));
        assertThat(v.across()).extracting(AcrossColumn::meaning).noneMatch(m -> m.contains("carries"));
    }

    @ParameterizedTest
    @MethodSource("notAddingUp")
    void aRankOfAMeasureThatDoesNotAddUpIsKept(String of, String what) {
        Validated v = MetricValidator.validate(everyKind("pos", new Rank(of)), ENTITY);
        assertThat(v.across()).extracting(AcrossColumn::role).containsExactly(Role.RANK, Role.RANKED);
    }

    @ParameterizedTest
    @MethodSource("addingUp")
    void everyEntryReadsAMeasureThatAddsUp(String of) {
        assertThat(MetricValidator.validate(everyKind("pct", new Share(of)), ENTITY).across())
            .extracting(AcrossColumn::role).containsExactly(Role.SHARE, Role.TOTAL);
        assertThat(MetricValidator.validate(everyKind("abc_class", abc(of)), ENTITY).across())
            .extracting(AcrossColumn::role).contains(Role.CLASS_SHARE);
        assertThat(MetricValidator.validate(everyKind("band", quantile(of)), ENTITY).across())
            .extracting(AcrossColumn::column).contains("band_share");
        assertThat(MetricValidator.validate(everyKind("pos", new Rank(of)), ENTITY).across())
            .extracting(AcrossColumn::role).containsExactly(Role.RANK, Role.RANKED);
    }

    /** A date is refused as a date first: whether it adds up is no question for it. */
    @Test
    void aDateIsRefusedAsADateBeforeAnyQuestionOfAddingUp() {
        refused(acrossBySegment(across(List.of(), "c", abc("last_order"))),
            "spec.across.c: 'last_order' is a date; an across entry needs a number");
    }

    // ── spec.over_time (#2248) ───────────────────────────────────────────────────────────────────

    private static final LinkedHashMap<String, Measure> SERIES_MEASURES = measures(
        "revenue", agg("sum", "amount", "EUR"), "orders", new Measure.CountRows(),
        "last_order", agg("max", "due", null), "average", agg("avg", "amount", "EUR"),
        "customers", new Measure.CountDistinct("segment"), "margin", formula("revenue / orders", "EUR"));

    private static OverTime overTime(String name, String of, Grain period, int horizon) {
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put(name, new OverTime.Entry(name, of, period, horizon));
        return new OverTime(entries);
    }

    private static MetricManifest seriesMetric(boolean materialize, Grain grain, LinkedHashMap<String, Measure> ms,
                                               Across across, OverTime overTime) {
        return new MetricManifest("m", "desk", "T", null, "AcmeOrder", List.of(), List.of("segment"), grain, ms,
            materialize, across, overTime);
    }

    private static MetricManifest series(String of) {
        return seriesMetric(true, null, SERIES_MEASURES, Across.NONE, overTime("demande", of, new Grain("week", "due"), 12));
    }

    @Test
    void overTimeNeedsMaterialize() {
        refused(seriesMetric(false, null, SERIES_MEASURES, Across.NONE,
                overTime("demande", "revenue", new Grain("week", "due"), 12)),
            "spec.over_time.demande", "needs materialize: true");
    }

    @Test
    void overTimeOfIsASumOrCountMeasure() {
        refused(series("nope"), "spec.over_time.demande", "'nope' is not a measure of this metric");
        for (String of : List.of("last_order", "average", "customers", "margin"))
            refused(series(of), "spec.over_time.demande", "'" + of + "'", "a sum or a count");
        assertThat(MetricValidator.validate(series("revenue"), ENTITY).overTime()).isNotEmpty();
        assertThat(MetricValidator.validate(series("orders"), ENTITY).overTime()).isNotEmpty();
    }

    @Test
    void overTimeRefusesAGrainInBy() {
        refused(seriesMetric(true, new Grain("month", "due"), SERIES_MEASURES, Across.NONE,
                overTime("demande", "revenue", new Grain("week", "due"), 12)),
            "spec.over_time", "no time grain in spec.by");
    }

    @Test
    void overTimePeriodColumnIsTemporal() {
        refused(seriesMetric(true, null, SERIES_MEASURES, Across.NONE,
                overTime("demande", "revenue", new Grain("week", "status"), 12)),
            "spec.over_time.demande.period", "status", "a date or a timestamp");
        refused(seriesMetric(true, null, SERIES_MEASURES, Across.NONE,
                overTime("demande", "revenue", new Grain("week", "nope"), 12)),
            "spec.over_time.demande.period", "AcmeOrder has no column 'nope'");
    }

    @Test
    void overTimeColumnsAreClaimed() {
        LinkedHashMap<String, Measure> ms = new LinkedHashMap<>(SERIES_MEASURES);
        ms.put("demande_mean", agg("sum", "amount", "EUR"));
        refused(seriesMetric(true, null, ms, Across.NONE, overTime("demande", "revenue", new Grain("week", "due"), 12)),
            "spec.over_time.demande", "'demande_mean' is already an output name");
    }

    @Test
    void acrossCannotReadAnOverTimeColumn() {
        LinkedHashMap<String, AcrossMeasure> entries = new LinkedHashMap<>();
        entries.put("rang", new Rank("demande_mean"));
        refused(seriesMetric(true, null, SERIES_MEASURES, new Across(List.of(), entries),
                overTime("demande", "revenue", new Grain("week", "due"), 12)),
            "spec.across.rang", "'demande_mean' is not a measure of this metric");
    }

    @Test
    void overTimeColumnNamesFitIn63Bytes() {
        String name = "d".repeat(55);
        refused(seriesMetric(true, null, SERIES_MEASURES, Across.NONE, overTime(name, "revenue", new Grain("week", "due"), 12)),
            "spec.over_time." + name, "longer than 63 bytes");
    }

    @Test
    void overTimeColumnsAreTheStatisticsThenTheProofs() {
        assertThat(MetricValidator.validate(series("revenue"), ENTITY).overTime())
            .extracting(OverTimeColumns.OverTimeColumn::column, OverTimeColumns.OverTimeColumn::role,
                OverTimeColumns.OverTimeColumn::sqlType)
            .containsExactly(
                tuple("demande_mean", OverTimeColumns.Role.STATISTIC, "numeric"),
                tuple("demande_stddev", OverTimeColumns.Role.STATISTIC, "numeric"),
                tuple("demande_period_start", OverTimeColumns.Role.PROOF, "date"),
                tuple("demande_period_end", OverTimeColumns.Role.PROOF, "date"),
                tuple("demande_period_count", OverTimeColumns.Role.PROOF, "integer"),
                tuple("demande_coverage_as_of", OverTimeColumns.Role.PROOF, "timestamptz"));
    }

    // ── preset: xyz (#2249) ──────────────────────────────────────────────────────────────────────

    private static MetricManifest xyz(int horizon) {
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("xyz", new OverTime.Entry("xyz", "revenue", new Grain("week", "due"), horizon,
            new SeriesPreset.Xyz(SeriesPreset.Xyz.BOUNDS)));
        return seriesMetric(true, null, SERIES_MEASURES, Across.NONE, new OverTime(entries));
    }

    @Test
    void anXyzEntryNeedsEightPeriods() {
        assertThatThrownBy(() -> xyz(6)).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.over_time.xyz.horizon: preset xyz classes a series of at least 8 periods; a horizon of "
                + "6 never gives a class");
    }

    @Test
    void anXyzEntryPublishesItsClassThenItsCvThenTheSocle() {
        List<OverTimeColumns.OverTimeColumn> columns = MetricValidator.validate(xyz(12), ENTITY).overTime();
        assertThat(columns).extracting(OverTimeColumns.OverTimeColumn::column, OverTimeColumns.OverTimeColumn::role,
                OverTimeColumns.OverTimeColumn::sqlType, OverTimeColumns.OverTimeColumn::inMeasureUnit)
            .containsExactly(
                tuple("xyz", OverTimeColumns.Role.CLASS, "text", false),
                tuple("xyz_cv", OverTimeColumns.Role.STATISTIC, "numeric", false),
                tuple("xyz_mean", OverTimeColumns.Role.STATISTIC, "numeric", true),
                tuple("xyz_stddev", OverTimeColumns.Role.STATISTIC, "numeric", true),
                tuple("xyz_negative_periods", OverTimeColumns.Role.PROOF, "integer", false),
                tuple("xyz_period_start", OverTimeColumns.Role.PROOF, "date", false),
                tuple("xyz_period_end", OverTimeColumns.Role.PROOF, "date", false),
                tuple("xyz_period_count", OverTimeColumns.Role.PROOF, "integer", false),
                tuple("xyz_coverage_as_of", OverTimeColumns.Role.PROOF, "timestamptz", false));
        assertThat(columns).filteredOn(OverTimeColumns.OverTimeColumn::explainsUnclassified)
            .extracting(OverTimeColumns.OverTimeColumn::column).containsExactly("xyz_negative_periods", "xyz_period_count");
        assertThat(columns).extracting(OverTimeColumns.OverTimeColumn::meaning).startsWith(
            "the regularity of this group's demand: X, Y or Z, empty when its series allows no class",
            "the coefficient of variation of this group's series: its spread over its mean, to 4 decimals",
            "the mean per period over the series of revenue",
            "the population standard deviation per period over the series of revenue",
            "the periods with a negative value in this group's series of revenue");
    }

    @Test
    void aPlainEntryHasNoNegativePeriods() {
        assertThat(MetricValidator.validate(series("revenue"), ENTITY).overTime())
            .extracting(OverTimeColumns.OverTimeColumn::column).hasSize(6).doesNotContain("demande_negative_periods");
        assertThat(MetricValidator.validate(series("revenue"), ENTITY).overTime())
            .noneMatch(OverTimeColumns.OverTimeColumn::explainsUnclassified);
    }

    @Test
    void theClassColumnIsClaimed() {
        LinkedHashMap<String, Measure> ms = new LinkedHashMap<>(SERIES_MEASURES);
        ms.put("xyz", agg("sum", "amount", "EUR"));
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("xyz", new OverTime.Entry("xyz", "revenue", new Grain("week", "due"), 12,
            new SeriesPreset.Xyz(SeriesPreset.Xyz.BOUNDS)));
        refused(seriesMetric(true, null, ms, Across.NONE, new OverTime(entries)),
            "spec.over_time.xyz", "'xyz' is already an output name");
    }

    // ── spec.periods (#2304) ─────────────────────────────────────────────────────────────────────

    private static final LinkedHashMap<String, Measure> PERIOD_MEASURES = measures(
        "ca", agg("sum", "amount", "EUR"), "marge", agg("sum", "amount", "EUR"), "n", new Measure.CountRows(),
        "late", filtered(agg("sum", "amount", "EUR"), "quantity>10"), "mean", agg("avg", "amount", "EUR"),
        "lowest", agg("min", "amount", "EUR"), "highest", agg("max", "amount", "EUR"),
        "customers", new Measure.CountDistinct("segment"), "ratio", formula("ca / n", "EUR"));

    private static Periods.Formula pf(String text, String unit) {
        return new Periods.Formula(text, unit);
    }

    /** One {@code trimestre} entry, to date, over the measures; each formula as a name then a {@link #pf}. */
    private static Periods periods(String on, List<String> ms, Object... formulas) {
        return periods("trimestre", on, ms, formulas);
    }

    private static Periods periods(String name, String on, List<String> ms, Object... formulas) {
        LinkedHashMap<String, Periods.Formula> fs = new LinkedHashMap<>();
        for (int i = 0; i < formulas.length; i += 2) fs.put((String) formulas[i], (Periods.Formula) formulas[i + 1]);
        LinkedHashMap<String, Periods.Entry> entries = new LinkedHashMap<>();
        entries.put(name, new Periods.Entry(name, on, "quarter", Periods.Compare.TO_DATE, 1, ms, fs));
        return new Periods(entries);
    }

    private static MetricManifest periodsMetric(boolean materialize, Grain grain, LinkedHashMap<String, Measure> ms,
                                                Across across, Periods periods) {
        return new MetricManifest("m", "desk", "T", null, "AcmeOrder", List.of(), List.of("segment"), grain, ms,
            materialize, across, OverTime.NONE, periods);
    }

    private static MetricManifest withPeriods(Periods periods) {
        return periodsMetric(true, null, PERIOD_MEASURES, Across.NONE, periods);
    }

    private static void periodsRefused(MetricManifest m, String message) {
        assertThatThrownBy(() -> MetricValidator.validate(m, ENTITY)).isInstanceOf(IllegalArgumentException.class)
            .hasMessage(message);
    }

    @Test
    void periodsNeedsMaterialize() {
        periodsRefused(periodsMetric(false, null, PERIOD_MEASURES, Across.NONE, periods("due", List.of("ca"))),
            "spec.periods.trimestre needs materialize: true: its windows are cut at the sources' coverage, known when "
                + "a result is built");
    }

    @Test
    void periodsRefusesAGrainInBy() {
        periodsRefused(periodsMetric(true, new Grain("month", "due"), PERIOD_MEASURES, Across.NONE,
                periods("due", List.of("ca"))),
            "spec.periods.trimestre: a metric with periods has no time grain in spec.by; the period is the entry's own");
    }

    /**
     * The three refusals periods shares with over_time — materialize, a grain in by, a temporal column — word for word
     * as over_time has said them, and in each section's own order: over_time refuses a grain once for the section,
     * before any entry; periods, per entry, after materialize.
     */
    @Test
    void overTimeSaysTheRefusalsItSharesWithPeriodsAsBefore() {
        Grain week = new Grain("week", "due");
        periodsRefused(seriesMetric(false, null, SERIES_MEASURES, Across.NONE, overTime("demande", "revenue", week, 12)),
            "spec.over_time.demande needs materialize: true: its series is cut at the sources' coverage, known when a "
                + "result is built");
        periodsRefused(seriesMetric(true, new Grain("month", "due"), SERIES_MEASURES, Across.NONE,
                overTime("demande", "revenue", week, 12)),
            "spec.over_time: a metric with over_time has no time grain in spec.by; the period is the entry's own");
        periodsRefused(seriesMetric(true, null, SERIES_MEASURES, Across.NONE,
                overTime("demande", "revenue", new Grain("week", "status"), 12)),
            "spec.over_time.demande.period: status is a text column; a period needs a date or a timestamp");
        periodsRefused(seriesMetric(false, new Grain("month", "due"), SERIES_MEASURES, Across.NONE,
                overTime("demande", "revenue", week, 12)),
            "spec.over_time: a metric with over_time has no time grain in spec.by; the period is the entry's own");
        periodsRefused(periodsMetric(false, new Grain("month", "due"), PERIOD_MEASURES, Across.NONE,
                periods("due", List.of("ca"))),
            "spec.periods.trimestre needs materialize: true: its windows are cut at the sources' coverage, known when "
                + "a result is built");
    }

    @Test
    void periodsOnIsADateOrTimestamp() {
        periodsRefused(withPeriods(periods("status", List.of("ca"))),
            "spec.periods.trimestre.on: status is a text column; a period needs a date or a timestamp");
        periodsRefused(withPeriods(periods("nope", List.of("ca"))),
            "spec.periods.trimestre.on: AcmeOrder has no column 'nope'");
        assertThat(MetricValidator.validate(withPeriods(periods("due", List.of("ca"))), ENTITY).periods()).isNotEmpty();
        assertThat(MetricValidator.validate(withPeriods(periods("ordered_at", List.of("ca"))), ENTITY).periods())
            .isNotEmpty();
    }

    @Test
    void periodsMeasureIsASumOrCount() {
        periodsRefused(withPeriods(periods("due", List.of("nope"))),
            "spec.periods.trimestre.measures[0]: 'nope' is not a measure of this metric");
        for (String of : List.of("mean", "lowest", "highest", "customers", "ratio"))
            periodsRefused(withPeriods(periods("due", List.of("ca", of))),
                "spec.periods.trimestre.measures[1]: '" + of + "' is not a sum or a count; periods read a sum or a "
                    + "count, a value that adds up over a window");
        assertThat(MetricValidator.validate(withPeriods(periods("due", List.of("ca", "n", "late"))), ENTITY).periods())
            .isNotEmpty();
    }

    @Test
    void periodsEntryNameCollidesWithAMeasure() {
        periodsRefused(withPeriods(periods("ca", "due", List.of("ca"))),
            "spec.periods.ca: 'ca' is already an output name (spec.measures), names differ by more than case");
        periodsRefused(withPeriods(periods("segment", "due", List.of("ca"))),
            "spec.periods.segment: 'segment' is already an output name (spec.by[0]), names differ by more than case");
    }

    @Test
    void periodsColumnsAreClaimed() {
        LinkedHashMap<String, Measure> ms = new LinkedHashMap<>(PERIOD_MEASURES);
        ms.put("trimestre_ca_current", agg("sum", "amount", "EUR"));
        periodsRefused(periodsMetric(true, null, ms, Across.NONE, periods("due", List.of("ca"))),
            "spec.periods.trimestre: 'trimestre_ca_current' is already an output name (spec.measures), names differ by "
                + "more than case");
        periodsRefused(withPeriods(periods("due", List.of("ca"), "current_start", pf("ca_current", "EUR"))),
            "spec.periods.trimestre: 'trimestre_current_start' is already an output name (spec.periods.trimestre), "
                + "names differ by more than case");
        // a formula named like an operand of its entry makes that operand's column
        periodsRefused(withPeriods(periods("due", List.of("ca"), "ca_current", pf("ca_previous", "EUR"))),
            "spec.periods.trimestre: 'trimestre_ca_current' is already an output name (spec.periods.trimestre), names "
                + "differ by more than case");
    }

    @Test
    void periodsColumnNamesFitIn63Bytes() {
        String name = "d".repeat(55);
        periodsRefused(withPeriods(periods(name, "due", List.of("ca"))),
            "spec.periods." + name + ": the column the entry's name makes with '_ca_current' is longer than 63 bytes, "
                + "PostgreSQL's limit for a column name; shorten the entry's name");
    }

    @Test
    void periodsFormulaOperandOutsideTheEntry() {
        String tail = " is not an operand of this entry; an operand is <measure>_current or <measure>_previous of the "
            + "entry's measures, or an earlier formula";
        periodsRefused(withPeriods(periods("due", List.of("ca"), "f", pf("ca - 1", "EUR"))),
            "spec.periods.trimestre.formulas.f.formula: 'ca'" + tail);
        periodsRefused(withPeriods(periods("due", List.of("ca"), "f", pf("ca_current - marge_current", "EUR"))),
            "spec.periods.trimestre.formulas.f.formula: 'marge_current'" + tail);
    }

    @Test
    void periodsFormulaReadsAnEarlierFormulaOnly() {
        String tail = " is not declared before this formula; a formula reads the entry's earlier formulas only, which "
            + "keeps them acyclic";
        periodsRefused(withPeriods(periods("due", List.of("ca"), "f", pf("g + 1", "EUR"), "g", pf("ca_current", "EUR"))),
            "spec.periods.trimestre.formulas.f.formula: 'g'" + tail);
        periodsRefused(withPeriods(periods("due", List.of("ca"), "f", pf("g + 1", "EUR"), "g", pf("f + 1", "EUR"))),
            "spec.periods.trimestre.formulas.f.formula: 'g'" + tail);
        periodsRefused(withPeriods(periods("due", List.of("ca"), "f", pf("f + 1", "EUR"))),
            "spec.periods.trimestre.formulas.f.formula: 'f'" + tail);
        assertThat(MetricValidator.validate(withPeriods(periods("due", List.of("ca"),
            "g", pf("ca_current - ca_previous", "EUR"), "f", pf("g + 1", "EUR"))), ENTITY).periods()).isNotEmpty();
    }

    @Test
    void periodsFormulaUnitsAreStrict() {
        periodsRefused(withPeriods(periods("due", List.of("ca"), "f", pf("ca_current / ca_previous - 1", "%"))),
            "spec.periods.trimestre.formulas.f.formula: '-' needs operands of a known unit: a quotient has none; put "
                + "the difference first, then divide: (a - b) / b");
        assertThat(MetricValidator.validate(withPeriods(periods("due", List.of("ca"),
            "f", pf("(ca_current - ca_previous) / ca_previous * 100", "%"))), ENTITY).periods()).isNotEmpty();
        periodsRefused(withPeriods(periods("due", List.of("n"), "f", pf("n_current + n_previous", "EUR"))),
            "spec.periods.trimestre.formulas.f.formula: a formula over counts alone has no unit and cannot be declared "
                + "yet; a rate can: write it as a / b * 100 with unit %");
        periodsRefused(withPeriods(periods("due", List.of("ca"), "f", pf("ca_current - ca_previous", "USD"))),
            "spec.periods.trimestre.formulas.f.unit: the unit is USD, but the formula comes out in EUR");
        // an earlier formula carries its declared unit
        periodsRefused(withPeriods(periods("due", List.of("ca"), "g", pf("ca_current - ca_previous", "EUR"),
                "f", pf("g + ca_current", "USD"))),
            "spec.periods.trimestre.formulas.f.unit: the unit is USD, but the formula comes out in EUR");
    }

    @Test
    void periodsColumnsInOrder() {
        Periods.Entry e = periods("due", List.of("ca", "n"),
            "croissance", pf("round((ca_current - ca_previous) / ca_previous * 100, 1)", "%"),
            "perdu", pf("ca_previous - ca_current", "EUR")).entries().get("trimestre");
        assertThat(PeriodColumns.of(e, Map.of("ca", "EUR"), PERIOD_MEASURES))
            .extracting(PeriodColumns.PeriodColumn::column, PeriodColumns.PeriodColumn::role,
                PeriodColumns.PeriodColumn::of, PeriodColumns.PeriodColumn::sqlType, PeriodColumns.PeriodColumn::unit)
            .containsExactly(
                tuple("trimestre_ca_current", PeriodColumns.Role.CURRENT, "ca", "numeric", "EUR"),
                tuple("trimestre_ca_previous", PeriodColumns.Role.PREVIOUS, "ca", "numeric", "EUR"),
                tuple("trimestre_n_current", PeriodColumns.Role.CURRENT, "n", "bigint", null),
                tuple("trimestre_n_previous", PeriodColumns.Role.PREVIOUS, "n", "bigint", null),
                tuple("trimestre_croissance", PeriodColumns.Role.FORMULA, "croissance", "numeric", "%"),
                tuple("trimestre_perdu", PeriodColumns.Role.FORMULA, "perdu", "numeric", "EUR"),
                tuple("trimestre_current_start", PeriodColumns.Role.BOUND, null, "date", null),
                tuple("trimestre_current_end", PeriodColumns.Role.BOUND, null, "date", null),
                tuple("trimestre_previous_start", PeriodColumns.Role.BOUND, null, "date", null),
                tuple("trimestre_previous_end", PeriodColumns.Role.BOUND, null, "date", null),
                tuple("trimestre_days", PeriodColumns.Role.DAYS, null, "integer", "days"),
                tuple("trimestre_coverage_as_of", PeriodColumns.Role.COVERAGE, null, "timestamptz", null));
        assertThat(MetricValidator.validate(withPeriods(periods("due", List.of("ca", "n"))), ENTITY).periods())
            .extracting(PeriodColumns.PeriodColumn::column).hasSize(10).startsWith("trimestre_ca_current");
        assertThat(PeriodColumns.Role.ofStored(PeriodColumns.Role.COVERAGE.stored())).isEqualTo(PeriodColumns.Role.COVERAGE);
        assertThat(PeriodColumns.Role.ofStored("nope")).isNull();
        assertThat(PeriodColumns.Role.ofStored(null)).isNull();
    }

    @Test
    void acrossCannotReadAPeriodsColumn() {
        LinkedHashMap<String, AcrossMeasure> entries = new LinkedHashMap<>();
        entries.put("rang", new Rank("trimestre_ca_current"));
        refused(periodsMetric(true, null, PERIOD_MEASURES, new Across(List.of(), entries),
                periods("due", List.of("ca"))),
            "spec.across.rang", "'trimestre_ca_current' is not a measure of this metric");
    }

    @Test
    void noPeriodsAddsNoColumn() {
        assertThat(MetricValidator.validate(periodsMetric(true, null, PERIOD_MEASURES, Across.NONE, Periods.NONE),
            ENTITY).periods()).isEmpty();
    }

    // ── spec.durations (#2330) ───────────────────────────────────────────────────────────────────

    private static Durations durations(Object... pairs) {
        LinkedHashMap<String, Durations.Duration> entries = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2)
            entries.put((String) pairs[i], (Durations.Duration) pairs[i + 1]);
        return new Durations(entries);
    }

    private static Durations.Duration dur(String name, String from, String to, Durations.Open open) {
        return new Durations.Duration(name, from, to, open);
    }

    private static MetricManifest durationMetric(List<String> where, List<String> by, Grain grain,
                                                 LinkedHashMap<String, Measure> ms, boolean materialize,
                                                 Across across, OverTime overTime, Periods periods,
                                                 Durations durations) {
        return new MetricManifest("m", "desk", "T", null, "AcmeOrder",
            where.stream().map(ViewFilter::parse).toList(), by, grain, ms, materialize, across, overTime, periods,
            durations);
    }

    private static MetricManifest withDurations(boolean materialize, Durations durations,
                                                LinkedHashMap<String, Measure> ms) {
        return durationMetric(List.of(), List.of(), null, ms, materialize, Across.NONE, OverTime.NONE, Periods.NONE,
            durations);
    }

    private static final Durations RETARD = durations("retard", dur("retard", "due", "seen", Durations.Open.EMPTY));

    @Test
    void aDurationReadsAsANumber() {
        Durations both = durations("retard", dur("retard", "due", "seen", Durations.Open.EMPTY),
            "delai_promis", dur("delai_promis", "due", "ordered_at", Durations.Open.EMPTY));
        MetricManifest m = durationMetric(List.of("delai_promis>=1"), List.of(), null, measures(
            "n", new Measure.CountRows(), "late", filtered(new Measure.CountRows(), "retard>7"),
            "c", new Measure.CountColumn("retard"), "mean", agg("avg", "retard", "days")),
            false, Across.NONE, OverTime.NONE, Periods.NONE, both);
        Validated v = MetricValidator.validate(m, ENTITY);
        assertThat(v.e().pgTypes()).containsEntry("retard", "integer").containsEntry("delai_promis", "integer")
            .containsEntry("due", "date");
        assertThat(v.e().entity()).isEqualTo("AcmeOrder");
        assertThat(ENTITY.pgTypes()).doesNotContainKey("retard");
    }

    @Test
    void noDurationLeavesTheEntityAsItIs() {
        assertThat(ENTITY.withDurations(Durations.NONE)).isSameAs(ENTITY);
    }

    @Test
    void openEmptyNeedsNoMaterialize() {
        MetricValidator.validate(withDurations(false, RETARD, ONE), ENTITY);
        MetricValidator.validate(withDurations(true, durations("retard",
            dur("retard", "due", "seen", Durations.Open.COVERAGE)), ONE), ENTITY);
    }

    private static Stream<Arguments> durationRefusals() {
        Durations.Open empty = Durations.Open.EMPTY;
        return Stream.of(
            Arguments.of(durations("retard", dur("retard", "ghost", "seen", empty)),
                "spec.durations.retard.from: AcmeOrder has no column 'ghost'"),
            Arguments.of(durations("retard", dur("retard", "due", "ghost", empty)),
                "spec.durations.retard.to: AcmeOrder has no column 'ghost'"),
            Arguments.of(durations("retard", dur("retard", "due", "status", empty)),
                "spec.durations.retard.to: status is a text column; a duration needs a date or a timestamp"),
            Arguments.of(durations("retard", dur("retard", "amount", "due", empty)),
                "spec.durations.retard.from: amount is a numeric column; a duration needs a date or a timestamp"),
            Arguments.of(durations("retard", dur("retard", "due", "due", empty)),
                "spec.durations.retard: from and to are the same column"),
            Arguments.of(durations("status", dur("status", "due", "seen", empty)),
                "spec.durations.status: status is already a column of AcmeOrder"),
            Arguments.of(durations("n", dur("n", "due", "seen", empty)),
                "spec.durations.n: 'n' is already an output name (spec.measures), names differ by more than case"),
            Arguments.of(durations("retard", dur("retard", "due", "seen", Durations.Open.COVERAGE)),
                "spec.durations.retard.open needs materialize: true: its open lines are cut at the sources' "
                    + "coverage, known when a result is built"));
    }

    @ParameterizedTest
    @MethodSource("durationRefusals")
    void durationColumnRefusals(Durations durations, String message) {
        assertThatThrownBy(() -> MetricValidator.validate(withDurations(false, durations, ONE), ENTITY))
            .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }

    @Test
    void aDurationNamedLikeAnEntityColumnIsRefusedWhateverTheCase() {
        // a name is lower-case, so only an entity column in another case reaches the comparison
        EntityColumns upper = new EntityColumns("AcmeOrder", Set.of("desk"),
            Map.of("due", "date", "seen", "date", "Retard", "integer"), Map.of(), Set.of(), null);
        assertThatThrownBy(() -> MetricValidator.validate(withDurations(false, RETARD, ONE), upper))
            .hasMessage("spec.durations.retard: retard is already a column of AcmeOrder");
    }

    /**
     * The view the duration's subselect reads with {@code *} carries more than the canonical columns a metric reads: an
     * Entity formula (#2300), a joined metric's column (#2288). A duration named like one would make that column
     * ambiguous; refused as an entity column, whatever the case.
     */
    @ParameterizedTest
    @ValueSource(strings = {"retard", "Retard"})
    void aDurationNamedLikeAFormulaOrAJoinedColumnOfTheViewIsRefused(String viewColumn) {
        EntityColumns view = new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("due", "date", "seen", "date"),
            Map.of(), Set.of(), null, Set.of("due", "seen", viewColumn, "_conflicts"));
        assertThatThrownBy(() -> MetricValidator.validate(withDurations(false, RETARD, ONE), view))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.durations.retard: retard is already a column of AcmeOrder");
    }

    @Test
    void theViewsOtherColumnsAreNoColumnAMetricReads() {
        EntityColumns view = new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("due", "date", "seen", "date"),
            Map.of(), Set.of(), null, Set.of("echu", "marge"));
        assertThat(view.viewColumns()).containsExactlyInAnyOrder("due", "seen", "echu", "marge");
        assertThatThrownBy(() -> MetricValidator.validate(withDurations(false,
            durations("retard", dur("retard", "due", "marge", Durations.Open.EMPTY)), ONE), view))
            .hasMessage("spec.durations.retard.to: AcmeOrder has no column 'marge'");
    }

    @Test
    void aDurationCollidesWithAGeneratedColumnAtTheLaterEntry() {
        // rang_population is a column the rang across entry makes
        Durations d = durations("rang_population", dur("rang_population", "due", "seen", Durations.Open.EMPTY));
        LinkedHashMap<String, AcrossMeasure> entries = new LinkedHashMap<>();
        entries.put("rang", new Rank("revenue"));
        refused(durationMetric(List.of(), List.of("segment"), null, ACROSS_MEASURES, false,
                new Across(List.of(), entries), OverTime.NONE, Periods.NONE, d),
            "spec.across.rang", "'rang_population' is already an output name (spec.durations.rang_population)");
    }

    private static Stream<Arguments> durationKeys() {
        Durations d = RETARD;
        LinkedHashMap<String, AcrossMeasure> entries = new LinkedHashMap<>();
        entries.put("rang", new Rank("revenue"));
        LinkedHashMap<String, Measure> ms = measures("revenue", agg("sum", "amount", "EUR"),
            "n", new Measure.CountRows());
        return Stream.of(
            Arguments.of(durationMetric(List.of(), List.of("retard"), null, ms, false, Across.NONE, OverTime.NONE,
                Periods.NONE, d), "spec.by[0]: retard is a duration, a number of days per row; a key reads a "
                + "column of the entity"),
            Arguments.of(durationMetric(List.of(), List.of(), new Grain("month", "retard"), ms, false, Across.NONE,
                OverTime.NONE, Periods.NONE, d), "spec.by.month: retard is a duration, a number of days per row; "
                + "a key reads a column of the entity"),
            Arguments.of(durationMetric(List.of(), List.of("segment"), null, ms, false,
                new Across(List.of("retard"), entries), OverTime.NONE, Periods.NONE, d),
                "spec.across.within[0]: retard is a duration, a number of days per row; a key reads a column of "
                    + "the entity"),
            Arguments.of(durationMetric(List.of(), List.of("segment"), null, ms, true, Across.NONE, OverTime.NONE,
                periods("retard", List.of("revenue")), d),
                "spec.periods.trimestre.on: retard is a duration, a number of days per row; a periods entry reads "
                    + "a column of the entity"),
            Arguments.of(durationMetric(List.of(), List.of("segment"), null, ms, true, Across.NONE,
                overTime("demande", "revenue", new Grain("week", "retard"), 12), Periods.NONE, d),
                "spec.over_time.demande.period: retard is a duration, a number of days per row; an over_time "
                    + "period reads a column of the entity"));
    }

    @ParameterizedTest
    @MethodSource("durationKeys")
    void aDurationIsNoKey(MetricManifest m, String message) {
        assertThatThrownBy(() -> MetricValidator.validate(m, ENTITY))
            .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
