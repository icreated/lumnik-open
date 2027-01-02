package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.hub.metric.AcrossColumns.AcrossColumn;
import io.lumnik.hub.metric.AcrossMeasure.Axis;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.sql.JoinKeys;
import io.lumnik.hub.unit.UnitSql;
import io.lumnik.hub.view.FilterSql;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class MetricCompilerTest {

    private static final Map<String, String> TYPES = Map.ofEntries(
        Map.entry("amount", "numeric"), Map.entry("quantity", "integer"),
        Map.entry("status", "text"), Map.entry("segment", "text"),
        Map.entry("ordered_at", "timestamp with time zone"), Map.entry("due", "date"),
        Map.entry("ordered_at_p", "timestamp(3) with time zone"), Map.entry("seen_p", "timestamp(6) without time zone"),
        Map.entry("seen", "timestamp without time zone"), Map.entry("score", "real"));

    private static EntityColumns entity(Set<String> match, String zone) {
        return new EntityColumns("AcmeOrder", Set.of("desk"), TYPES, Map.of("status", List.of("A", "B")), match, zone);
    }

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

    private static Validated validated(EntityColumns e, List<String> where, List<String> by, Grain grain,
                                       LinkedHashMap<String, Measure> measures) {
        return MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            where.stream().map(ViewFilter::parse).toList(), by, grain, measures), e);
    }

    /** #2156: by a dimension and a zoned grain, a sum, an average, a count and a sum over a real column. */
    private static Validated materialised() {
        return orders(true);
    }

    private static Validated orders(boolean materialize) {
        return MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder", List.of(),
            List.of("segment"), new Grain("month", "ordered_at"), measures("total", agg("sum", "amount", "EUR"),
                "mean", agg("avg", "amount", "EUR"), "n", new Measure.CountRows(), "score", agg("sum", "score", "pt")),
            materialize, Across.NONE), entity(Set.of(), "Europe/Paris"));
    }

    /** The live SELECT, unchanged, under a name in core that only lumnik_app may read; the published name freed. */
    @Test
    void aMaterialisedMetricCompilesItsLiveSelectAsTheComputeView() {
        String live = "CREATE VIEW connector.\"metric_open_orders\" WITH (security_invoker = true) AS ";
        String liveCreate = create(MetricCompiler.buildStatements(orders(false)));
        assertThat(liveCreate).startsWith(live);
        assertThat(MetricCompiler.buildStatements(materialised())).containsExactly(
            "DROP VIEW IF EXISTS connector.\"metric_open_orders\"",
            "DROP VIEW IF EXISTS core.metric_compute_open_orders",
            "CREATE VIEW core.metric_compute_open_orders WITH (security_invoker = true) AS "
                + liveCreate.substring(live.length()),
            "GRANT SELECT ON core.metric_compute_open_orders TO lumnik_app");
    }

    /** The published view: the current generation of the compiled version, each column cast back to its live type. */
    @Test
    void aMaterialisedMetricPublishesItsPointsUnderTheLiveTypes() {
        Map<String, String> types = Map.of("segment", "text", "month", "timestamp without time zone",
            "total", "numeric", "mean", "numeric", "n", "bigint", "score", "real", "_disputed", "bigint");
        assertThat(MetricCompiler.publishedStatements(materialised(), 3, types)).containsExactly(
            "CREATE VIEW connector.\"metric_open_orders\" WITH (security_invoker = true) AS SELECT "
                + "(p.group_key ->> 'segment')::text AS \"segment\", "
                + "(p.group_key ->> 'month')::timestamp without time zone AS \"month\", "
                + "(p.measures ->> 'total')::numeric AS \"total\", (p.measures ->> 'mean')::numeric AS \"mean\", "
                + "(p.measures ->> 'n')::bigint AS \"n\", (p.measures ->> 'score')::real AS \"score\", "
                + "p.disputed::bigint AS \"_disputed\" "
                + "FROM core.metric_point p JOIN core.metric_generation g "
                + "ON g.id = p.generation_id AND g.tenant_id = p.tenant_id "
                + "WHERE g.metric = 'open_orders' AND g.definition_version = 3 AND g.current"
                + " AND g.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint",
            "GRANT SELECT ON connector.\"metric_open_orders\" TO lumnik_app",
            "DO $lumnik_metric$ BEGIN GRANT SELECT ON connector.\"metric_open_orders\" TO lumnik_readonly; "
                + "EXCEPTION WHEN undefined_object THEN NULL; END $lumnik_metric$");
    }

    /** A column the compute view does not have is a broken compilation, never a view without it. */
    @Test
    void aPublishedViewNeedsEveryLiveType() {
        assertThatThrownBy(() -> MetricCompiler.publishedStatements(materialised(), 1, Map.of("segment", "text")))
            .isInstanceOf(IllegalStateException.class).hasMessage("the compute view has no column month");
    }

    /**
     * Dimensions and the grain as their text, measures as JSON of their own type: no precision lost on the way; and the
     * key an Entity looks the point up by, over the {@code by} only (#2288).
     */
    @Test
    void pointsInsertStoresTheComputeViewsRows() {
        String segment = JoinKeys.normalised("\"segment\"");
        assertThat(MetricCompiler.pointsInsert(materialised(), Map.of("segment", "text", "month", "date"))).isEqualTo(
            "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed, join_key) SELECT ?, ?, "
                + "jsonb_build_object('segment', \"segment\"::text, 'month', \"month\"::text), "
                + "jsonb_build_object('total', to_jsonb(\"total\"), 'mean', to_jsonb(\"mean\"), 'n', to_jsonb(\"n\"), "
                + "'score', to_jsonb(\"score\")), \"_disputed\", (CASE WHEN " + segment + " IS NULL THEN NULL ELSE "
                + "sha256(convert_to(jsonb_build_array(" + segment + ")::text, 'UTF8')) END) FROM core.metric_compute_open_orders");
    }

    @Test
    void theComputeViewOfTheLongestNameStaysUnderPostgresLimit() {
        String name = "m" + "x".repeat(39);
        String view = MetricCompiler.computeViewName(name);
        assertThat(view).isEqualTo("core.metric_compute_" + name);
        assertThat(view.substring("core.".length()).getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(63);
    }

    /** Either view a metric compiles is its own, read from the catalogue's unquoted {@code schema.relname}. */
    @Test
    void theMetricOfEitherOfItsViews() {
        assertThat(MetricCompiler.metricOfView("core.metric_compute_open_orders")).isEqualTo("open_orders");
        assertThat(MetricCompiler.metricOfView("connector.metric_open_orders")).isEqualTo("open_orders");
        assertThat(MetricCompiler.metricOfView("core.metric_manifest")).isNull();
        assertThat(MetricCompiler.metricOfView("connector.metric_compute_x")).isEqualTo("compute_x");
        assertThat(MetricCompiler.metricOfView(null)).isNull();
        assertThat(MetricCompiler.metricNameFromView("core.metric_compute_open_orders")).as("never a view a reader reads")
            .isNull();
    }

    private static String create(List<String> statements) {
        return statements.get(1);
    }

    @Test
    void compilesTheSpecExample() {
        Validated v = validated(entity(Set.of(), null), List.of("status=A"), List.of("segment"), null,
            measures("open_amount", agg("sum", "amount", "EUR"), "open_orders", new Measure.CountRows(),
                "avg_basket", formula("open_amount / open_orders", "EUR")));
        assertThat(MetricCompiler.buildStatements(v)).containsExactly(
            "DROP VIEW IF EXISTS connector.\"metric_open_orders\"",
            "CREATE VIEW connector.\"metric_open_orders\" WITH (security_invoker = true) AS SELECT \"segment\", "
                + "sum(\"amount\") AS \"open_amount\", count(*) AS \"open_orders\", "
                + "(sum(\"amount\"))::numeric / nullif((count(*))::numeric, 0) AS \"avg_basket\", "
                + "count(*) FILTER (WHERE \"_conflicts\" ?| ARRAY['amount', 'status', 'segment']) AS \"_disputed\" "
                + "FROM connector.\"v_acmeorder\" WHERE (rtrim(\"status\") = 'A'::varchar AND \"status\" BETWEEN 'A'::varchar AND 'A0'::varchar) GROUP BY \"segment\"",
            "GRANT SELECT ON connector.\"metric_open_orders\" TO lumnik_app",
            "DO $lumnik_metric$ BEGIN GRANT SELECT ON connector.\"metric_open_orders\" TO lumnik_readonly; "
                + "EXCEPTION WHEN undefined_object THEN NULL; END $lumnik_metric$");
    }

    @Test
    void viewNameAndTheNameReadFromTheCatalogue() {
        assertThat(MetricCompiler.viewName("open_orders")).isEqualTo("connector.\"metric_open_orders\"");
        assertThat(MetricCompiler.metricNameFromView("connector.metric_open_orders")).isEqualTo("open_orders");
        assertThat(MetricCompiler.metricNameFromView("connector.v_open_orders")).isNull();
        assertThat(MetricCompiler.metricNameFromView(null)).isNull();
    }

    @Test
    void divisionIsDecimal() {
        assertThat(MetricCompiler.sql(MetricExprParser.parse("a / b", false)))
            .isEqualTo("(\"a\")::numeric / nullif((\"b\")::numeric, 0)");
    }

    @Test
    void aDivisionUnderAProductKeepsItsPlace() {
        assertThat(MetricCompiler.sql(MetricExprParser.parse("a * (b / c)", false)))
            .isEqualTo("\"a\" * ((\"b\")::numeric / nullif((\"c\")::numeric, 0))");
    }

    @Test
    void roundCastsNumeric() {
        assertThat(MetricCompiler.sql(MetricExprParser.parse("round(a, 2)", false)))
            .isEqualTo("round((\"a\")::numeric, 2)");
        assertThat(MetricCompiler.sql(MetricExprParser.parse("round(a)", false)))
            .isEqualTo("round((\"a\")::numeric)");
    }

    @Test
    void otherNodesRender() {
        assertThat(MetricCompiler.sql(MetricExprParser.parse("-(a + 1.50)", false)))
            .isEqualTo("-(\"a\" + 1.50)");
        assertThat(MetricCompiler.sql(MetricExprParser.parse("coalesce(a, 0)", false)))
            .isEqualTo("coalesce(\"a\", 0)");
        assertThat(MetricCompiler.sql(new MetricExpr.Literal(new BigDecimal("0.10")))).isEqualTo("0.10");
    }

    @Test
    void aMeasureRefIsNeverRendered() {
        assertThatThrownBy(() -> MetricCompiler.sql(new MetricExpr.MeasureRef("n")))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void formulaInlinesItsMeasures() {
        Validated v = validated(entity(Set.of(), null), List.of(), List.of(), null,
            measures("total", agg("sum", "amount", "EUR"), "n", new Measure.CountRows(),
                "avg", formula("total / n", "EUR"), "twice", formula("avg * 2", "EUR")));
        String sql = create(MetricCompiler.buildStatements(v));
        assertThat(sql).contains("(sum(\"amount\"))::numeric / nullif((count(*))::numeric, 0) AS \"avg\"")
            .contains("((sum(\"amount\"))::numeric / nullif((count(*))::numeric, 0)) * 2 AS \"twice\"")
            .doesNotContain("\"total\"::").doesNotContain("(\"avg\")");
    }

    @Test
    void countsAndAggregates() {
        Validated v = validated(entity(Set.of(), null), List.of(), List.of(), null,
            measures("a", new Measure.CountColumn("status"), "b", new Measure.CountDistinct("segment"),
                "c", agg("max", "due", null), "d", agg("avg", "amount * quantity", "EUR")));
        assertThat(create(MetricCompiler.buildStatements(v)))
            .contains("count(\"status\") AS \"a\"", "count(DISTINCT \"segment\") AS \"b\"",
                "max(\"due\") AS \"c\"", "avg(\"amount\" * \"quantity\") AS \"d\"");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "ordered_at|Europe/Paris|date_trunc('month', \"ordered_at\" AT TIME ZONE 'Europe/Paris')",
        "ordered_at||date_trunc('month', \"ordered_at\" AT TIME ZONE 'UTC')",
        "ordered_at_p|Europe/Paris|date_trunc('month', \"ordered_at_p\" AT TIME ZONE 'Europe/Paris')",
        "seen_p|Europe/Paris|date_trunc('month', (\"seen_p\" AT TIME ZONE 'UTC') AT TIME ZONE 'Europe/Paris')",
        "seen|Europe/Paris|date_trunc('month', (\"seen\" AT TIME ZONE 'UTC') AT TIME ZONE 'Europe/Paris')",
        "seen||date_trunc('month', (\"seen\" AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')",
        "due|Europe/Paris|date_trunc('month', \"due\"::timestamp)::date",
        "due||date_trunc('month', \"due\"::timestamp)::date"})
    void grainPerType(String column, String zone, String expression) {
        Validated v = validated(entity(Set.of(), zone), List.of(), List.of("segment"), new Grain("month", column),
            measures("n", new Measure.CountRows()));
        assertThat(create(MetricCompiler.buildStatements(v)))
            .contains("SELECT \"segment\", " + expression + " AS \"month\", count(*)")
            .endsWith("GROUP BY \"segment\", " + expression);
    }

    @Test
    void noByNoGroupBy() {
        Validated v = validated(entity(Set.of(), null), List.of(), List.of(), null,
            measures("n", new Measure.CountRows()));
        assertThat(create(MetricCompiler.buildStatements(v))).doesNotContain("GROUP BY").doesNotContain("WHERE");
    }

    private static Measure filtered(Measure measure, String... where) {
        return new Measure.Filtered((Measure.Plain) measure, List.of(where).stream().map(ViewFilter::parse).toList());
    }

    /**
     * #2299: a measure's own filters narrow its aggregate; a count over no passing row is count's 0, a sum's 0 is
     * written, the others stay null.
     */
    @Test
    void aFilteredMeasureCompilesItsAggregateFilter() {
        Validated v = validated(entity(Set.of(), null), List.of("status=A"), List.of(), null,
            measures("n", new Measure.CountRows(), "on_time", filtered(new Measure.CountRows(), "quantity<=10"),
                "late", filtered(agg("sum", "amount", "EUR"), "quantity>10", "segment=x"),
                "mean", filtered(agg("avg", "amount", "EUR"), "quantity>10"),
                "rate", formula("on_time / n * 100", "%")));
        String onTime = FilterSql.inlined(ViewFilter.parse("quantity<=10"), "integer");
        String late = FilterSql.inlined(ViewFilter.parse("quantity>10"), "integer") + " AND "
            + FilterSql.inlined(ViewFilter.parse("segment=x"), "text");
        String mean = FilterSql.inlined(ViewFilter.parse("quantity>10"), "integer");
        assertThat(create(MetricCompiler.buildStatements(v))).contains(
            "count(*) FILTER (WHERE " + onTime + ") AS \"on_time\"",
            "CASE WHEN count(*) FILTER (WHERE " + late + ") = 0 THEN 0 ELSE sum(\"amount\") FILTER (WHERE " + late
                + ") END AS \"late\"",
            "avg(\"amount\") FILTER (WHERE " + mean + ") AS \"mean\"",
            "(count(*) FILTER (WHERE " + onTime + "))::numeric / nullif((count(*))::numeric, 0)",
            " WHERE " + FilterSql.inlined(ViewFilter.parse("status=A"), "text"));
    }

    @Test
    void aFilteredMeasuresColumnsAreReadForDisputes() {
        Validated v = validated(entity(Set.of(), null), List.of(), List.of(), null,
            measures("on_time", filtered(new Measure.CountRows(), "quantity<=10")));
        assertThat(create(MetricCompiler.buildStatements(v))).contains("ARRAY['quantity']) AS \"_disputed\"");
    }

    @Test
    void theCitationNamesAMeasuresFilter() {
        Validated v = validated(entity(Set.of(), null), List.of("status=A"), List.of("segment"), null,
            measures("on_time", filtered(new Measure.CountRows(), "quantity<=10"),
                "late", filtered(agg("sum", "amount", "EUR"), "quantity>10", "due>=2026-01-01")));
        String where = " where status=A, by segment";
        assertThat(MetricCompiler.citation(v).get("measures")).isEqualTo(List.of(
            measure("on_time", null, "count(rows) filter (quantity<=10)", where),
            measure("late", "EUR", "sum(amount) filter (quantity>10 and due>=2026-01-01)", where)));
    }

    /**
     * Two different metrics never read the same definition (#2299 review): a value holding what separates filters — a
     * bracket, a comma, {@code and} — or a quote is written in quotes, a quote doubled. A plain value stays bare.
     */
    @Test
    void aValueThatCouldReadAsAnotherFilterIsQuoted() {
        Validated inOneFilter = validated(entity(Set.of(), null), List.of(), List.of(), null,
            measures("n", filtered(new Measure.CountRows(), "segment=1) where segment=2")));
        Validated inTwo = validated(entity(Set.of(), null), List.of("segment=2"), List.of(), null,
            measures("n", filtered(new Measure.CountRows(), "segment=1")));
        assertThat(MetricCompiler.measureDefinition(inTwo, "n"))
            .isEqualTo("count(rows) filter (segment=1) where segment=2");
        assertThat(MetricCompiler.measureDefinition(inOneFilter, "n"))
            .isEqualTo("count(rows) filter (segment='1) where segment=2')");
        Validated bracketInTheWhere = validated(entity(Set.of(), null), List.of("segment=2)"), List.of(), null,
            measures("n", filtered(new Measure.CountRows(), "segment=1")));
        assertThat(MetricCompiler.measureDefinition(bracketInTheWhere, "n"))
            .isEqualTo("count(rows) filter (segment=1) where segment='2)'");

        Validated andInAValue = validated(entity(Set.of(), null), List.of("segment=a and status=A"), List.of(), null,
            measures("n", new Measure.CountRows()));
        Validated twoFilters = validated(entity(Set.of(), null), List.of("segment=a", "status=A"), List.of(), null,
            measures("n", new Measure.CountRows()));
        assertThat(MetricCompiler.measureDefinition(andInAValue, "n"))
            .isEqualTo("count(rows) where segment='a and status=A'");
        assertThat(MetricCompiler.measureDefinition(twoFilters, "n"))
            .isEqualTo("count(rows) where segment=a and status=A");

        Validated quoted = validated(entity(Set.of(), null), List.of("segment=O'Brien, Paris", "segment~En cours"),
            List.of("segment"), null, measures("n", new Measure.CountRows()));
        assertThat(MetricCompiler.measureDefinition(quoted, "n"))
            .isEqualTo("count(rows) where segment='O''Brien, Paris' and segment~En cours, by segment");
    }

    @Test
    void whereFiltersAreAndedThroughFilterSql() {
        Validated v = validated(entity(Set.of(), null), List.of("status=A", "amount>=10"), List.of(), null,
            measures("n", new Measure.CountRows()));
        String expected = FilterSql.inlined(ViewFilter.parse("status=A"), "text") + " AND "
            + FilterSql.inlined(ViewFilter.parse("amount>=10"), "numeric");
        assertThat(create(MetricCompiler.buildStatements(v))).contains(" WHERE " + expected);
    }

    @Test
    void disputedOnlyNamesNonMatchReadColumns() {
        Validated v = validated(entity(Set.of("segment"), null), List.of("status=A"), List.of("segment"), null,
            measures("t", agg("sum", "amount", "EUR")));
        assertThat(create(MetricCompiler.buildStatements(v)))
            .contains("FILTER (WHERE \"_conflicts\" ?| ARRAY['amount', 'status']) AS \"_disputed\"");
    }

    @Test
    void aColumnReadTwiceIsNamedOnce() {
        Validated v = validated(entity(Set.of(), null), List.of("amount>=1"), List.of(), null,
            measures("t", agg("sum", "amount", "EUR"), "u", agg("max", "amount", "EUR")));
        assertThat(create(MetricCompiler.buildStatements(v))).contains("ARRAY['amount']");
    }

    @Test
    void noReadNonMatchColumnGivesZeroDisputed() {
        Validated v = validated(entity(Set.of("amount"), null), List.of(), List.of(), null,
            measures("t", agg("sum", "amount", "EUR"), "n", new Measure.CountRows()));
        assertThat(create(MetricCompiler.buildStatements(v))).contains("0::bigint AS \"_disputed\"")
            .doesNotContain("_conflicts");
    }

    @Test
    void aNullDimensionIsItsOwnGroup() {
        Validated v = validated(entity(Set.of(), null), List.of(), List.of("segment"), null,
            measures("n", new Measure.CountRows()));
        assertThat(create(MetricCompiler.buildStatements(v))).doesNotContain("COALESCE").doesNotContain("IS NOT NULL");
    }

    @Test
    void formulaExpansionIsCapped() {
        LinkedHashMap<String, Measure> chain = measures("f0", agg("sum", "amount", "EUR"));
        for (int i = 1; i < 16; i++) chain.put("f" + i, formula("f" + (i - 1) + " + f" + (i - 1), "EUR"));
        Validated v = validated(entity(Set.of(), null), List.of(), List.of(), null, chain);
        assertThatThrownBy(() -> MetricCompiler.buildStatements(v)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("spec.measures.f")
            .hasMessageContaining("the formula expands past 64 KiB of SQL; reference fewer measures");
    }

    @Test
    void aRealisticSetOfFormulasStillCompiles() {
        Validated v = validated(entity(Set.of(), null), List.of(), List.of(), null,
            measures("a", agg("sum", "amount", "EUR"), "b", agg("sum", "quantity", "EUR"),
                "c", agg("avg", "amount", "EUR"), "d", new Measure.CountRows(),
                "r1", formula("a / d", "EUR"), "r2", formula("(a + c) / (c + c)", "EUR"),
                "r3", formula("round(r1 - r2, 2)", "EUR")));
        assertThat(MetricCompiler.buildStatements(v)).hasSize(4);
    }

    /**
     * What the Ask will cite: whether the view has groups, and each measure's output column, unit, expression and
     * definition, rendered from the tree; a formula, the measures it reads (#2303).
     */
    @Test
    void citationRendersEachMeasureFromTheTree() {
        Validated v = validated(entity(Set.of(), null), List.of("status=A", "amount>=10"), List.of("segment"), null,
            measures("open_amount", agg("sum", "amount * (1 - -quantity)", "EUR"), "open_orders", new Measure.CountRows(),
                "buyers", new Measure.CountDistinct("segment"), "first", agg("min", "due", null),
                "avg_basket", formula("round(open_amount / open_orders, 2)", "EUR")));
        String where = " where status=A and amount>=10, by segment";
        assertThat(MetricCompiler.citation(v)).isEqualTo(Map.of("title", "T", "grouped", true, "measures", List.of(
            measure("open_amount", "EUR", "sum(amount * (1 - (-quantity)))", where),
            measure("open_orders", null, "count(rows)", where),
            measure("buyers", null, "count_distinct(segment)", where),
            measure("first", null, "min(due)", where),
            reading(measure("avg_basket", "EUR", "formula(round(open_amount / open_orders, 2))", where),
                "open_amount", "open_orders"))));
    }

    private static Map<String, Object> reading(Map<String, Object> measure, String... reads) {
        measure.put("reads", List.of(reads));
        return measure;
    }

    @Test
    void citationNamesTheGrainAndItsZone() {
        Validated paris = validated(entity(Set.of(), "Europe/Paris"), List.of(), List.of(), new Grain("month", "due"),
            measures("n", new Measure.CountColumn("amount")));
        assertThat(MetricCompiler.citation(paris).get("measures"))
            .isEqualTo(List.of(measure("n", null, "count(amount)", ", by month of due, Europe/Paris")));
        Validated utc = validated(entity(Set.of(), null), List.of(), List.of("segment"), new Grain("day", "due"),
            measures("n", new Measure.CountRows()));
        assertThat(MetricCompiler.citation(utc).get("measures"))
            .isEqualTo(List.of(measure("n", null, "count(rows)", ", by segment, by day of due, UTC")));
    }

    @Test
    void citationCarriesTheDescriptionAndTheGrainAsData() {
        Validated v = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", "Still open", "AcmeOrder",
            List.of(), List.of(), new Grain("month", "due"), measures("n", new Measure.CountRows())),
            entity(Set.of(), "Europe/Paris"));
        Map<String, Object> citation = MetricCompiler.citation(v);
        assertThat(citation).containsEntry("description", "Still open");
        assertThat(citation).containsEntry("grain", Map.of("unit", "month", "column", "due", "zone", "Europe/Paris"));
        Validated none = validated(entity(Set.of(), null), List.of(), List.of(), null, measures("n", new Measure.CountRows()));
        assertThat(MetricCompiler.citation(none)).doesNotContainKeys("description", "grain");
    }

    /** A metric is grouped by {@code by}, by a grain, or both; with neither it is one row. */
    @Test
    void citationSaysWhetherTheViewHasGroups() {
        Measure n = new Measure.CountRows();
        assertThat(MetricCompiler.citation(validated(entity(Set.of(), null), List.of("status=A"), List.of(), null,
            measures("n", n)))).containsEntry("grouped", false);
        assertThat(MetricCompiler.citation(validated(entity(Set.of(), null), List.of(), List.of("segment"), null,
            measures("n", n)))).containsEntry("grouped", true);
        assertThat(MetricCompiler.citation(validated(entity(Set.of(), null), List.of(), List.of(),
            new Grain("month", "due"), measures("n", n)))).containsEntry("grouped", true);
    }

    /** {@code definition} is the measure's own expression, then the rows it is taken over ({@code over}). */
    private static Map<String, Object> measure(String column, String unit, String expression, String over) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("column", column);
        m.put("unit", unit);
        m.put("expression", expression);
        m.put("definition", expression + over);
        return m;
    }

    // ── spec.across (#2161) ──────────────────────────────────────────────────────────────────────

    private static final EntityColumns STOCK = new EntityColumns("stock_movement", Set.of("stock"),
        Map.of("warehouse", "text", "article", "text", "type", "text", "quantity", "numeric", "unit_cost", "numeric",
            "moved_at", "timestamp with time zone"), Map.of(), Set.of(), "Europe/Paris");

    /** The spec's example (Part 1, "The manifest"): a share, a rank and an abc cut, each within a warehouse. */
    private static final String STOCK_CONSUMPTION = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: stock_consumption
        spec:
          scope: stock
          title: Consumption value per article and warehouse
          source: { entity: stock_movement }
          where: [type=sortie]
          by: [warehouse, article]
          measures:
            consumption_value: { sum: quantity * unit_cost, unit: EUR }
          across:
            within: [warehouse]
            weight:    { share: consumption_value }
            position:  { rank: consumption_value }
            abc_class: { preset: abc, of: consumption_value }
        """;

    private static Validated stock(String yaml) {
        return MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), STOCK);
    }

    private static Validated stock(List<String> by, Grain grain, LinkedHashMap<String, Measure> ms, List<String> within,
                                   Object... entries) {
        LinkedHashMap<String, AcrossMeasure> across = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) across.put((String) entries[i], (AcrossMeasure) entries[i + 1]);
        return MetricValidator.validate(new MetricManifest("stock_consumption", "stock", "T", null, "stock_movement",
            List.of(), by, grain, ms, false, new Across(within, across)), STOCK);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theCitationSaysWhatEachAcrossColumnHolds() {
        List<Map<String, Object>> across = (List<Map<String, Object>>) MetricCompiler
            .citation(stock(STOCK_CONSUMPTION)).get("across");

        assertThat(across).extracting(e -> e.get("entry")).containsExactly("weight", "position", "abc_class");
        assertThat(across.get(0).get("definition")).isEqualTo("share(consumption_value) within warehouse");
        assertThat(across.get(0)).doesNotContainKey("labels");
        assertThat(across.get(0).get("within")).isEqualTo(List.of("warehouse"));
        assertThat(across.get(0).get("columns")).isEqualTo(List.of(
            col("weight", "%", "share", "this group's share of the total"),
            col("weight_total", "EUR", "total", "the total of consumption_value the share is taken of")));
        assertThat(across.get(1).get("columns")).isEqualTo(List.of(
            col("position", null, "rank", "this group's rank, 1 = largest, tie peers share a rank"),
            col("position_population", null, "ranked", "groups ranked: the N of \"n of N\"")));
        Map<String, Object> abc = across.get(2);
        assertThat(abc.get("definition")).isEqualTo("pareto(consumption_value, bounds [80, 95], labels [A, B, C])"
            + " within warehouse, prior mass, null and \u2264 0 unclassified");
        assertThat(abc.get("within")).isEqualTo(List.of("warehouse"));
        assertThat(abc.get("labels")).isEqualTo(List.of("A", "B", "C"));
        List<Map<String, Object>> columns = (List<Map<String, Object>>) abc.get("columns");
        assertThat(columns).hasSize(7);
        assertThat(columns.get(0)).isEqualTo(col("abc_class", null, "label", "this group's class; null when unclassified"));
        assertThat(columns.get(1)).isEqualTo(col("abc_class_before", "%", "before",
            "share of consumption_value held by the groups before this one: what sets its class"));
        assertThat(columns.get(2)).isEqualTo(col("abc_class_count", null, "class_count", "groups in this class"));
        assertThat(columns.get(3)).isEqualTo(col("abc_class_count_share", "%", "class_count_share",
            "share of the classified groups in this class"));
        assertThat(columns.get(4)).isEqualTo(col("abc_class_share", "%", "class_share",
            "share of consumption_value this class carries"));
        assertThat(columns.get(5)).isEqualTo(col("abc_class_population", null, "classified", "groups classified"));
        assertThat(columns.get(6)).isEqualTo(col("abc_class_unclassified", null, "unclassified",
            "groups left unclassified (consumption_value null or \u2264 0)"));
    }

    private static final String STOCK_QUARTER = STOCK_CONSUMPTION.replace(
        "abc_class: { preset: abc, of: consumption_value }",
        "quarter: { quantile: consumption_value, bounds: [25, 50, 75], labels: [Q1, Q2, Q3, Q4] }");

    /** A quantile (#2191): its expanded definition, and the two meanings its headcount changes. */
    @Test
    @SuppressWarnings("unchecked")
    void aQuantilesCitationSaysItCountsHeads() {
        Map<String, Object> quarter = ((List<Map<String, Object>>) MetricCompiler.citation(stock(STOCK_QUARTER))
            .get("across")).get(2);

        assertThat(quarter.get("definition")).isEqualTo("quantile(consumption_value, bounds [25, 50, 75], labels "
            + "[Q1, Q2, Q3, Q4]) within warehouse, prior headcount, null unclassified");
        assertThat(quarter.get("labels")).isEqualTo(List.of("Q1", "Q2", "Q3", "Q4"));
        List<Map<String, Object>> columns = (List<Map<String, Object>>) quarter.get("columns");
        assertThat(columns).extracting(c -> c.get("column")).containsExactly("quarter", "quarter_before",
            "quarter_count", "quarter_count_share", "quarter_share", "quarter_population", "quarter_unclassified");
        assertThat(columns.get(1)).isEqualTo(col("quarter_before", "%", "before",
            "share of the classified groups before this one: what sets its class"));
        assertThat(columns.get(4)).isEqualTo(col("quarter_share", "%", "class_share",
            "share of consumption_value this class carries; null when the total is \u2264 0"));
        assertThat(columns.get(6)).isEqualTo(col("quarter_unclassified", null, "unclassified",
            "groups left unclassified (consumption_value null)"));
    }

    @Test
    void withoutWithinTheCitationHasNoWithinKey() {
        Map<String, Object> none = MetricCompiler.citation(stock(List.of("warehouse", "article"), null,
            VALUE_AND_COUNT, List.of(), "weight", new AcrossMeasure.Share("consumption_value")));

        assertThat(acrossEntries(none).get(0)).doesNotContainKey("within");
    }

    @Test
    void aPresetAndItsExplicitFormGiveTheSameCitation() {
        String explicit = STOCK_CONSUMPTION.replace("{ preset: abc, of: consumption_value }",
            "{ pareto: consumption_value, bounds: [80, 95], labels: [A, B, C] }");

        assertThat(explicit).isNotEqualTo(STOCK_CONSUMPTION);
        assertThat(MetricCompiler.citation(stock(explicit))).isEqualTo(MetricCompiler.citation(stock(STOCK_CONSUMPTION)));
    }

    @Test
    void withoutWithinTheDefinitionSaysEveryGroupAndSeveralKeysAreJoined() {
        Map<String, Object> none = MetricCompiler.citation(stock(List.of("warehouse", "article"), null,
            VALUE_AND_COUNT, List.of(), "weight", new AcrossMeasure.Share("consumption_value")));
        Map<String, Object> two = MetricCompiler.citation(stock(List.of("warehouse", "article", "type"), null,
            VALUE_AND_COUNT, List.of("warehouse", "article"), "weight", new AcrossMeasure.Share("consumption_value")));

        assertThat(definitions(none)).containsExactly("share(consumption_value) over every group");
        assertThat(definitions(two)).containsExactly("share(consumption_value) within warehouse, article");
    }

    @Test
    void aMetricWithoutAcrossCitesNoAcrossKey() {
        assertThat(MetricCompiler.citation(validated(entity(Set.of(), null), List.of(), List.of("segment"), null,
            measures("n", new Measure.CountRows())))).doesNotContainKey("across");
    }

    private static Map<String, Object> col(String column, String unit, String role, String meaning) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("column", column);
        c.put("unit", unit);
        c.put("role", role);
        c.put("meaning", meaning);
        return c;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> acrossEntries(Map<String, Object> citation) {
        return (List<Map<String, Object>>) citation.get("across");
    }

    @SuppressWarnings("unchecked")
    private static List<String> definitions(Map<String, Object> citation) {
        return ((List<Map<String, Object>>) citation.get("across")).stream().map(e -> (String) e.get("definition")).toList();
    }

    private static Cut cut(String of, List<String> bounds, String... labels) {
        return new Cut(of, Axis.WEIGHT, bounds.stream().map(BigDecimal::new).toList(), List.of(labels));
    }

    private static final LinkedHashMap<String, Measure> VALUE_AND_COUNT = measures(
        "consumption_value", agg("sum", "quantity * unit_cost", "EUR"), "n", new Measure.CountRows());

    /** The outer SELECT's output names: its items split at top-level commas, each named by its last identifier. */
    private static List<String> outputNames(String sql) {
        String outer = ") SELECT ";
        String list = sql.substring(sql.lastIndexOf(outer) + outer.length(), sql.lastIndexOf(" FROM "));
        List<String> names = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= list.length(); i++) {
            char ch = i == list.length() ? ',' : list.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')') depth--;
            else if (ch == ',' && depth == 0) {
                String item = list.substring(start, i).strip();
                names.add(item.substring(item.lastIndexOf('"', item.length() - 2) + 1, item.length() - 1));
                start = i + 1;
            }
        }
        return names;
    }

    /** Without {@code across}, the view's SELECT is v1's, byte for byte. */
    @Test
    void aMetricWithoutAcrossCompilesAsBefore() {
        Measure n = new Measure.CountRows();
        List<Validated> fixtures = List.of(orders(false), materialised(),
            validated(entity(Set.of(), null), List.of("status=A"), List.of("segment"), null,
                measures("open_amount", agg("sum", "amount", "EUR"), "open_orders", n,
                    "avg_basket", formula("open_amount / open_orders", "EUR"))),
            validated(entity(Set.of(), "Europe/Paris"), List.of(), List.of("segment"), new Grain("month", "seen"),
                measures("n", n)),
            validated(entity(Set.of("segment"), null), List.of("status=A", "amount>=10"), List.of(), null,
                measures("t", agg("sum", "amount", "EUR"))),
            validated(entity(Set.of("amount"), null), List.of(), List.of(), null,
                measures("t", agg("sum", "amount", "EUR"), "n", n)));
        for (Validated v : fixtures) {
            assertThat(MetricCompiler.sql(v)).isEqualTo(MetricCompiler.select(v).toSql());
            assertThat(MetricCompiler.valueColumns(v)).containsExactlyElementsOf(v.m().measures().keySet());
        }
    }

    /** The spec's example, whole: the v1 SELECT as {@code g}, the cut's three levels, every column in view order. */
    @Test
    void theSpecExampleCompilesItsAcrossOverTheGroups() {
        Validated v = stock(STOCK_CONSUMPTION);
        String p = "PARTITION BY \"warehouse\"";
        assertThat(MetricCompiler.sql(v)).isEqualTo("WITH g AS (" + MetricCompiler.select(v).toSql() + "), "
            + "a AS (SELECT g.*, CASE WHEN \"consumption_value\" > 0 THEN \"consumption_value\" END "
            + "AS \"_w0\" FROM g), "
            + "b AS (SELECT a.*, CASE WHEN \"_w0\" IS NOT NULL THEN 100 * (sum(\"_w0\"::numeric) OVER (" + p
            + " ORDER BY \"_w0\" DESC NULLS LAST) - sum(\"_w0\"::numeric) OVER (" + p
            + " ORDER BY \"_w0\" DESC NULLS LAST RANGE BETWEEN CURRENT ROW AND CURRENT ROW)) / sum(\"_w0\"::numeric) "
            + "OVER (" + p + ") END AS \"_before0\" FROM a), "
            + "c AS (SELECT b.*, CASE WHEN \"_before0\" IS NULL THEN NULL WHEN \"_before0\" < 80 THEN 'A' "
            + "WHEN \"_before0\" < 95 THEN 'B' ELSE 'C' END AS \"_label0\" FROM b) "
            + "SELECT \"warehouse\", \"article\", \"consumption_value\", "
            + "CASE WHEN sum(\"consumption_value\") OVER (" + p + ") > 0 THEN 100 * \"consumption_value\"::numeric "
            + "/ sum(\"consumption_value\") OVER (" + p + ")::numeric END AS \"weight\", "
            + "sum(\"consumption_value\") OVER (" + p + ") AS \"weight_total\", "
            + "CASE WHEN \"consumption_value\" IS NOT NULL THEN rank() OVER (" + p
            + " ORDER BY \"consumption_value\" DESC NULLS LAST) END AS \"position\", "
            + "count(\"consumption_value\") OVER (" + p + ") AS \"position_population\", "
            + "\"_label0\" AS \"abc_class\", \"_before0\" AS \"abc_class_before\", "
            + "CASE WHEN \"_label0\" IS NOT NULL THEN count(*) OVER (" + p + ", \"_label0\") END "
            + "AS \"abc_class_count\", "
            + "CASE WHEN \"_label0\" IS NOT NULL THEN 100 * count(*) OVER (" + p + ", \"_label0\")::numeric "
            + "/ count(\"_w0\") OVER (" + p + ") END AS \"abc_class_count_share\", "
            + "CASE WHEN \"_label0\" IS NOT NULL THEN 100 * sum(\"_w0\"::numeric) OVER (" + p + ", \"_label0\") "
            + "/ sum(\"_w0\"::numeric) OVER (" + p + ") END AS \"abc_class_share\", "
            + "count(\"_w0\") OVER (" + p + ") AS \"abc_class_population\", "
            + "count(*) OVER (" + p + ") - count(\"_w0\") OVER (" + p + ") AS \"abc_class_unclassified\", "
            + "sum(\"_disputed\") OVER (" + p + ")::bigint AS \"_disputed\" FROM c");
        assertThat(create(MetricCompiler.buildStatements(v)))
            .isEqualTo("CREATE VIEW connector.\"metric_stock_consumption\" WITH (security_invoker = true) AS "
                + MetricCompiler.sql(v));
    }

    /**
     * A quantile (#2191): every non-null value is in the population, its coordinate the groups strictly before its tie
     * peers ({@code rank() - 1}), never ntile's buckets; its class share is the value's, null over a total ≤ 0, as
     * {@code share:}. Every other companion is pareto's text. Q1 is written first, so it is the head: the declared order
     * decides, no label name is special (the usual names are written {@code [Q4, Q3, Q2, Q1]}).
     */
    @Test
    void aQuantileCompilesItsHeadcountCut() {
        String p = "PARTITION BY \"warehouse\"";
        String sql = MetricCompiler.sql(stock(STOCK_QUARTER));

        assertThat(sql).contains("a AS (SELECT g.*, \"consumption_value\" AS \"_w0\" FROM g)")
            .contains("b AS (SELECT a.*, CASE WHEN \"_w0\" IS NOT NULL THEN 100 * (rank() OVER (" + p
                + " ORDER BY \"_w0\" DESC NULLS LAST) - 1)::numeric / count(\"_w0\") OVER (" + p
                + ") END AS \"_before0\" FROM a)")
            .contains("WHEN \"_before0\" < 25 THEN 'Q1' WHEN \"_before0\" < 50 THEN 'Q2' WHEN \"_before0\" < 75 "
                + "THEN 'Q3' ELSE 'Q4' END AS \"_label0\"")
            .contains("CASE WHEN \"_label0\" IS NOT NULL AND sum(\"_w0\"::numeric) OVER (" + p + ") > 0 THEN 100 * "
                + "sum(\"_w0\"::numeric) OVER (" + p + ", \"_label0\") / sum(\"_w0\"::numeric) OVER (" + p
                + ") END AS \"quarter_share\"")
            .contains("CASE WHEN \"_label0\" IS NOT NULL THEN 100 * count(*) OVER (" + p + ", \"_label0\")::numeric "
                + "/ count(\"_w0\") OVER (" + p + ") END AS \"quarter_count_share\"")
            .contains("count(\"_w0\") OVER (" + p + ") AS \"quarter_population\"")
            .doesNotContain("ntile").doesNotContain("\"consumption_value\" > 0 THEN");
    }

    /** A quantile with no {@code within}: the whole view is one population, every window unpartitioned. */
    @Test
    void aQuantileWithoutWithinRanksTheWholeView() {
        String sql = MetricCompiler.sql(stock(List.of("warehouse", "article"), null, VALUE_AND_COUNT, List.of(),
            "quarter", new Cut("consumption_value", Axis.HEADCOUNT, List.of(new BigDecimal("50")), List.of("TOP", "LOW"))));

        assertThat(sql).contains("100 * (rank() OVER (ORDER BY \"_w0\" DESC NULLS LAST) - 1)::numeric / count(\"_w0\") "
                + "OVER () END AS \"_before0\"")
            .contains("CASE WHEN \"_label0\" IS NOT NULL AND sum(\"_w0\"::numeric) OVER () > 0 THEN 100 * "
                + "sum(\"_w0\"::numeric) OVER (PARTITION BY \"_label0\") / sum(\"_w0\"::numeric) OVER () END")
            .doesNotContain("PARTITION BY \"warehouse\"");
    }

    /**
     * #2392: a quantile over an average beside one over a sum. Both classify; only the sum's class carries a share of
     * it, in the SQL and in the citation. An average's share of a total would be a sum of averages, which means nothing.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aQuantileOverAnAverageCompilesNoShare() {
        LinkedHashMap<String, Measure> ms = measures("consumption_value", agg("sum", "quantity * unit_cost", "EUR"),
            "unit_price", agg("avg", "unit_cost", "EUR"));
        Validated v = stock(List.of("warehouse", "article"), null, ms, List.of(),
            "volume", new Cut("consumption_value", Axis.HEADCOUNT, List.of(new BigDecimal("50")), List.of("TOP", "LOW")),
            "price", new Cut("unit_price", Axis.HEADCOUNT, List.of(new BigDecimal("50")), List.of("TOP", "LOW")));

        assertThat(outputNames(MetricCompiler.sql(v))).containsExactly("warehouse", "article", "consumption_value",
            "unit_price", "volume", "volume_before", "volume_count", "volume_count_share", "volume_share",
            "volume_population", "volume_unclassified", "price", "price_before", "price_count", "price_count_share",
            "price_population", "price_unclassified", "_disputed");
        List<Map<String, Object>> price = (List<Map<String, Object>>)
            ((List<Map<String, Object>>) MetricCompiler.citation(v).get("across")).get(1).get("columns");
        assertThat(price).extracting(c -> c.get("column")).doesNotContain("price_share");
        assertThat(price).extracting(c -> (String) c.get("meaning")).noneMatch(m -> m.contains("carries"));
    }

    /**
     * The prior mass: the population's values strictly before the group's tie peers, the running sum to its last peer
     * less its peers' own, both frames peer-defined; never an exclusion, summed again for every row, nor ntile's buckets.
     */
    @Test
    void aCutsPriorMassIsTheRunningSumLessItsTiePeers() {
        String sql = MetricCompiler.sql(stock(STOCK_CONSUMPTION));
        String descending = "OVER (PARTITION BY \"warehouse\" ORDER BY \"_w0\" DESC NULLS LAST";
        assertThat(sql).contains("100 * (sum(\"_w0\"::numeric) " + descending + ") - sum(\"_w0\"::numeric) "
                + descending + " RANGE BETWEEN CURRENT ROW AND CURRENT ROW)) / sum(\"_w0\"::numeric) "
                + "OVER (PARTITION BY \"warehouse\")")
            .contains("WHEN \"_before0\" < 80 THEN 'A' WHEN \"_before0\" < 95 THEN 'B' ELSE 'C' END")
            .doesNotContain("EXCLUDE").doesNotContain("ROWS").doesNotContain("ntile");
    }

    /**
     * A cut over a {@code real} measure: its weight keeps the measure's type, so distinct floats stay apart, as peers
     * and in order; only a sum reads its {@code numeric} form. Cast whole, a real keeps 6 significant digits, and
     * 1000001 and 1000000 would be one peer group. (Through an Entity no measure is a real: its view reads a float
     * column as {@code numeric}.)
     */
    @Test
    void aCutOrdersItsWeightInTheMeasuresTypeAndSumsItAsNumeric() {
        LinkedHashMap<String, AcrossMeasure> entries = new LinkedHashMap<>();
        entries.put("c", cut("s", List.of("80", "95"), "A", "B", "C"));
        Validated v = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(), List.of("segment", "status"), null, measures("s", agg("sum", "score", "EUR")), false,
            new Across(List.of("segment"), entries)), entity(Set.of(), null));

        assertThat(MetricCompiler.sql(v)).contains("CASE WHEN \"s\" > 0 THEN \"s\" END AS \"_w0\"")
            .contains("sum(\"_w0\"::numeric) OVER (PARTITION BY \"segment\" ORDER BY \"_w0\" DESC NULLS LAST)")
            .doesNotContain("sum(\"_w0\")");
    }

    /** No {@code within}: every window runs over the whole view; only a class partitions its own counts. */
    @Test
    void withinAbsentIsOnePopulation() {
        String sql = MetricCompiler.sql(stock(List.of("warehouse", "article"), null, VALUE_AND_COUNT, List.of(),
            "pct", new Share("consumption_value"), "pos", new Rank("n"),
            "abc", cut("consumption_value", List.of("80", "95"), "A", "B", "C")));
        assertThat(sql.replace("PARTITION BY \"_label0\"", "")).doesNotContain("PARTITION BY");
        assertThat(sql).contains("sum(\"consumption_value\") OVER () AS \"pct_total\"")
            .contains("rank() OVER (ORDER BY \"n\" DESC NULLS LAST)")
            .contains("sum(\"_w0\"::numeric) OVER (ORDER BY \"_w0\" DESC NULLS LAST RANGE BETWEEN")
            .contains("count(*) OVER (PARTITION BY \"_label0\") END AS \"abc_count\"")
            .endsWith("sum(\"_disputed\") OVER ()::bigint AS \"_disputed\" FROM c");
        String noCut = MetricCompiler.sql(stock(List.of("warehouse", "article"), null, VALUE_AND_COUNT, List.of(),
            "pct", new Share("consumption_value")));
        assertThat(noCut).doesNotContain("PARTITION BY").doesNotContain("_w0")
            .endsWith("sum(\"_disputed\") OVER ()::bigint AS \"_disputed\" FROM g");
    }

    /** With a grain and a dimension, the period is the population: the grain's output column is the partition key. */
    @Test
    void aGrainIsAPartitionKey() {
        Validated v = stock(List.of("article"), new Grain("month", "moved_at"), VALUE_AND_COUNT, List.of("month"),
            "abc", cut("consumption_value", List.of("80", "95"), "A", "B", "C"));
        String sql = MetricCompiler.sql(v);
        assertThat(sql).contains("OVER (PARTITION BY \"month\" ORDER BY \"_w0\" DESC NULLS LAST RANGE")
            .contains("count(*) OVER (PARTITION BY \"month\", \"_label0\")")
            .endsWith("sum(\"_disputed\") OVER (PARTITION BY \"month\")::bigint AS \"_disputed\" FROM c")
            .doesNotContain("PARTITION BY date_trunc");
        assertThat(outputNames(sql)).startsWith("article", "month", "consumption_value", "n");
    }

    /** Keys, grain, measures, each entry with its companions in declared order, {@code _disputed} last. */
    @Test
    void theColumnsComeInViewOrder() {
        Validated v = stock(List.of("article"), new Grain("month", "moved_at"), VALUE_AND_COUNT, List.of("month"),
            "pct", new Share("consumption_value"), "abc", cut("n", List.of("80", "95"), "A", "B", "C"),
            "pos", new Rank("consumption_value"));
        List<String> values = List.of("consumption_value", "n", "pct", "pct_total", "abc", "abc_before", "abc_count",
            "abc_count_share", "abc_share", "abc_population", "abc_unclassified", "pos", "pos_population");
        assertThat(MetricCompiler.valueColumns(v)).containsExactlyElementsOf(values);
        List<String> view = new ArrayList<>(List.of("article", "month"));
        view.addAll(values);
        view.add("_disputed");
        assertThat(outputNames(MetricCompiler.sql(v))).containsExactlyElementsOf(view);
    }

    /** Two cuts and a share over one measure: each cut its own internal columns, no output column twice. */
    @Test
    void twoCutsAndAShareOfOneMeasureCompile() {
        Validated v = stock(List.of("warehouse", "article"), null, VALUE_AND_COUNT, List.of("warehouse"),
            "abc", cut("consumption_value", List.of("80", "95"), "A", "B", "C"),
            "pct", new Share("consumption_value"),
            "head", cut("consumption_value", List.of("0.0001"), "HEAD", "TAIL"));
        String sql = MetricCompiler.sql(v);
        for (String internal : List.of("_w0", "_w1", "_before0", "_before1", "_label0", "_label1"))
            assertThat(sql.split("AS \"" + internal + "\"", -1)).as(internal + " defined once").hasSize(2);
        assertThat(sql).contains("WHEN \"_before1\" < 0.0001 THEN 'HEAD' ELSE 'TAIL' END AS \"_label1\"")
            .contains("\"_label0\" AS \"abc\"").contains("\"_label1\" AS \"head\"")
            .contains("count(\"_w1\") OVER (PARTITION BY \"warehouse\") AS \"head_population\"");
        List<String> names = outputNames(sql);
        assertThat(names).doesNotHaveDuplicates().endsWith("_disputed");
        assertThat(names.subList(0, names.size() - 1)).noneMatch(name -> name.startsWith("_"));
        assertThat(names.subList(4, names.size() - 1)).containsExactlyElementsOf(v.across().stream()
            .map(AcrossColumn::column).toList());
    }

    /** A point stores every value column as JSON, the label a JSON string; the published view casts each back. */
    @Test
    void aMaterialisedMetricStoresAndPublishesItsAcrossColumns() {
        Validated v = stock(STOCK_CONSUMPTION.replace("  scope: stock\n", "  scope: stock\n  materialize: true\n"));
        List<String> values = MetricCompiler.valueColumns(v);
        assertThat(values).containsExactly("consumption_value", "weight", "weight_total", "position",
            "position_population", "abc_class", "abc_class_before", "abc_class_count", "abc_class_count_share",
            "abc_class_share", "abc_class_population", "abc_class_unclassified");
        String warehouse = JoinKeys.normalised("\"warehouse\"");
        String article = JoinKeys.normalised("\"article\"");
        assertThat(MetricCompiler.pointsInsert(v, Map.of("warehouse", "text", "article", "text"))).isEqualTo(
            "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed, join_key) SELECT ?, ?, "
                + "jsonb_build_object('warehouse', \"warehouse\"::text, 'article', \"article\"::text), "
                + "jsonb_build_object(" + String.join(", ", values.stream()
                    .map(c -> "'" + c + "', to_jsonb(\"" + c + "\")").toList()) + "), "
                + "\"_disputed\", (CASE WHEN " + warehouse + " IS NULL OR " + article + " IS NULL THEN NULL ELSE "
                + "sha256(convert_to(jsonb_build_array(" + warehouse + ", " + article + ")::text, 'UTF8')) END) "
                + "FROM core.metric_compute_stock_consumption");
        // the compute view's catalogue types, as MetricAcrossIT reads them
        Map<String, String> types = new LinkedHashMap<>();
        for (String column : List.of("warehouse text", "article text", "consumption_value numeric", "weight numeric",
                "weight_total numeric", "position bigint", "position_population bigint", "abc_class text",
                "abc_class_before numeric", "abc_class_count bigint", "abc_class_count_share numeric",
                "abc_class_share numeric", "abc_class_population bigint", "abc_class_unclassified bigint",
                "_disputed bigint")) {
            String[] nameAndType = column.split(" ");
            types.put(nameAndType[0], nameAndType[1]);
        }
        assertThat(MetricCompiler.publishedStatements(v, 2, types).getFirst()).isEqualTo(
            "CREATE VIEW connector.\"metric_stock_consumption\" WITH (security_invoker = true) AS SELECT "
                + "(p.group_key ->> 'warehouse')::text AS \"warehouse\", "
                + "(p.group_key ->> 'article')::text AS \"article\", "
                + String.join(", ", values.stream()
                    .map(c -> "(p.measures ->> '" + c + "')::" + types.get(c) + " AS \"" + c + "\"").toList())
                + ", p.disputed::bigint AS \"_disputed\" FROM core.metric_point p JOIN core.metric_generation g "
                + "ON g.id = p.generation_id AND g.tenant_id = p.tenant_id "
                + "WHERE g.metric = 'stock_consumption' AND g.definition_version = 2 AND g.current"
                + " AND g.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint");
        assertThat(MetricCompiler.publishedStatements(v, 2, types).getFirst())
            .contains("(p.measures ->> 'abc_class')::text AS \"abc_class\"")
            .contains("(p.measures ->> 'abc_class_count')::bigint AS \"abc_class_count\"")
            .contains("(p.measures ->> 'abc_class_share')::numeric AS \"abc_class_share\"");
    }

    /**
     * PostgreSQL passes at most 100 arguments to a function: the widest metric (every key, every measure, every entry a
     * cut, the widest entry) still stores its keys and its values in one {@code jsonb_build_object} each.
     */
    @Test
    void theWidestMetricStoresItsValuesInOneCall() {
        LinkedHashMap<String, Measure> ms = new LinkedHashMap<>();
        for (int i = 0; i < MetricManifestParser.MAX_MEASURES; i++) ms.put("m" + i, agg("sum", "quantity", "EUR"));
        Object[] entries = new Object[2 * MetricManifestParser.MAX_ACROSS];
        for (int i = 0; i < MetricManifestParser.MAX_ACROSS; i++) {
            entries[2 * i] = "c" + i;
            entries[2 * i + 1] = cut("m" + i, List.of("80", "95"), "A", "B", "C");
        }
        Validated v = stock(List.of("warehouse", "article", "type"), new Grain("month", "moved_at"), ms,
            List.of("month"), entries);

        List<Integer> arguments = jsonbBuildObjectArguments(MetricCompiler.pointsInsert(v,
            Map.of("warehouse", "text", "article", "text", "type", "text")));

        assertThat(arguments).containsExactly(2 * (MetricManifestParser.MAX_BY_COLUMNS + 1),
            2 * MetricCompiler.valueColumns(v).size());
        assertThat(arguments).allSatisfy(n -> assertThat(n).isLessThanOrEqualTo(100));
        assertThat(MetricCompiler.pointsInsert(v, Map.of("warehouse", "text", "article", "text", "type", "text")))
            .as("50 pairs or fewer: one call, as before").doesNotContain("||");
    }

    /** The argument count of each {@code jsonb_build_object(…)} call in {@code sql}, in order. */
    private static List<Integer> jsonbBuildObjectArguments(String sql) {
        String call = "jsonb_build_object(";
        List<Integer> counts = new ArrayList<>();
        for (int at = sql.indexOf(call); at >= 0; at = sql.indexOf(call, at + 1)) {
            int depth = 0;
            int arguments = 1;
            for (int i = at + call.length(); depth >= 0; i++) {
                char ch = sql.charAt(i);
                if (ch == '(') depth++;
                else if (ch == ')') depth--;
                else if (ch == ',' && depth == 0) arguments++;
            }
            counts.add(arguments);
        }
        return counts;
    }

    /**
     * f0 a sum of 16 terms, f1 {@code k} times f0, f2 eight times f1, and four wide cuts over f0: the grouped SELECT
     * grows by about 2 KB a step of {@code k}, less than the cuts weigh.
     */
    private static Validated nearTheLimit(int k) {
        LinkedHashMap<String, Measure> ms = measures("f0", agg("sum", "quantity" + " + quantity".repeat(15), "EUR"),
            "f1", formula(String.join(" + ", Collections.nCopies(k, "f0")), "EUR"),
            "f2", formula(String.join(" + ", Collections.nCopies(8, "f1")), "EUR"));
        List<String> bounds = List.of("10", "20", "30", "40", "50", "60", "70", "80", "90");
        String[] labels = new String[10];
        for (int i = 0; i < labels.length; i++) labels[i] = "L" + i + "x".repeat(14);
        Object[] entries = new Object[8];
        for (int i = 0; i < 4; i++) {
            entries[2 * i] = "cut" + i + "_" + "x".repeat(35);
            entries[2 * i + 1] = cut("f0", bounds, labels);
        }
        return stock(List.of("warehouse", "article"), null, ms, List.of("warehouse"), entries);
    }

    /** The grouped SELECT and the whole statement are each held to 64 KiB: a refusal names the part that passed it. */
    @Test
    void theSqlLimitNamesThePartThatPassesIt() {
        boolean acrossRefused = false;
        for (int k = 1; k < 40; k++) {
            Validated v = nearTheLimit(k);
            int grouped = MetricCompiler.select(v).toSql().length();
            if (grouped > MetricCompiler.MAX_SQL) {
                assertThatThrownBy(() -> MetricCompiler.buildStatements(v)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("spec.measures: the metric expands past 64 KiB of SQL; reference fewer measures");
                assertThat(acrossRefused).as("a step whose grouped SELECT fits and whose across does not").isTrue();
                return;
            }
            if (grouped > MetricCompiler.MAX_SQL - 3000) {
                assertThatThrownBy(() -> MetricCompiler.buildStatements(v)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("spec.across: the metric and its across entries expand past 64 KiB of SQL; "
                        + "declare fewer entries or reference fewer measures");
                acrossRefused = true;
            }
        }
        throw new AssertionError("the grouped SELECT never passed the limit");
    }

    /** {@link #nearTheLimit}'s measures with four over_time entries of {@code f0}, and one cut when {@code across}. */
    private static Validated nearTheLimitOverTime(int k, boolean across) {
        LinkedHashMap<String, Measure> ms = measures("f0", agg("sum", "quantity" + " + quantity".repeat(15), "EUR"),
            "f1", formula(String.join(" + ", Collections.nCopies(k, "f0")), "EUR"),
            "f2", formula(String.join(" + ", Collections.nCopies(8, "f1")), "EUR"));
        LinkedHashMap<String, AcrossMeasure> cuts = new LinkedHashMap<>();
        if (across) cuts.put("cut0", cut("f0", List.of("50"), "A", "B"));
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++)
            entries.put("series" + i, new OverTime.Entry("series" + i, "f0", new Grain("week", "moved_at"), 12));
        return MetricValidator.validate(new MetricManifest("stock_consumption", "stock", "T", null, "stock_movement",
            List.of(), List.of("warehouse", "article"), null, ms, true, new Across(List.of(), cuts),
            new OverTime(entries)), STOCK);
    }

    /** #2248: the over_time entries count in the statement's limit; its refusal names them, and across beside them. */
    @Test
    void theSqlLimitNamesTheOverTimeEntries() {
        assertThat(firstRefusal(false)).isEqualTo("spec.over_time: the metric and its over_time entries expand past "
            + "64 KiB of SQL; declare fewer entries or reference fewer measures");
        assertThat(firstRefusal(true)).isEqualTo("spec.across and spec.over_time: the metric and its across and "
            + "over_time entries expand past 64 KiB of SQL; declare fewer entries or reference fewer measures");
    }

    /** The first refusal as the measures grow, while their grouped SELECT still fits: the entries passed the limit. */
    private static String firstRefusal(boolean across) {
        for (int k = 1; k < 40; k++) {
            Validated v = nearTheLimitOverTime(k, across);
            assertThat(MetricCompiler.select(v).toSql().length()).as("the entries never passed the limit")
                .isLessThanOrEqualTo(MetricCompiler.MAX_SQL);
            try {
                MetricCompiler.sql(v);
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
        }
        throw new AssertionError("never refused");
    }

    // ── spec.over_time (#2248) ───────────────────────────────────────────────────────────────────

    private static Validated weekly() {
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("demande", new OverTime.Entry("demande", "total", new Grain("week", "due"), 12));
        return MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder", List.of(),
            List.of("segment"), null, measures("total", agg("sum", "amount", "EUR")), true, Across.NONE,
            new OverTime(entries)), entity(Set.of(), "Europe/Paris"));
    }

    /** #2299: a series of a filtered measure sums its filtered value, period by period. */
    @Test
    void overTimeReadsAFilteredMeasureWithItsFilter() {
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("retards", new OverTime.Entry("retards", "late", new Grain("week", "due"), 12));
        Validated v = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(), List.of("segment"), null, measures("late", filtered(new Measure.CountRows(), "quantity>10")),
            true, Across.NONE, new OverTime(entries)), entity(Set.of(), "Europe/Paris"));
        String filtered = "count(*) FILTER (WHERE " + FilterSql.inlined(ViewFilter.parse("quantity>10"), "integer") + ")";
        assertThat(MetricCompiler.sql(v)).contains(filtered + " AS \"late\"", filtered + " AS _v FROM");
    }

    @Test
    void overTimeAddsItsCtesAfterG() {
        String sql = MetricCompiler.sql(weekly());
        assertThat(sql).startsWith("WITH g AS (SELECT \"segment\", sum(\"amount\") AS \"total\"");
        assertThat(sql.indexOf("ot0_rows AS (")).isGreaterThan(sql.indexOf("WITH g AS ("));
        assertThat(sql).contains("\"demande_mean\"", "\"demande_stddev\"", "\"demande_period_start\"",
            "\"demande_period_end\"", "\"demande_period_count\"", "\"demande_coverage_as_of\"");
    }

    /**
     * #2248 review: every join on the groups' keys hashes on one value, the keys as a JSON array (a NULL key is a
     * value there), never on IS NOT DISTINCT FROM, which PostgreSQL can neither hash nor merge: quadratic in the groups.
     */
    @Test
    void theKeyJoinsHashOnOneValue() {
        String sql = MetricCompiler.sql(weekly());
        assertThat(sql).doesNotContain("IS NOT DISTINCT FROM");
        assertThat(sql).contains("jsonb_build_array(\"segment\") AS _k", "s0._k = jsonb_build_array(g.\"segment\")",
            "r._k = f._k AND r._p = s._p::date");
    }

    /** A row whose date the sources dispute may belong to another period: its group counts it disputed (#2318). */
    @Test
    void anOverTimeEntryDisputesItsDateColumn() {
        assertThat(MetricCompiler.sql(weekly())).contains("ARRAY['amount', 'segment', 'due']) AS \"_disputed\"");
    }

    @Test
    void theComputeViewReadsTheSettingWithMissingOk() {
        assertThat(MetricCompiler.sql(weekly()))
            .contains("NULLIF(current_setting('lumnik.metric_coverage_as_of', true), '')::timestamptz");
    }

    @Test
    void eachStatisticIsItsOwnSql() {
        assertThat(new SeriesStatistic.Mean().sql("v")).isEqualTo("avg(v)");
        assertThat(new SeriesStatistic.StddevPop().sql("v")).isEqualTo("stddev_pop(v)");
        assertThat(SeriesStatistic.socle()).extracting(SeriesStatistic::suffix).containsExactly("mean", "stddev");
    }

    @Test
    void theSeriesBuilderNeedsNoStatistic() {
        Validated v = weekly();
        OverTime.Entry e = v.m().overTime().entries().get("demande");
        String ctes = String.join(", ", OverTimeSql.ctes(MetricCompiler.select(v), e, 0, List.of(), v.e()));
        assertThat(ctes).contains("ot0_rows AS (", "ot0_bounds AS (", "ot0_first AS (", "ot0_series AS (",
            "ot0_stats AS (", "generate_series");
        assertThat(OverTimeSql.columns(e, 0, List.of())).extracting(c -> c.substring(c.lastIndexOf(' ') + 1))
            .containsExactly("\"demande_period_start\"", "\"demande_period_end\"", "\"demande_period_count\"",
                "\"demande_coverage_as_of\"");
    }

    @Test
    void thePublishedViewCarriesTheOverTimeColumns() {
        Validated v = weekly();
        assertThat(MetricCompiler.valueColumns(v)).containsExactly("total", "demande_mean", "demande_stddev",
            "demande_period_start", "demande_period_end", "demande_period_count", "demande_coverage_as_of");
    }

    // ── preset: xyz (#2249) ──────────────────────────────────────────────────────────────────────

    private static Validated weeklyXyz() {
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("xyz", new OverTime.Entry("xyz", "total", new Grain("week", "due"), 12,
            new SeriesPreset.Xyz(SeriesPreset.Xyz.BOUNDS)));
        return MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder", List.of(),
            List.of("segment"), null, measures("total", agg("sum", "amount", "EUR")), true, Across.NONE,
            new OverTime(entries)), entity(Set.of(), "Europe/Paris"));
    }

    @Test
    void theSeriesBuilderKnowsNoPreset() {
        Validated v = weeklyXyz();
        OverTime.Entry e = v.m().overTime().entries().get("xyz");
        String ctes = String.join(", ", OverTimeSql.ctes(MetricCompiler.select(v), e, 0, e.statistics(), v.e()));
        assertThat(ctes).contains("AS _negative_periods").doesNotContain("'X'");
        assertThat(MetricCompiler.sql(v)).contains("s0._n >= 8", "'X'", "AS \"xyz\"", "AS \"xyz_cv\"",
            "AS \"xyz_negative_periods\"");
    }

    /** #2333: a season names its months, and for a week the rule that places it; without one, the rule is as before. */
    @Test
    void aSeasonsRuleNamesItsMonths() {
        OverTime.Entry week = new OverTime.Entry("e", "total", new Grain("week", "due"), 26, null,
            new OverTime.Season(3, 8));
        assertThat(MetricCompiler.overTimeDefinition(week, "UTC")).isEqualTo("series of total by week of due (UTC): the "
            + "26 complete weeks of March to August before the sources' coverage (a week in the month of its Thursday), "
            + "from the group's first week, a week with no row counting 0");
        OverTime.Entry day = new OverTime.Entry("e", "total", new Grain("day", "due"), 10, null,
            new OverTime.Season(7, 7));
        assertThat(MetricCompiler.overTimeDefinition(day, "UTC")).isEqualTo("series of total by day of due (UTC): the "
            + "10 complete days of July before the sources' coverage, from the group's first day, a day with no row "
            + "counting 0");
        assertThat(String.join(", ", OverTimeSql.ctes(MetricCompiler.select(weeklyXyz()),
            weeklyXyz().m().overTime().entries().get("xyz"), 0, List.of(), weeklyXyz().e())))
            .as("an entry without a season reads every period").doesNotContain("extract(month");
    }

    @Test
    void anXyzEntrysRuleNamesItsBounds() {
        OverTime.Entry e = weeklyXyz().m().overTime().entries().get("xyz");
        assertThat(MetricCompiler.overTimeDefinition(e, "UTC")).isEqualTo("series of total by week of due (UTC): the 12 "
            + "complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0; "
            + "class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 "
            + "periods, with a "
            + "mean of 0 or less, or a negative period");
    }

    @Test
    void theCitationCarriesTheClassRoleAndItsLabels() {
        ObjectMapper json = new ObjectMapper();
        JsonNode e = json.valueToTree(MetricCompiler.citation(weeklyXyz())).path("overTime").get(0);
        assertThat(e.path("labels").toString()).isEqualTo("[\"X\",\"Y\",\"Z\"]");
        assertThat(e.path("columns")).extracting(c -> c.path("column").asText(), c -> c.path("role").asText(),
            c -> c.path("unit").textValue()).startsWith(
            tuple("xyz", "class", null),
            tuple("xyz_cv", "statistic", null),
            tuple("xyz_mean", "statistic", "EUR"),
            tuple("xyz_stddev", "statistic", "EUR"),
            tuple("xyz_negative_periods", "proof", null));
        assertThat(json.valueToTree(MetricCompiler.citation(weekly())).path("overTime").get(0).has("labels"))
            .as("no preset, no labels").isFalse();
        // the preset says which columns explain an empty class; a reader shows those, never knowing their names
        assertThat(e.path("columns")).filteredOn(c -> c.path("explainsUnclassified").asBoolean())
            .extracting(c -> c.path("column").asText()).containsExactly("xyz_negative_periods", "xyz_period_count");
    }

    // ── spec.periods (#2304) ─────────────────────────────────────────────────────────────────────

    /** A quarter to date of {@code due} over a sum and a count, with {@code formulas} ({@code name, text, unit}). */
    private static Validated quarterly(OverTime overTime, String... formulas) {
        LinkedHashMap<String, Periods.Formula> declared = new LinkedHashMap<>();
        for (int i = 0; i < formulas.length; i += 3)
            declared.put(formulas[i], new Periods.Formula(formulas[i + 1], formulas[i + 2]));
        LinkedHashMap<String, Periods.Entry> entries = new LinkedHashMap<>();
        entries.put("trimestre", new Periods.Entry("trimestre", "due", "quarter", Periods.Compare.TO_DATE, 1,
            List.of("total", "n"), declared));
        return MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder", List.of(),
            List.of("segment"), null, measures("total", agg("sum", "amount", "EUR"), "n", new Measure.CountRows()), true,
            Across.NONE, overTime, new Periods(entries)), entity(Set.of(), "Europe/Paris"));
    }

    private static Validated quarterly() {
        return quarterly(OverTime.NONE, "croissance", "round((total_current - total_previous) / total_previous * 100, 1)",
            "%");
    }

    /** The base chain is g, go, gp, then gf: an entry's windows read the series' row, its formulas read its sides. */
    @Test
    void periodsComeAfterOverTime() {
        LinkedHashMap<String, OverTime.Entry> series = new LinkedHashMap<>();
        series.put("demande", new OverTime.Entry("demande", "total", new Grain("week", "due"), 12));
        String sql = MetricCompiler.sql(quarterly(new OverTime(series), "ecart", "total_current - total_previous",
            "EUR"));
        List<Integer> order = List.of(sql.indexOf("WITH g AS ("), sql.indexOf(", go AS (SELECT g.*, "),
            sql.indexOf(", pe0_bounds AS ("), sql.indexOf(", pe0_v AS ("), sql.indexOf(", gp AS (SELECT go.*, "),
            sql.indexOf(", gf AS (SELECT gp.*, "));
        assertThat(order).doesNotContain(-1).isSorted();
        assertThat(sql).contains(" FROM go LEFT JOIN pe0_v pv0 ON pv0._k = jsonb_build_array(go.\"segment\") "
            + "CROSS JOIN pe0_bounds pb0)").endsWith(", \"_disputed\" FROM gf");
    }

    /** An entry without formulas ends its chain at gp. */
    @Test
    void anEntryWithoutFormulasEndsAtGp() {
        String sql = MetricCompiler.sql(quarterly(OverTime.NONE));
        assertThat(sql).contains(", gp AS (SELECT g.*, ").doesNotContain("gf AS (").endsWith(" FROM gp");
    }

    /** A row whose {@code on} date the sources dispute may sit in the other window, or in none: it is disputed (#2318). */
    @Test
    void aPeriodsEntryDisputesItsOnColumn() {
        assertThat(MetricCompiler.sql(quarterly())).contains("ARRAY['amount', 'segment', 'due']) AS \"_disputed\"");
    }

    /** PostgreSQL has no quarter interval unit. */
    @Test
    void aQuarterStepsByThreeMonths() {
        assertThat(MetricCompiler.sql(quarterly())).contains("interval '3 months'").doesNotContain("'1 quarter'");
    }

    @Test
    void periodsReadTheSettingWithMissingOk() {
        assertThat(MetricCompiler.sql(quarterly()))
            .contains("NULLIF(current_setting('lumnik.metric_coverage_as_of', true), '')::timestamptz");
    }

    /** A formula reading an earlier one reads it whole: (a - b) * 2, never a - b * 2; null without a day to read. */
    @Test
    void anEarlierFormulaIsInlinedInParentheses() {
        String sql = MetricCompiler.sql(quarterly(OverTime.NONE, "ecart", "total_current - total_previous", "EUR",
            "double", "ecart * 2", "EUR"));
        assertThat(sql).contains("(CASE WHEN \"trimestre_days\" > 0 THEN (\"trimestre_total_current\" - "
            + "\"trimestre_total_previous\") * 2 END)::numeric AS \"trimestre_double\"");
    }

    /** Every column of an entry is stored with the point, in the view's order. */
    @Test
    void thePublishedViewCarriesThePeriodsColumns() {
        assertThat(MetricCompiler.valueColumns(quarterly())).containsExactly("total", "n", "trimestre_total_current",
            "trimestre_total_previous", "trimestre_n_current", "trimestre_n_previous", "trimestre_croissance",
            "trimestre_current_start", "trimestre_current_end", "trimestre_previous_start", "trimestre_previous_end",
            "trimestre_days", "trimestre_coverage_as_of");
    }

    /**
     * PostgreSQL passes at most 100 arguments to a function: one entry over sixteen measures stores 54 values, so a point
     * joins its values from calls of at most 50 pairs each, in view order, with {@code ||}.
     */
    @Test
    void aWidePeriodsMetricStoresItsValuesInCallsOfFiftyPairs() {
        LinkedHashMap<String, Measure> ms = new LinkedHashMap<>();
        for (int i = 0; i < MetricManifestParser.MAX_MEASURES; i++) ms.put("m" + i, agg("sum", "amount", "EUR"));
        LinkedHashMap<String, Periods.Entry> entries = new LinkedHashMap<>();
        entries.put("trimestre", new Periods.Entry("trimestre", "due", "quarter", Periods.Compare.TO_DATE, 1,
            List.copyOf(ms.keySet()), new LinkedHashMap<>()));
        Validated v = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(), List.of("segment"), null, ms, true, Across.NONE, OverTime.NONE, new Periods(entries)),
            entity(Set.of(), "Europe/Paris"));
        List<String> pairs = MetricCompiler.valueColumns(v).stream().map(c -> "'" + c + "', to_jsonb(\"" + c + "\")")
            .toList();
        assertThat(pairs).hasSize(54);

        String sql = MetricCompiler.pointsInsert(v, Map.of("segment", "text"));

        assertThat(jsonbBuildObjectArguments(sql)).containsExactly(2, 100, 8);
        assertThat(sql).contains(", jsonb_build_object(" + String.join(", ", pairs.subList(0, 50)) + ") || "
            + "jsonb_build_object(" + String.join(", ", pairs.subList(50, 54)) + "), \"_disputed\", ");
    }

    /** Each formula reading the one before it eight times: the fifth passes 64 KiB, and is named. */
    @Test
    void anEntryFormulaThatExpandsPast64KiBIsRefused() {
        Validated v = quarterly(OverTime.NONE, "f1", "total_current + total_previous", "EUR",
            "f2", "f1 + f1 + f1 + f1 + f1 + f1 + f1 + f1", "EUR", "f3", "f2 + f2 + f2 + f2 + f2 + f2 + f2 + f2", "EUR",
            "f4", "f3 + f3 + f3 + f3 + f3 + f3 + f3 + f3", "EUR", "f5", "f4 + f4 + f4 + f4 + f4 + f4 + f4 + f4", "EUR");
        assertThatThrownBy(() -> MetricCompiler.sql(v)).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.periods.trimestre.formulas.f5: the formula expands past 64 KiB of SQL; reference fewer "
                + "formulas");
    }

    /** {@link #nearTheLimitOverTime}'s measures with four periods entries over {@code f0}, beside the others asked. */
    private static Validated nearTheLimitPeriods(int k, boolean all) {
        LinkedHashMap<String, Measure> ms = measures("f0", agg("sum", "quantity" + " + quantity".repeat(15), "EUR"),
            "f1", formula(String.join(" + ", Collections.nCopies(k, "f0")), "EUR"),
            "f2", formula(String.join(" + ", Collections.nCopies(8, "f1")), "EUR"));
        LinkedHashMap<String, AcrossMeasure> cuts = new LinkedHashMap<>();
        LinkedHashMap<String, OverTime.Entry> series = new LinkedHashMap<>();
        if (all) {
            cuts.put("cut0", cut("f0", List.of("50"), "A", "B"));
            series.put("series0", new OverTime.Entry("series0", "f0", new Grain("week", "moved_at"), 12));
        }
        LinkedHashMap<String, Periods.Entry> entries = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++)
            entries.put("window" + i, new Periods.Entry("window" + i, "moved_at", "month", Periods.Compare.TO_DATE, 1,
                List.of("f0"), new LinkedHashMap<>()));
        return MetricValidator.validate(new MetricManifest("stock_consumption", "stock", "T", null, "stock_movement",
            List.of(), List.of("warehouse", "article"), null, ms, true, new Across(List.of(), cuts),
            new OverTime(series), new Periods(entries)), STOCK);
    }

    /** #2304: the periods entries count in the statement's limit; its refusal names them, and the others beside them. */
    @Test
    void theSqlLimitNamesThePeriodsEntries() {
        assertThat(firstPeriodsRefusal(false)).isEqualTo("spec.periods: the metric and its periods entries expand past "
            + "64 KiB of SQL; declare fewer entries or reference fewer measures");
        assertThat(firstPeriodsRefusal(true)).isEqualTo("spec.across, spec.over_time and spec.periods: the metric and "
            + "its across, over_time and periods entries expand past 64 KiB of SQL; declare fewer entries or reference "
            + "fewer measures");
    }

    // ── spec.durations (#2330) ───────────────────────────────────────────────────────────────────

    private static EntityColumns lines(Set<String> match) {
        return new EntityColumns("AcmeLines", Set.of("desk"), Map.of("line_no", "text", "fournisseur", "text",
            "commande_le", "date", "promis_le", "date", "recu_le", "timestamp with time zone",
            "recu_local", "timestamp without time zone"), Map.of(), match, "Europe/Paris");
    }

    private static Validated lines(String spec, Set<String> match) {
        return MetricValidator.validate(MetricManifestParser.INSTANCE.parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: late_lines
            spec:
              scope: desk
              title: T
              source: { entity: AcmeLines }
            """ + spec.indent(2)), lines(match));
    }

    private static final String LATE_LINES = """
        materialize: true
        by: [fournisseur]
        measures:
          n: { count: retard }
          late: { count: rows, where: [retard>7] }
        durations:
          retard: { from: promis_le, to: recu_le, open: coverage }
          delai_promis: { from: commande_le, to: promis_le, open: empty }""";

    private static final String PROMIS_DAY = "\"promis_le\"";
    private static final String RECU_DAY = "(date_trunc('day', \"recu_le\" AT TIME ZONE 'Europe/Paris'))::date";
    private static final String COMMANDE_DAY = "\"commande_le\"";

    /** A metric without durations reads the entity view itself, byte for byte as before. */
    @Test
    void noDurationKeepsTheView() {
        Validated v = lines("""
            by: [fournisseur]
            measures:
              n: { count: rows }""", Set.of());
        assertThat(MetricCompiler.sql(v)).isEqualTo("SELECT \"fournisseur\", count(*) AS \"n\", count(*) FILTER "
            + "(WHERE \"_conflicts\" ?| ARRAY['fournisseur']) AS \"_disputed\" FROM connector.\"v_acmelines\" "
            + "GROUP BY \"fournisseur\"");
    }

    /** Every duration in one subselect over the entity view, each its two days subtracted; never the clock. */
    @Test
    void durationsReadThroughOneSubselect() {
        String sql = MetricCompiler.sql(lines(LATE_LINES, Set.of()));
        assertThat(sql).contains(" FROM (SELECT *, coalesce(" + RECU_DAY + ", (SELECT (NULLIF(current_setting("
            + "'lumnik.metric_coverage_as_of', true), '')::timestamptz AT TIME ZONE 'Europe/Paris')::date)) - "
            + PROMIS_DAY + " AS \"retard\", " + PROMIS_DAY + " - " + COMMANDE_DAY + " AS \"delai_promis\" "
            + "FROM connector.\"v_acmelines\") r GROUP BY \"fournisseur\"");
        assertThat(sql.split("\\(SELECT \\*", -1)).as("one subselect").hasSize(2);
        assertThat(sql.toLowerCase(Locale.ROOT)).doesNotContain("now()").doesNotContain("current_date");
    }

    /** #2399: a closed duration is the one helper an Entity's duration calls too, for any pair of date types. */
    @Test
    void aClosedDurationIsTheSharedRule() {
        EntityColumns e = lines(Set.of());
        for (String[] pair : new String[][] {{"commande_le", "promis_le"}, {"promis_le", "recu_le"},
            {"recu_le", "recu_local"}, {"recu_local", "commande_le"}})
            assertThat(MetricCompiler.durationSql(new Durations.Duration("d", pair[0], pair[1], Durations.Open.EMPTY), e))
                .isEqualTo(MetricCompiler.closedDurationSql(pair[0], e.pgTypes().get(pair[0]), pair[1],
                    e.pgTypes().get(pair[1]), e.zone()));
        assertThat(MetricCompiler.closedDurationSql("commande_le", "date", "recu_le", "timestamptz", "Europe/Paris"))
            .isEqualTo(RECU_DAY + " - " + COMMANDE_DAY);
    }

    /** A local timestamp is read as UTC, then as its day in the entity's zone, as a grain reads it. */
    @Test
    void aLocalTimestampIsReadAsUtc() {
        assertThat(MetricCompiler.durationSql(new Durations.Duration("retard", "promis_le", "recu_local",
            Durations.Open.EMPTY), lines(Set.of()))).isEqualTo("(date_trunc('day', (\"recu_local\" AT TIME ZONE 'UTC') "
            + "AT TIME ZONE 'Europe/Paris'))::date - " + PROMIS_DAY);
    }

    /** A periods entry reads its rows from the same subselect, so its windows see the durations. */
    @Test
    void aPeriodsWindowReadsTheDuration() {
        String sql = MetricCompiler.sql(lines(LATE_LINES + """

            periods:
              mois: { on: commande_le, period: month, compare: complete, measures: [late] }""", Set.of()));
        assertThat(sql).contains(" AS _day FROM (SELECT *, coalesce(")
            .contains(" AS \"delai_promis\" FROM connector.\"v_acmelines\") r) t CROSS JOIN pe0_bounds pb0");
    }

    /**
     * A duration is no column of the entity, so {@code _conflicts} never names it: a dispute on either of its dates
     * disputes the row. A match column among them stays out.
     */
    @Test
    void disputedReadsADurationsDates() {
        String spec = """
            materialize: true
            where: [delai_promis>=1]
            measures:
              n: { count: retard }
            durations:
              retard: { from: promis_le, to: recu_le, open: coverage }
              delai_promis: { from: commande_le, to: promis_le, open: empty }""";
        assertThat(MetricCompiler.sql(lines(spec, Set.of())))
            .contains("count(*) FILTER (WHERE \"_conflicts\" ?| ARRAY['promis_le', 'recu_le', 'commande_le']) "
                + "AS \"_disputed\"");
        assertThat(MetricCompiler.sql(lines(spec, Set.of("commande_le"))))
            .contains("count(*) FILTER (WHERE \"_conflicts\" ?| ARRAY['promis_le', 'recu_le']) AS \"_disputed\"");
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The spec's metric (#2330): the plausible promises of the season, the late lines, their rate, the mean delay. */
    private static final String SEASON = """
        materialize: true
        by: [fournisseur]
        where: [commande_le>=2026-03-01, commande_le<=2026-04-30, delai_promis>=1, delai_promis<=30]
        durations:
          delai_promis: { from: commande_le, to: promis_le, open: empty }
          retard: { from: promis_le, to: recu_le, open: coverage }
        measures:
          lignes: { count: retard }
          en_retard: { count: rows, where: [retard>7] }
          taux_retard: { formula: "round((en_retard / lignes) * 100, 1)", unit: "%" }
          retard_moyen: { avg: retard, unit: days }""";

    private static final String SEASON_OVER = " where commande_le>=2026-03-01 and commande_le<=2026-04-30 and "
        + "delai_promis>=1 and delai_promis<=30, by fournisseur";
    private static final String DELAI_PROMIS = "days from commande_le to promis_le (Europe/Paris), an open line left "
        + "empty";
    private static final String RETARD = "days from promis_le to recu_le (Europe/Paris), an open line counted to the "
        + "sources' coverage";

    /**
     * A measure that reads a duration carries its rule, unfolded, after the rows it is taken over: one clause per
     * duration it reads, in declared order. The metric's {@code where} reads {@code delai_promis} for every measure.
     */
    @Test
    void measureDefinitionUnfoldsItsDurations() {
        Validated v = lines(SEASON, Set.of());
        String clauses = "; delai_promis = " + DELAI_PROMIS + "; retard = " + RETARD;
        assertThat(MetricCompiler.measureDefinition(v, "en_retard")).isEqualTo("count(rows) filter (retard>7) where "
            + "commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by "
            + "fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; "
            + "retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage");
        assertThat(MetricCompiler.measureDefinition(v, "taux_retard"))
            .isEqualTo("formula(round((en_retard / lignes) * 100, 1))" + SEASON_OVER + clauses);
        assertThat(MetricCompiler.measureDefinition(v, "retard_moyen")).isEqualTo("avg(retard)" + SEASON_OVER + clauses);
    }

    /**
     * What a measure reads, in declared order: its own column and filters, the metric's {@code where}, and, for a
     * formula, transitively, the measures it reads. A measure that reads none keeps its definition.
     */
    @Test
    void durationsReadFollowsWhatAMeasureReads() {
        Validated v = lines("""
            materialize: true
            measures:
              n: { count: retard }
              plain: { count: rows }
              mixed: { avg: retard, where: [delai_promis>=1], unit: days }
              promised: { count: rows, where: [delai_promis>=1] }
              rate: { formula: "plain / n", unit: "%" }
              rate_of_rate: { formula: "rate * 100", unit: "%" }
            durations:
              retard: { from: promis_le, to: recu_le, open: coverage }
              delai_promis: { from: commande_le, to: promis_le, open: empty }""", Set.of());
        assertThat(MetricCompiler.durationsRead(v, List.of("n"))).containsExactly("retard");
        assertThat(MetricCompiler.durationsRead(v, List.of("plain"))).isEmpty();
        assertThat(MetricCompiler.durationsRead(v, List.of("mixed"))).as("declared order").containsExactly("retard", "delai_promis");
        assertThat(MetricCompiler.durationsRead(v, List.of("promised"))).containsExactly("delai_promis");
        assertThat(MetricCompiler.durationsRead(v, List.of("rate"))).containsExactly("retard");
        assertThat(MetricCompiler.durationsRead(v, List.of("rate_of_rate"))).as("transitively").containsExactly("retard");
        assertThat(MetricCompiler.measureDefinition(v, "plain")).isEqualTo("count(rows)");
        assertThat(MetricCompiler.measureDefinition(v, "promised"))
            .isEqualTo("count(rows) filter (delai_promis>=1); delai_promis = " + DELAI_PROMIS);
        assertThat(MetricCompiler.durationsRead(lines(SEASON, Set.of()), List.of("lignes"))).as("the where, for every measure")
            .containsExactly("delai_promis", "retard");
    }

    /** {@code ;} now separates a duration's clause: a value holding it is quoted, so definitions stay apart. */
    @Test
    void aSemicolonValueIsQuoted() {
        Validated v = validated(entity(Set.of(), null), List.of("segment=a;b"), List.of(), null,
            measures("n", filtered(new Measure.CountRows(), "segment=x; y")));
        assertThat(MetricCompiler.measureDefinition(v, "n")).isEqualTo("count(rows) filter (segment='x; y') where "
            + "segment='a;b'");
    }

    /** A metric that declares no duration writes every definition byte for byte as before, and cites none. */
    @Test
    void noDurationLeavesDefinitionsUnchanged() {
        Validated v = validated(entity(Set.of(), null), List.of("status=A"), List.of("segment"), null,
            measures("n", filtered(new Measure.CountRows(), "quantity>10"), "total", agg("sum", "amount", "EUR"),
                "rate", formula("n / total", "%")));
        assertThat(v.m().measures().keySet().stream().map(name -> MetricCompiler.measureDefinition(v, name)).toList())
            .containsExactly("count(rows) filter (quantity>10) where status=A, by segment",
                "sum(amount) where status=A, by segment", "formula(n / total) where status=A, by segment");
        Map<String, Object> citation = MetricCompiler.citation(v);
        assertThat(citation).doesNotContainKey("durations");
        JsonNode cited = JSON.valueToTree(citation).path("measures");
        assertThat(cited.findValuesAsText("definition")).containsExactly(
            "count(rows) filter (quantity>10) where status=A, by segment", "sum(amount) where status=A, by segment",
            "formula(n / total) where status=A, by segment");
        assertThat(cited.findValues("durations")).isEmpty();
    }

    /**
     * The citation lists each duration as written, in the entity's zone, with its rule; each measure names the ones
     * it reads. Read back, the card words end with the same clauses.
     */
    @Test
    void citationListsDurations() {
        Validated v = lines(SEASON, Set.of());
        JsonNode citation = JSON.valueToTree(MetricCompiler.citation(v));
        assertThat(citation.path("durations").toString()).isEqualTo("[{\"name\":\"delai_promis\","
            + "\"from\":\"commande_le\",\"to\":\"promis_le\",\"open\":\"empty\",\"zone\":\"Europe/Paris\","
            + "\"definition\":\"" + DELAI_PROMIS + "\"},{\"name\":\"retard\",\"from\":\"promis_le\",\"to\":\"recu_le\","
            + "\"open\":\"coverage\",\"zone\":\"Europe/Paris\",\"definition\":\"" + RETARD + "\"}]");
        assertThat(citation.path("measures").get(1).path("durations").toString())
            .isEqualTo("[\"delai_promis\",\"retard\"]");
        assertThat(citation.path("measures").get(1).path("definition").asText())
            .isEqualTo(MetricCompiler.measureDefinition(v, "en_retard"));

        StoredCitation stored = StoredCitation.of(v);
        assertThat(stored.durations()).extracting(StoredCitation.CitedDuration::name, StoredCitation.CitedDuration::open,
            StoredCitation.CitedDuration::definition).containsExactly(
            tuple("delai_promis", Durations.Open.EMPTY, DELAI_PROMIS), tuple("retard", Durations.Open.COVERAGE, RETARD));
        assertThat(stored.measures().get(1).durations()).containsExactly("delai_promis", "retard");
        assertThat(stored.durationClauses(stored.measures().get(1).durations()))
            .isEqualTo("; delai_promis = " + DELAI_PROMIS + "; retard = " + RETARD);
        assertThat(stored.measures().get(1).cited().definition())
            .isEqualTo(MetricCompiler.measureDefinition(v, "en_retard"));
    }

    /** A citation written before #2330 holds no durations: it still reads, with none. */
    @Test
    void anOldCitationReadsWithNoDurations() {
        StoredCitation old = StoredCitation.parse("m", """
            {"title":"T","measures":[{"column":"n","unit":null,"expression":"count(rows)","definition":"count(rows)"}]}""");
        assertThat(old.durations()).isEmpty();
        assertThat(old.measures().getFirst().durations()).isEmpty();
        assertThat(old.durationClauses(old.measures().getFirst().durations())).isEmpty();
    }

    /**
     * A measure that reads a duration states the rows it is taken over apart from its clauses; one that reads none
     * states nothing more than before #2330, and a citation without the field reads its rows from the definition's tail
     * after the expression, which is the whole of them when no clause follows.
     */
    @Test
    void theRowsAreStatedBesideTheClausesOnly() {
        JsonNode measures = JSON.valueToTree(MetricCompiler.citation(lines(SEASON, Set.of()))).path("measures");
        assertThat(measures.get(0).path("over").asText()).isEqualTo(SEASON_OVER.substring(1));
        assertThat(lines("""
            by: [fournisseur]
            measures:
              n: { count: rows }""", Set.of())).satisfies(v -> assertThat(JSON.valueToTree(MetricCompiler.citation(v))
            .path("measures").get(0).has("over")).isFalse());

        StoredCitation old = StoredCitation.parse("m", """
            {"title":"T","measures":[
              {"column":"late","unit":null,"expression":"count(rows) filter (s=x)",
               "definition":"count(rows) filter (s=x), by f"},
              {"column":"n","unit":null,"expression":"count(rows)","definition":"count(rows), by f"},
              {"column":"rate","unit":"%","expression":"formula(late / n)","definition":"formula(late / n), by f",
               "reads":["late","n"]}]}""");
        assertThat(old.measures()).extracting(StoredCitation.Measure::over).containsOnly("by f");
        assertThat(old.unfolded("rate"))
            .isEqualTo("formula(late / n); late = count(rows) filter (s=x); n = count(rows); over: by f");
    }

    /**
     * A decision unfolds a formula over its measures, each by its expression, then the rows once, then the rules of
     * the durations they read, once, in declared order: never inside {@code over:}, and with no empty {@code over:}
     * when the metric is one group over every row.
     */
    @Test
    void aFormulaUnfoldsItsDurationsOnceAfterTheRows() {
        String measures = """
            materialize: true
            durations:
              delai_promis: { from: commande_le, to: promis_le, open: empty }
              retard: { from: promis_le, to: recu_le, open: coverage }
            measures:
              late: { count: rows, where: [retard>7] }
              n: { count: rows }
              rate: { formula: "late / n", unit: "%" }""";
        assertThat(StoredCitation.of(lines(measures, Set.of())).unfolded("rate")).isEqualTo("formula(late / n); "
            + "late = count(rows) filter (retard>7); n = count(rows); retard = " + RETARD);
        assertThat(StoredCitation.of(lines(measures.replace("durations:", "by: [fournisseur]\ndurations:"), Set.of()))
            .unfolded("rate")).isEqualTo("formula(late / n); late = count(rows) filter (retard>7); n = count(rows); "
            + "over: by fournisseur; retard = " + RETARD);
        assertThat(StoredCitation.of(lines(SEASON, Set.of())).unfolded("taux_retard")).isEqualTo(
            "formula(round((en_retard / lignes) * 100, 1)); en_retard = count(rows) filter (retard>7); "
            + "lignes = count(retard); over:" + SEASON_OVER + "; delai_promis = " + DELAI_PROMIS + "; retard = " + RETARD);
        // #2362: each duration's rule is a part of its own, after the rows
        assertThat(StoredCitation.of(lines(SEASON, Set.of())).unfolding("taux_retard").parts()).endsWith(
            "over:" + SEASON_OVER, "delai_promis = " + DELAI_PROMIS, "retard = " + RETARD);
    }

    private static final String MONTH_RULE = "over commande_le, the last complete month against the complete month "
        + "before (Europe/Paris)";

    /** The season's late lines and every line, by month, and the share late: a periods formula over two sides. */
    private static Validated monthlyRate(String where) {
        return lines("""
            materialize: true
            by: [fournisseur]
            WHERE_durations:
              delai_promis: { from: commande_le, to: promis_le, open: empty }
              retard: { from: promis_le, to: recu_le, open: coverage }
            measures:
              en_retard: { count: rows, where: [retard>7] }
              lignes: { count: rows }
            periods:
              mois:
                on: commande_le
                period: month
                compare: complete
                measures: [en_retard, lignes]
                formulas:
                  taux: { formula: "en_retard_current / lignes_current", unit: "%" }
                  taux2: { formula: "taux * 100", unit: "%" }""".replace("WHERE_", where), Set.of());
    }

    /**
     * A periods formula's own definition carries the rules of the durations its sides' measures read (an earlier
     * formula's too) and the metric's {@code where}, once, before the entry's rule; unfolded, the same rules follow the
     * rows once, whichever measure was reached last.
     */
    @Test
    void aPeriodsFormulaCarriesTheDurationsItsSidesRead() {
        Validated v = monthlyRate("");
        Periods.Entry mois = v.m().periods().entries().get("mois");
        String retard = "; retard = " + RETARD;
        assertThat(MetricCompiler.periodsDefinition(v, mois, periodsColumn(v, "mois_taux"))).isEqualTo(
            "formula(mois_en_retard_current / mois_lignes_current), by fournisseur" + retard + "; " + MONTH_RULE);
        assertThat(MetricCompiler.periodsDefinition(v, mois, periodsColumn(v, "mois_taux2"))).isEqualTo(
            "formula(mois_taux * 100), by fournisseur" + retard + "; " + MONTH_RULE);
        assertThat(StoredCitation.of(v).unfolded("mois_taux")).startsWith("formula(mois_en_retard_current / "
            + "mois_lignes_current); ").endsWith("; en_retard = count(rows) filter (retard>7); lignes = count(rows); "
            + "over: by fournisseur" + retard + "; " + MONTH_RULE);

        Validated where = monthlyRate("where: [delai_promis>=1]\n");
        assertThat(MetricCompiler.periodsDefinition(where, mois, periodsColumn(where, "mois_taux"))).isEqualTo(
            "formula(mois_en_retard_current / mois_lignes_current) where delai_promis>=1, by fournisseur; "
            + "delai_promis = " + DELAI_PROMIS + retard + "; " + MONTH_RULE);
        assertThat(StoredCitation.of(where).unfolded("mois_taux")).endsWith("; over: where delai_promis>=1, by "
            + "fournisseur; delai_promis = " + DELAI_PROMIS + retard + "; " + MONTH_RULE);
        // #2362: the durations' rules, then the entry's, each a part of its own
        assertThat(StoredCitation.of(where).unfolding("mois_taux").parts()).endsWith(
            "over: where delai_promis>=1, by fournisseur", "delai_promis = " + DELAI_PROMIS, "retard = " + RETARD,
            MONTH_RULE);
    }

    private static PeriodColumns.PeriodColumn periodsColumn(Validated v, String column) {
        return v.periods().stream().filter(c -> c.column().equals(column)).findFirst().orElseThrow();
    }

    /** A periods side is its measure's definition, its durations included, then its window. */
    @Test
    void aPeriodsSideCarriesItsMeasuresDurations() {
        Validated v = lines(SEASON + """

            periods:
              mois: { on: commande_le, period: month, compare: complete, measures: [en_retard] }""", Set.of());
        PeriodColumns.PeriodColumn current = v.periods().stream()
            .filter(c -> c.role() == PeriodColumns.Role.CURRENT).findFirst().orElseThrow();
        assertThat(MetricCompiler.periodsDefinition(v, v.m().periods().entries().get("mois"), current))
            .isEqualTo(MetricCompiler.measureDefinition(v, "en_retard")
                + "; over commande_le, the last complete month (Europe/Paris)");
    }

    private static String firstPeriodsRefusal(boolean all) {
        for (int k = 1; k < 40; k++) {
            Validated v = nearTheLimitPeriods(k, all);
            assertThat(MetricCompiler.select(v).toSql().length()).as("the entries never passed the limit")
                .isLessThanOrEqualTo(MetricCompiler.MAX_SQL);
            try {
                MetricCompiler.sql(v);
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
        }
        throw new AssertionError("never refused");
    }

    // ── a measure in the unit it declares (#2507) ────────────────────────────────────────────────────

    /** AcmeOrder with amount in kg and score in °C. */
    private static EntityColumns weighed() {
        return new EntityColumns("AcmeOrder", Set.of("desk"), TYPES, Map.of("status", List.of("A", "B")), Set.of(),
            "Europe/Paris", null, Map.of("amount", UnitRef.of("kg"), "score", UnitRef.of("°C")), null, null);
    }

    private static Conversion conversion(String from, String to) {
        return UnitCatalogue.conversion(((UnitRef.Known) UnitRef.of(from)).unit(), ((UnitRef.Known) UnitRef.of(to)).unit());
    }

    /**
     * The aggregate's result is converted, never its column: the expression computes in the column's unit, its numbers
     * too. A measure of one unit, a count, a formula over measures already converted are rendered as they were.
     */
    @Test
    void aMeasureIsComputedInTheUnitItDeclares() {
        String filter = " FILTER (WHERE (rtrim(\"status\") = 'A'::varchar AND \"status\" BETWEEN 'A'::varchar AND 'A0'::varchar))";
        Validated v = validated(weighed(), List.of(), List.of("segment"), null, measures(
            "tonnes", agg("sum", "amount", "t"),
            "kilos", agg("sum", "amount", "kg"),
            "warmth", agg("avg", "score", "°F"),
            "a_tonnes", new Measure.Filtered((Measure.Plain) agg("sum", "abs(amount)", "t"),
                List.of(ViewFilter.parse("status=A"))),
            "n", new Measure.CountRows(),
            "back", formula("tonnes * 1000", "kg")));
        String tonnes = UnitSql.fixed("sum(\"amount\")", conversion("kg", "t"));
        assertThat(MetricCompiler.sql(v))
            .contains(tonnes + " AS \"tonnes\"")
            .contains("sum(\"amount\") AS \"kilos\"")
            .contains(UnitSql.fixed("avg(\"score\")", conversion("°C", "°F")) + " AS \"warmth\"")
            .contains(UnitSql.fixed("CASE WHEN count(*)" + filter + " = 0 THEN 0 ELSE sum(abs(\"amount\"))" + filter
                + " END", conversion("kg", "t")) + " AS \"a_tonnes\"")
            .contains("count(*) AS \"n\"")
            .contains(tonnes + " * 1000 AS \"back\"");
        assertThat(UnitSql.fixed("avg(\"score\")", conversion("°C", "°F"))).as("the offset, exact")
            .isEqualTo("trim_scale(((avg(\"score\"))::numeric * 9 + 160) / 5)");
    }

    /**
     * What the Ask cites and a watch compares (#2211) says the conversion, with both units: a figure a unit moved — kg
     * to t, then t to lb — is never compared with the one before it.
     */
    @Test
    void aConvertedMeasureSaysSoInItsDefinition() {
        Validated v = validated(weighed(), List.of(), List.of("segment"), null, measures("tonnes",
            agg("sum", "amount", "t"), "kilos", agg("sum", "amount", "kg"), "pounds", agg("sum", "amount", "lb")));
        assertThat(MetricCompiler.measureDefinition(v, "tonnes")).isEqualTo("sum(amount) converted from kg to t, by segment");
        assertThat(MetricCompiler.measureDefinition(v, "pounds")).isEqualTo("sum(amount) converted from kg to lb, by segment");
        assertThat(MetricCompiler.measureDefinition(v, "kilos")).isEqualTo("sum(amount), by segment");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cited = (List<Map<String, Object>>) MetricCompiler.citation(v).get("measures");
        assertThat(cited).extracting(c -> c.get("expression")).containsExactly("sum(amount) converted from kg to t",
            "sum(amount)", "sum(amount) converted from kg to lb");
    }

    /** A periods window reads the measure in the unit it declares, as the measure does. */
    @Test
    void aPeriodsWindowReadsTheMeasureInTheUnitItDeclares() {
        LinkedHashMap<String, Periods.Entry> entries = new LinkedHashMap<>();
        entries.put("trimestre", new Periods.Entry("trimestre", "due", "quarter", Periods.Compare.TO_DATE, 1,
            List.of("tonnes"), new LinkedHashMap<>()));
        Validated v = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(), List.of("segment"), null, measures("tonnes", agg("sum", "amount", "t")), true, Across.NONE,
            OverTime.NONE, new Periods(entries)), weighed());
        String current = " FILTER (WHERE _day >= pb0._cs AND _day < pb0._ce)";
        assertThat(MetricCompiler.sql(v)).contains(UnitSql.fixed("CASE WHEN count(*)" + current
            + " = 0 THEN 0 ELSE sum(\"amount\")" + current + " END", conversion("kg", "t")) + " AS _c0");
    }

    /** An over_time series reads the measure as the grouped select renders it: converted. */
    @Test
    void anOverTimeSeriesReadsTheMeasureInTheUnitItDeclares() {
        LinkedHashMap<String, OverTime.Entry> series = new LinkedHashMap<>();
        series.put("demande", new OverTime.Entry("demande", "tonnes", new Grain("week", "due"), 12));
        Validated v = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(), List.of("segment"), null, measures("tonnes", agg("sum", "amount", "t")), true, Across.NONE,
            new OverTime(series)), weighed());
        assertThat(MetricCompiler.sql(v)).contains(UnitSql.fixed("sum(\"amount\")", conversion("kg", "t")) + " AS _v");
    }
}
