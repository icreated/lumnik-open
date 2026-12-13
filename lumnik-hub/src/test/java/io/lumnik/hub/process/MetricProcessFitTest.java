package io.lumnik.hub.process;

import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.process.MetricProcessFit.Fit;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.MetricProcessFit.Unfit;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** #2212, spec §6: whether a Process fits the metric it watches, as the metric now is; one reason per refusal. */
class MetricProcessFitTest {

    static final String METRIC = "coverage_by_article";

    static final String COVERAGE = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: coverage_by_article
        spec:
          scope: supply
          title: Couverture par article
          source: { entity: stock_level }
          materialize: true
          where: [status=active]
          by: [article, warehouse]
          measures:
            stock_qty:     { sum: on_hand, unit: u }
            daily_sales:   { avg: daily_out, unit: u }
            coverage_days: { formula: stock_qty / daily_sales, unit: d }
            last_count:    { max: counted_on }
          across:
            within: [warehouse]
            abc_class: { preset: abc, of: stock_qty }
        """;

    private static final EntityColumns STOCK_LEVEL = new EntityColumns("stock_level", Set.of("supply"),
        Map.of("article", "text", "warehouse", "text", "status", "text", "on_hand", "numeric", "daily_out", "numeric",
            "counted_on", "date"), Map.of(), Set.of(), null);

    private static StoredMetric metric(String status, boolean materialize) {
        return new StoredMetric(METRIC, "stock_level", "supply", null, status, null, 1, COVERAGE, materialize);
    }

    private static final StoredMetric VALID = metric("valid", true);

    /** An evaluation's reader: every scope of the tenant. */
    private static final Predicate<String> EVERY_SCOPE = scope -> true;

    static Supplier<Validated> validated(String yaml) {
        return () -> MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), STOCK_LEVEL);
    }

    static StoredProcess process(String scope, List<String> when, String message, List<String> fields) {
        return new StoredProcess("low-coverage", scope, null, when, "decision.low-coverage", message, fields, null,
            true, METRIC, 0);
    }

    private static final StoredProcess FITTING = process("supply", List.of("coverage_days < 15"),
        "{article}: {coverage_days}", List.of("stock_qty"));

    private static String reason(Fit fit) {
        assertThat(fit).isInstanceOf(Unfit.class);
        return ((Unfit) fit).reason();
    }

    private static String unfit(StoredProcess p) {
        return reason(MetricProcessFit.fit(VALID, validated(COVERAGE), p, EVERY_SCOPE));
    }

    private static String when(String condition) {
        return unfit(process("supply", List.of(condition), "{article}", List.of()));
    }

    @Test
    void a_fitting_process_fits() {
        Fit fit = MetricProcessFit.fit(VALID, validated(COVERAGE), FITTING, EVERY_SCOPE);
        assertThat(fit).isInstanceOfSatisfying(Fits.class, f -> {
            assertThat(f.metric()).isEqualTo(VALID);
            assertThat(f.v().m().name()).isEqualTo(METRIC);
            assertThat(f.rule().conds()).containsExactly(ViewFilter.parseProcessCondition("coverage_days < 15"));
        });
    }

    /** A fit is a plain value: two of the same metric, condition and entries are equal, as a record's are. */
    @Test
    void two_fits_of_the_same_inputs_are_equal() {
        Fits fit = (Fits) MetricProcessFit.fit(VALID, validated(COVERAGE), FITTING, EVERY_SCOPE);
        Fits same = new Fits(fit.metric(), fit.v(), fit.rule(), fit.periodEntries());
        assertThat(same).isEqualTo(fit).hasSameHashCodeAs(fit);
    }

    @Test
    void an_unknown_metric() {
        assertThat(reason(MetricProcessFit.fit(null, validated(COVERAGE), FITTING, EVERY_SCOPE)))
            .isEqualTo("spec.on.metric: no metric named coverage_by_article");
    }

    @Test
    void an_invalid_metric() {
        assertThat(reason(MetricProcessFit.fit(metric("invalid", true), validated(COVERAGE), FITTING, EVERY_SCOPE)))
            .isEqualTo("spec.on.metric: coverage_by_article is invalid; a Process watches a valid metric");
    }

    @Test
    void a_live_metric() {
        assertThat(reason(MetricProcessFit.fit(metric("valid", false), validated(COVERAGE), FITTING, EVERY_SCOPE)))
            .isEqualTo("spec.on.metric: coverage_by_article is not materialised; a Process watches what a metric "
                + "publishes (materialize: true)");
    }

    @Test
    void a_metric_that_no_longer_compiles() {
        assertThat(reason(MetricProcessFit.fit(VALID, () -> {
            throw new IllegalArgumentException("spec.measures.stock_qty.sum: on_hand is text in stock_level");
        }, FITTING, EVERY_SCOPE))).isEqualTo("spec.on.metric: coverage_by_article no longer compiles over its entity");
    }

    @Test
    void a_period_in_the_groups() {
        String weekly = COVERAGE.replace("by: [article, warehouse]", "by: [article, { week: counted_on }]")
            .replace("""
                  across:
                    within: [warehouse]
                    abc_class: { preset: abc, of: stock_qty }
                """, "");
        assertThat(weekly).doesNotContain("across");
        assertThat(reason(MetricProcessFit.fit(VALID, validated(weekly), FITTING, EVERY_SCOPE)))
            .isEqualTo("spec.on.metric: coverage_by_article groups by a period (week); a Process watches a metric "
                + "without one: declare one without the week");
    }

    /** The reason never names the metric's scope: a suspension's reason is listed to whoever holds the Process's. */
    @Test
    void another_scope() {
        assertThat(unfit(process("sales", List.of("coverage_days < 15"), "{article}", List.of())))
            .isEqualTo("spec.scope must be the scope of coverage_by_article: a decision shows the metric's values");
    }

    /**
     * A metric that moved to another scope says that much and nothing more: not that it went live, nor its groups. An
     * evaluation's reason is listed to whoever holds the Process's scope (code review).
     */
    @Test
    void a_metric_in_another_scope_says_only_that() {
        StoredMetric moved = new StoredMetric(METRIC, "stock_level", "sales", null, "valid", null, 1, COVERAGE, false);
        assertThat(reason(MetricProcessFit.fit(moved, validated(COVERAGE), FITTING, EVERY_SCOPE)))
            .isEqualTo("spec.scope must be the scope of coverage_by_article: a decision shows the metric's values");
    }

    /** A column against another column: the same kind of value, never itself (code review). */
    @Test
    void a_column_operand_must_be_comparable() {
        assertThat(when("stock_qty < {warehouse}"))
            .isEqualTo("spec.when: stock_qty is a number and warehouse a text of coverage_by_article: they cannot be "
                + "compared");
        assertThat(when("coverage_days < {last_count}"))
            .isEqualTo("spec.when: coverage_days is a number and last_count a date of coverage_by_article: they cannot "
                + "be compared");
        assertThat(when("stock_qty < {stock_qty}")).isEqualTo("spec.when: stock_qty is compared with itself");
        assertThat(MetricProcessFit.fit(VALID, validated(COVERAGE),
            process("supply", List.of("stock_qty < {daily_sales}"), "{article}", List.of()), EVERY_SCOPE))
            .isInstanceOf(Fits.class);
    }

    /**
     * A bound caller learns nothing of a metric in a scope it does not hold, not even that it exists: the answer of a
     * metric that is not there, as every manifest door gives it (security review).
     */
    @Test
    void a_metric_of_a_scope_the_caller_does_not_read_is_unknown() {
        StoredProcess sales = process("sales", List.of("days < 3"), "{article}", List.of());
        assertThat(reason(MetricProcessFit.fit(VALID, validated(COVERAGE), sales, "sales"::equals)))
            .isEqualTo(reason(MetricProcessFit.fit(null, validated(COVERAGE), sales, "sales"::equals)))
            .isEqualTo("spec.on.metric: no metric named coverage_by_article");
        assertThat(MetricProcessFit.fit(VALID, validated(COVERAGE), FITTING, "supply"::equals)).isInstanceOf(Fits.class);
    }

    @Test
    void an_unknown_column() {
        assertThat(when("days < 3")).isEqualTo("spec.when: days is not a column of coverage_by_article");
        assertThat(unfit(process("supply", List.of("coverage_days < 15"), "{days}", List.of())))
            .isEqualTo("spec.emit.message: {days} is not a column of coverage_by_article");
        assertThat(unfit(process("supply", List.of("coverage_days < 15"), "{article}", List.of("days"))))
            .isEqualTo("spec.emit.fields: days is not a column of coverage_by_article");
        assertThat(when("coverage_days < {days}")).isEqualTo("spec.when: days is not a column of coverage_by_article");
    }

    @Test
    void an_undeclared_label() {
        assertThat(when("abc_class = a"))
            .isEqualTo("spec.when: abc_class is a class of coverage_by_article: its labels are A, B, C");
        assertThat(MetricProcessFit.fit(VALID, validated(COVERAGE),
            process("supply", List.of("abc_class = A"), "{article}", List.of()), EVERY_SCOPE)).isInstanceOf(Fits.class);
    }

    /** #2409: a metric's Process decides when a result is published, never as time passes. */
    @Test
    void the_clock_on_a_metric() {
        assertThat(when("last_count < now-30d"))
            .isEqualTo("spec.when: last_count < now-30d reads the clock: a Process on a metric decides when a result "
                + "is published, not as time passes — watch the rows of an Entity instead");
    }

    /** An ordering needs a number or a date (the condition's own parser): a key or a class is text all the same. */
    @Test
    void an_ordering_on_text() {
        assertThat(when("warehouse > 5"))
            .isEqualTo("spec.when: an ordering on warehouse is refused: it is text (a key or a class) of "
                + "coverage_by_article");
        assertThat(when("abc_class >= 1"))
            .isEqualTo("spec.when: an ordering on abc_class is refused: it is text (a key or a class) of "
                + "coverage_by_article");
    }

    @Test
    void a_condition_that_does_not_parse() {
        IllegalArgumentException refused = catchThrowableOfType(IllegalArgumentException.class,
            () -> ViewFilter.parseProcessCondition("coverage_days"));
        assertThat(when("coverage_days")).isEqualTo("spec.when: " + refused.getMessage());
    }

    // ── roll (#2304) ─────────────────────────────────────────────────────────────────────────────

    private static final EntityColumns LIGNE = new EntityColumns("stock_level", Set.of("supply"),
        Map.of("article", "text", "warehouse", "text", "status", "text", "on_hand", "numeric", "daily_out", "numeric",
            "counted_on", "date"), Map.of(), Set.of(), "Europe/Paris");

    /** Two periods entries beside a plain measure: a quarter and a month, each with a formula. */
    private static final String PERIODIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: coverage_by_article
        spec:
          scope: supply
          title: Couverture par article
          source: { entity: stock_level }
          materialize: true
          by: [article]
          measures:
            stock_qty: { sum: on_hand, unit: u }
          periods:
            trimestre:
              on: counted_on
              period: quarter
              compare: to_date
              measures: [stock_qty]
              formulas:
                ecart: { formula: "stock_qty_current - stock_qty_previous", unit: u }
            mois:
              on: counted_on
              period: month
              compare: to_date
              measures: [stock_qty]
        """;

    private static StoredProcess rolled(Roll roll, List<String> when, String message, List<String> fields) {
        return new StoredProcess("low-coverage", "supply", null, when, "decision.low-coverage", message, fields, null,
            true, METRIC, 0, roll);
    }

    private static Fit periodic(StoredProcess p) {
        return MetricProcessFit.fit(VALID, () -> MetricValidator.validate(MetricManifestParser.INSTANCE.parse(PERIODIC),
            LIGNE), p, EVERY_SCOPE);
    }

    private static String required(String column, String entry) {
        return "spec.roll is required: the Process reads " + column + ", a column of the periods entry " + entry
            + "; declare roll: rearm (a new period starts every subject outside) or roll: continue (the state crosses "
            + "the period)";
    }

    @Test
    void rollIsRequiredForAPeriodicCondition() {
        assertThat(reason(periodic(rolled(null, List.of("trimestre_ecart < 0"), "{article}", List.of()))))
            .isEqualTo(required("trimestre_ecart", "trimestre"));
        assertThat(periodic(rolled(Roll.REARM, List.of("trimestre_ecart < 0"), "{article}", List.of())))
            .isInstanceOf(Fits.class);
        assertThat(periodic(rolled(Roll.CONTINUE, List.of("trimestre_ecart < 0"), "{article}", List.of())))
            .isInstanceOf(Fits.class);
    }

    @Test
    void rollIsRequiredForAPeriodicMessageOrField() {
        List<String> plain = List.of("stock_qty < 15");
        assertThat(reason(periodic(rolled(null, plain, "{article}: {mois_stock_qty_current}", List.of()))))
            .isEqualTo(required("mois_stock_qty_current", "mois"));
        assertThat(reason(periodic(rolled(null, plain, "{article}", List.of("trimestre_stock_qty_previous")))))
            .isEqualTo(required("trimestre_stock_qty_previous", "trimestre"));
    }

    /** A bound, the days: still the entry's rule, so still a periodic read (Review Focus 4). */
    @Test
    void aBoundColumnIsAPeriodicRead() {
        assertThat(reason(periodic(rolled(null, List.of("trimestre_days > 0"), "{article}", List.of()))))
            .isEqualTo(required("trimestre_days", "trimestre"));
        assertThat(reason(periodic(rolled(null, List.of("stock_qty < 15"), "{article}",
            List.of("mois_current_start")))))
            .isEqualTo(required("mois_current_start", "mois"));
    }

    @Test
    void rollIsRefusedWithoutAPeriodicRead() {
        String refused = "spec.roll: the Process reads no column of a periods entry; roll would do nothing";
        assertThat(MetricProcessFit.ROLL_DOES_NOTHING).as("one sentence, the door's and the fit's").isEqualTo(refused);
        assertThat(reason(periodic(rolled(Roll.REARM, List.of("stock_qty < 15"), "{article}", List.of()))))
            .isEqualTo(refused);
        assertThat(reason(MetricProcessFit.fit(VALID, validated(COVERAGE), rolled(Roll.CONTINUE,
            List.of("coverage_days < 15"), "{article}", List.of()), EVERY_SCOPE))).isEqualTo(refused);
        assertThat(periodic(rolled(null, List.of("stock_qty < 15"), "{article}", List.of()))).isInstanceOf(Fits.class);
    }

    /** An unknown column is still said first, whatever the roll. */
    @Test
    void anUnknownColumnIsReportedBeforeTheRoll() {
        assertThat(reason(periodic(rolled(null, List.of("trimestre_nope < 1"), "{article}", List.of()))))
            .isEqualTo("spec.when: trimestre_nope is not a column of coverage_by_article");
    }

    @Test
    void periodEntriesAreTheEntriesRead() {
        Fit fit = periodic(rolled(Roll.REARM, List.of("mois_stock_qty_current > 0", "trimestre_ecart < 0"),
            "{article}: {mois_days} {trimestre_days}", List.of("trimestre_stock_qty_current")));
        assertThat(fit).isInstanceOfSatisfying(Fits.class,
            f -> assertThat(f.periodEntries()).containsExactly("mois", "trimestre"));
        assertThat(MetricProcessFit.fit(VALID, validated(COVERAGE), FITTING, EVERY_SCOPE))
            .isInstanceOfSatisfying(Fits.class, f -> assertThat(f.periodEntries()).isEmpty());
    }

    // ── #2301 PR 2: a table of bands ─────────────────────────────────────────────────────────────

    private static BandTable.Band band(String name, String message, List<String> fields, String... when) {
        return new BandTable.Band(name, List.of(when), message, fields);
    }

    private static final BandTable.Band CRITICAL = band("critique", "{article}: {coverage_days}", List.of("stock_qty"),
        "coverage_days < 5");
    private static final BandTable.Band LOW = band("bas", "{article} bas", List.of(), "coverage_days < 15",
        "abc_class = A");
    private static final BandTable.Band NONE = band("ok", "{article} remonte", List.of("daily_sales"));

    private static StoredProcess table(Roll roll, BandTable.Band otherwise, BandTable.Band... bands) {
        return new StoredProcess("low-coverage", "supply", null, null, "decision.low-coverage", null, List.of(), null,
            true, METRIC, 0, roll, new BandTable(List.of(bands), otherwise, BandTable.Descent.DECIDE));
    }

    @Test
    void aTableFitsTheMetric() {
        StoredProcess p = table(null, NONE, CRITICAL, LOW);
        assertThat(MetricProcessFit.fit(VALID, validated(COVERAGE), p, EVERY_SCOPE)).isInstanceOfSatisfying(Fits.class,
            f -> {
                assertThat(f.rule().table()).isEqualTo(p.table());
                assertThat(f.rule().lines()).containsExactly(
                    List.of(ViewFilter.parseProcessCondition("coverage_days < 5")),
                    List.of(ViewFilter.parseProcessCondition("coverage_days < 15"),
                        ViewFilter.parseProcessCondition("abc_class = A")));
                assertThat(f.periodEntries()).isEmpty();
            });
    }

    @Test
    void aBandLineOnAMissingColumnIsRefusedUnderItsBand() {
        assertThat(unfit(table(null, NONE, CRITICAL, band("bas", "{article}", List.of(), "nope < 1"))))
            .isEqualTo("spec.bands[1].when: nope is not a column of coverage_by_article");
        assertThat(unfit(table(null, NONE, CRITICAL, band("bas", "{article}", List.of(), "warehouse < 1"))))
            .isEqualTo("spec.bands[1].when: an ordering on warehouse is refused: it is text (a key or a class) of "
                + "coverage_by_article");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "coverage_days"})
    void aBandLineThatDoesNotParseIsRefusedUnderItsBand(String line) {
        IllegalArgumentException refused = catchThrowableOfType(IllegalArgumentException.class,
            () -> ViewFilter.parseProcessCondition(line));
        assertThat(unfit(table(null, NONE, band("critique", "{article}", List.of(), line))))
            .isEqualTo("spec.bands[0].when: " + refused.getMessage());
    }

    @Test
    void aBandMessageOrFieldOnAMissingColumnIsRefusedUnderItsBand() {
        assertThat(unfit(table(null, NONE, CRITICAL, band("bas", "{nope}", List.of(), "coverage_days < 15"))))
            .isEqualTo("spec.bands[1].message: {nope} is not a column of coverage_by_article");
        assertThat(unfit(table(null, NONE, CRITICAL, band("bas", "{article}", List.of("nope"), "coverage_days < 15"))))
            .isEqualTo("spec.bands[1].fields: nope is not a column of coverage_by_article");
    }

    @Test
    void aDefaultMessagePlaceholderOnAMissingColumnIsRefused() {
        assertThat(unfit(table(null, band("ok", "{nope} remonte", List.of()), CRITICAL, LOW)))
            .isEqualTo("spec.default.message: {nope} is not a column of coverage_by_article");
        assertThat(unfit(table(null, band("ok", "{article}", List.of("nope")), CRITICAL, LOW)))
            .isEqualTo("spec.default.fields: nope is not a column of coverage_by_article");
    }

    /** A default with no words reads no column: it fits. */
    @Test
    void aDefaultWithoutAMessageFits() {
        assertThat(MetricProcessFit.fit(VALID, validated(COVERAGE), table(null, band("ok", null, List.of()), CRITICAL),
            EVERY_SCOPE)).isInstanceOf(Fits.class);
    }

    @Test
    void aTableReadingAPeriodColumnInOneBandRequiresRoll() {
        BandTable.Band plain = band("bas", "{article}", List.of(), "stock_qty < 15");
        BandTable.Band periodic = band("recul", "{article}", List.of(), "trimestre_ecart < 0");
        BandTable.Band none = band("ok", "{article}", List.of());
        assertThat(reason(periodic(table(null, none, plain, periodic))))
            .isEqualTo(required("trimestre_ecart", "trimestre"));
        assertThat(periodic(table(Roll.REARM, none, plain, periodic))).isInstanceOfSatisfying(Fits.class,
            f -> assertThat(f.periodEntries()).containsExactly("trimestre"));
        // the default's words are read too, after every band's
        assertThat(reason(periodic(table(null, band("ok", "{mois_days}", List.of()), plain))))
            .isEqualTo(required("mois_days", "mois"));
    }
}
