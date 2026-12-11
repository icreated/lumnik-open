package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricColumns.Kind;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricValidator.Validated;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2211: what a column of a metric's row means, and every column it depends on (spec §10). */
class MetricColumnsTest {

    private static final EntityColumns STOCK_LEVEL = new EntityColumns("stock_level", Set.of("supply"),
        Map.of("article", "text", "warehouse", "text", "status", "text", "on_hand", "numeric", "daily_out", "numeric",
            "counted_on", "date"), Map.of(), Set.of(), null);

    private static final String COVERAGE = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: coverage_by_article
        spec:
          scope: supply
          title: Couverture par article
          source: { entity: stock_level }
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

    private static final String OVER = " where status=active, by article, warehouse";

    private static final String ABC = "pareto(stock_qty, bounds [80, 95], labels [A, B, C]) within warehouse, "
        + "prior mass, null and ≤ 0 unclassified";

    private static final Validated V = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(COVERAGE),
        STOCK_LEVEL);

    @Test
    void a_measure_is_its_definition_and_kind() {
        assertThat(MetricColumns.closure(V, List.of("stock_qty")))
            .isEqualTo(Map.of("stock_qty", new Column(Kind.NUMBER, "sum(on_hand)" + OVER, List.of(), "u", null)));
    }

    @Test
    void a_formula_brings_the_measures_it_reads() {
        var closure = MetricColumns.closure(V, List.of("coverage_days"));
        assertThat(closure.keySet()).containsExactly("coverage_days", "stock_qty", "daily_sales");
        assertThat(closure.get("coverage_days"))
            .isEqualTo(new Column(Kind.NUMBER, "formula(stock_qty / daily_sales)" + OVER, List.of(), "d", null));
    }

    @Test
    void a_date_measure_is_a_date() {
        assertThat(MetricColumns.closure(V, List.of("last_count")).get("last_count"))
            .isEqualTo(new Column(Kind.DATE, "max(counted_on)" + OVER, List.of(), null, null));
    }

    @Test
    void a_class_column_brings_its_labels_and_its_measure() {
        var closure = MetricColumns.closure(V, List.of("abc_class"));
        assertThat(closure.keySet()).containsExactly("abc_class", "stock_qty");
        assertThat(closure.get("abc_class")).isEqualTo(new Column(Kind.LABEL, ABC, List.of("A", "B", "C"), null,
            "this group's class; null when unclassified"));
    }

    @Test
    void a_companion_of_a_cut_is_a_number() {
        assertThat(MetricColumns.closure(V, List.of("abc_class_before")).get("abc_class_before"))
            .isEqualTo(new Column(Kind.NUMBER, ABC, List.of(), "%",
                "share of stock_qty held by the groups before this one: what sets its class"));
    }

    @Test
    void a_key_and_disputed_have_a_kind_only() {
        var closure = MetricColumns.closure(V, List.of("warehouse", "_disputed"));
        assertThat(closure.get("warehouse")).isEqualTo(new Column(Kind.TEXT, null, List.of(), null, null));
        assertThat(closure.get("_disputed")).isEqualTo(new Column(Kind.NUMBER, null, List.of(), null, null));
    }

    @Test
    void each_column_once_breadth_first() {
        assertThat(MetricColumns.closure(V, List.of("coverage_days", "stock_qty", "abc_class")).keySet())
            .containsExactly("coverage_days", "stock_qty", "abc_class", "daily_sales");
    }

    @Test
    void an_unknown_column_is_refused() {
        assertThatThrownBy(() -> MetricColumns.closure(V, List.of("nope")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("nope is not a column of coverage_by_article");
    }

    @Test
    void the_keys_are_by_then_the_grain() {
        assertThat(MetricColumns.keys(V)).containsExactly("article", "warehouse");
        LinkedHashMap<String, Measure> n = new LinkedHashMap<>();
        n.put("n", new Measure.CountRows());
        Validated monthly = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(), List.of("segment"), new Grain("month", "due"), n),
            new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("segment", "text", "due", "date"), Map.of(),
                Set.of(), null));
        assertThat(MetricColumns.keys(monthly)).containsExactly("segment", "month");
    }

    @Test
    void the_kind_is_stored_lower_case() {
        assertThat(Kind.LABEL.stored()).isEqualTo("label");
    }

    /** #2248: an over_time column is its entry's rule, then what it holds; a statistic brings the measure it reads. */
    @Test
    void an_over_time_column_brings_its_rule_and_its_measure() {
        Validated series = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(
            COVERAGE.replace("  where: [status=active]\n", "  materialize: true\n  where: [status=active]\n")
                + "  over_time:\n    demande: { of: stock_qty, period: { week: counted_on }, horizon: 8 }\n"),
            STOCK_LEVEL);
        String rule = "series of stock_qty by week of counted_on (UTC): the 8 complete weeks before the sources' "
            + "coverage, from the group's first week, a week with no row counting 0";
        assertThat(MetricColumns.closure(series, List.of("demande_mean", "demande_period_end"))).containsExactly(
            Map.entry("demande_mean", new Column(Kind.NUMBER, rule, List.of(), "u",
                "the mean per period over the series of stock_qty")),
            Map.entry("demande_period_end", new Column(Kind.DATE, rule, List.of(), null,
                "the first day of the last complete period the sources' coverage attests")),
            Map.entry("stock_qty", new Column(Kind.NUMBER, "sum(on_hand)" + OVER, List.of(), "u", null)));
    }

    /** #2249: the xyz class is a label of X, Y and Z; its cv a number in no unit; its mean in the measure's. */
    @Test
    void the_xyz_class_is_a_label() {
        Validated series = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(
            COVERAGE.replace("  where: [status=active]\n", "  materialize: true\n  where: [status=active]\n")
                + "  over_time:\n    xyz: { preset: xyz, of: stock_qty, period: { week: counted_on }, horizon: 8 }\n"),
            STOCK_LEVEL);
        Column xyz = MetricColumns.column(series, "xyz");
        assertThat(xyz.kind()).isEqualTo(Kind.LABEL);
        assertThat(xyz.labels()).containsExactly("X", "Y", "Z");
        assertThat(xyz.unit()).isNull();
        assertThat(xyz.definition()).contains("; class X when its cv");
        assertThat(MetricColumns.column(series, "xyz_cv")).extracting(Column::kind, Column::unit)
            .containsExactly(Kind.NUMBER, null);
        assertThat(MetricColumns.column(series, "xyz_negative_periods")).extracting(Column::kind, Column::unit)
            .containsExactly(Kind.NUMBER, null);
        assertThat(MetricColumns.column(series, "xyz_mean").unit()).isEqualTo("u");
    }

    // ── spec.periods (#2304) ─────────────────────────────────────────────────────────────────────

    static final EntityColumns LIGNE = new EntityColumns("ligne", Set.of("ventes"),
        Map.of("famille", "text", "montant_ht", "numeric", "date_piece", "date"), Map.of(), Set.of(), "Europe/Paris");

    /** A family's sales and lines, the quarter to date against the previous one, with three formulas over them. */
    static final String GROWTH = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: croissance
        spec:
          scope: ventes
          title: Croissance par famille
          source: { entity: ligne }
          materialize: true
          by: [famille]
          measures:
            ca:     { sum: "greatest(montant_ht, 0)", unit: EUR }
            lignes: { count: rows }
          periods:
            trimestre:
              on: date_piece
              period: quarter
              compare: to_date
              measures: [ca, lignes]
              formulas:
                croissance_ca: { formula: "round((ca_current - ca_previous) / ca_previous * 100, 1)", unit: "%" }
                ecart:         { formula: "ca_current - ca_previous", unit: EUR }
                ecart_x2:      { formula: "ecart * 2", unit: EUR }
        """;

    static Validated growth(String yaml) {
        return MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), LIGNE);
    }

    private static final String CA = "sum(greatest(montant_ht, 0)), by famille";
    private static final String TO_DATE = "over date_piece, the quarter to date against the previous quarter to the "
        + "same day (Europe/Paris)";

    /** A side is its measure's definition, then the window it reads; it brings that measure, in its unit. */
    @Test
    void aPeriodsSideIsItsMeasureOverItsWindow() {
        Validated v = growth(GROWTH);
        assertThat(MetricColumns.closure(v, List.of("trimestre_ca_current", "trimestre_ca_previous"))).containsExactly(
            Map.entry("trimestre_ca_current", new Column(Kind.NUMBER,
                CA + "; over date_piece, the quarter to date (Europe/Paris)", List.of(), "EUR",
                "ca over the current window")),
            Map.entry("trimestre_ca_previous", new Column(Kind.NUMBER,
                CA + "; over date_piece, the previous quarter to the same day (Europe/Paris)", List.of(), "EUR",
                "ca over the previous window")),
            Map.entry("ca", new Column(Kind.NUMBER, CA, List.of(), "EUR", null)));
        assertThat(MetricColumns.column(v, "trimestre_lignes_current")).extracting(Column::kind, Column::unit,
            Column::definition).containsExactly(Kind.NUMBER, null,
            "count(rows), by famille; over date_piece, the quarter to date (Europe/Paris)");
    }

    /** A formula reads the entry's columns by their names, and brings them: an earlier formula, then its sides. */
    @Test
    void aPeriodsFormulaBringsTheColumnsItReads() {
        Validated v = growth(GROWTH);
        var closure = MetricColumns.closure(v, List.of("trimestre_ecart_x2"));
        assertThat(closure.keySet()).containsExactly("trimestre_ecart_x2", "trimestre_ecart", "trimestre_ca_current",
            "trimestre_ca_previous", "ca");
        assertThat(closure.get("trimestre_ecart_x2")).isEqualTo(new Column(Kind.NUMBER,
            "formula(trimestre_ecart * 2), by famille; " + TO_DATE, List.of(), "EUR", "the entry's formula ecart * 2"));
        assertThat(MetricColumns.column(v, "trimestre_croissance_ca")).extracting(Column::unit, Column::definition)
            .containsExactly("%", "formula(round(((trimestre_ca_current - trimestre_ca_previous) / trimestre_ca_previous)"
                + " * 100, 1)), by famille; " + TO_DATE);
    }

    /** A bound, the days and the coverage are the entry's rule alone: no unit but the days' own, no measure, never a date of their own. */
    @Test
    void aPeriodsProofIsTheEntrysRuleAndDependsOnNothing() {
        Validated v = growth(GROWTH);
        assertThat(MetricColumns.closure(v, List.of("trimestre_current_start", "trimestre_previous_end",
            "trimestre_days", "trimestre_coverage_as_of"))).containsExactly(
            Map.entry("trimestre_current_start", new Column(Kind.DATE, TO_DATE, List.of(), null,
                "the first day of the current window")),
            Map.entry("trimestre_previous_end", new Column(Kind.DATE, TO_DATE, List.of(), null,
                "the day the previous window ends on, exclusive")),
            Map.entry("trimestre_days", new Column(Kind.NUMBER, TO_DATE, List.of(), "days",
                "the complete days in the current window")),
            Map.entry("trimestre_coverage_as_of", new Column(Kind.DATE, TO_DATE, List.of(), null,
                "the end of the sources' coverage the windows were cut at")));
    }

    /** Whole periods: the last N against the N before, a single one said in the singular. */
    @Test
    void completePeriodsAreSaidByTheirSpan() {
        Validated months = growth(GROWTH.replace("period: quarter", "period: month")
            .replace("compare: to_date", "compare: complete\n      span: 12"));
        assertThat(MetricColumns.column(months, "trimestre_ca_current").definition())
            .isEqualTo(CA + "; over date_piece, the last 12 complete months (Europe/Paris)");
        assertThat(MetricColumns.column(months, "trimestre_ca_previous").definition())
            .isEqualTo(CA + "; over date_piece, the 12 complete months before (Europe/Paris)");
        Validated quarter = growth(GROWTH.replace("compare: to_date", "compare: complete"));
        assertThat(MetricColumns.column(quarter, "trimestre_ca_current").definition())
            .isEqualTo(CA + "; over date_piece, the last complete quarter (Europe/Paris)");
        assertThat(MetricColumns.column(quarter, "trimestre_days").definition())
            .isEqualTo("over date_piece, the last complete quarter against the complete quarter before (Europe/Paris)");
    }
}
