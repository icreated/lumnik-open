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
}
