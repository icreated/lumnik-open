package io.lumnik.hub.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.MetricStore.ListedMetric;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** The metric's entry on the card: measures named after themselves, no filter anywhere, no {@code _disputed}. */
class MetricSchemaBuilderTest {

    private static final String CITATION = """
        {"title":"Open orders","description":"Orders still being processed",
         "grain":{"unit":"month","column":"ordered_at","zone":"Europe/Paris"},"grouped":true,"measures":[
          {"column":"revenue","unit":"EUR","expression":"sum(amount)",
           "definition":"sum(amount) where status~cours, by region, by month of ordered_at, Europe/Paris"},
          {"column":"orders","unit":null,"expression":"count(rows)",
           "definition":"count(rows) where status~cours, by region"}]}""";

    private static final EntityManifest ENTITY = new EntityManifest("Entity", "Order", null, List.of("no"),
        List.of(), List.of("sales"), null,
        Map.of("region", new EntityManifest.ColumnMeta("Region", "Sales region", null, List.of(), null, null, null, null, null)),
        null, List.of(), null, List.of());

    private static Map<String, String> types() {
        Map<String, String> t = new LinkedHashMap<>();
        t.put("region", "text");
        t.put("month", "date");
        t.put("revenue", "numeric");
        t.put("orders", "bigint");
        t.put("_disputed", "bigint");
        return t;
    }

    private static SchemaCard.Table entry() {
        return MetricSchemaBuilder.entry("open_orders", "Open orders", types(), CITATION, ENTITY);
    }

    @Test
    void entryNamesMeasuresAfterThemselves() {
        SchemaCard.Table t = entry();
        assertThat(t.name()).isEqualTo("connector.metric_open_orders");
        assertThat(t.label()).isEqualTo("Open orders");
        assertThat(t.description()).isEqualTo(
            "Orders still being processed — declared metric, already aggregated, one row per region, month");
        assertThat(t.columns()).extracting(SchemaCard.Column::name).containsExactly("region", "month", "revenue", "orders");
        assertThat(t.columns()).extracting(SchemaCard.Column::pgType).containsExactly("text", "date", "numeric", "bigint");
        assertThat(t.columns().get(0).description()).isEqualTo("Sales region");
        assertThat(t.columns().get(1).description()).isEqualTo("month of ordered_at (Europe/Paris)");
        assertThat(t.columns().stream().filter(MetricSchemaBuilder::isPeriod)).as("#2882: its period, told by the card").containsExactly(t.columns().get(1));
        assertThat(t.columns().get(2).description()).isEqualTo("sum(amount) (EUR)");
        assertThat(t.columns().get(2).unit()).as("#2509: the guard reads it").isEqualTo("EUR");
        assertThat(t.columns().get(3).description()).isEqualTo("count(rows)");
        assertThat(t.oneRow()).as("grouped").isFalse();
        assertThat(t.key()).as("#2882: one row per group").containsExactly("region", "month");
        assertThat(t.measures()).as("what an answer cites it for").containsExactly("revenue", "orders");
    }

    private static final String ABC = "pareto(consumption_value, bounds [80, 95], labels [A, B, C]) within warehouse,"
        + " prior mass, null and \u2264 0 unclassified";

    private static String abcColumns() {
        return "{\"column\":\"abc_class\",\"unit\":null,\"role\":\"label\","
            + "\"meaning\":\"this group's class; null when unclassified\"},"
            + "{\"column\":\"abc_class_before\",\"unit\":\"%\",\"role\":\"before\","
            + "\"meaning\":\"share of consumption_value held by the groups before this one: what sets its class\"},"
            + "{\"column\":\"abc_class_count\",\"unit\":null,\"role\":\"class_count\","
            + "\"meaning\":\"groups in this class\"},"
            + "{\"column\":\"abc_class_count_share\",\"unit\":\"%\",\"role\":\"class_count_share\","
            + "\"meaning\":\"share of the classified groups in this class\"},"
            + "{\"column\":\"abc_class_share\",\"unit\":\"%\",\"role\":\"class_share\","
            + "\"meaning\":\"share of consumption_value this class carries\"},"
            + "{\"column\":\"abc_class_population\",\"unit\":null,\"role\":\"classified\","
            + "\"meaning\":\"groups classified\"},"
            + "{\"column\":\"abc_class_unclassified\",\"unit\":null,\"role\":\"unclassified\","
            + "\"meaning\":\"groups left unclassified (consumption_value null or \u2264 0)\"}";
    }

    private static String acrossCitation(String within) {
        return "{\"title\":\"Stock\",\"description\":\"Stock value\",\"grouped\":true,\"measures\":["
            + "{\"column\":\"consumption_value\",\"unit\":\"EUR\",\"expression\":\"sum(q)\",\"definition\":\"sum(q)\"}],"
            + "\"across\":["
            + "{\"entry\":\"weight\",\"definition\":\"share(consumption_value) over every group\",\"columns\":["
            + "{\"column\":\"weight\",\"unit\":\"%\",\"role\":\"share\",\"meaning\":\"this group's share of the total\"},"
            + "{\"column\":\"weight_total\",\"unit\":\"EUR\",\"role\":\"total\","
            + "\"meaning\":\"the total of consumption_value the share is taken of\"}]},"
            + "{\"entry\":\"position\",\"definition\":\"rank(consumption_value)\",\"columns\":["
            + "{\"column\":\"position\",\"unit\":null,\"role\":\"rank\",\"meaning\":\"this group's rank\"},"
            + "{\"column\":\"position_population\",\"unit\":null,\"role\":\"ranked\",\"meaning\":\"groups ranked\"}]},"
            + "{\"entry\":\"abc_class\",\"definition\":\"" + ABC + "\",\"within\":" + within
            + ",\"labels\":[\"A\",\"B\",\"C\"],\"columns\":[" + abcColumns() + "]}]}";
    }

    private static Map<String, String> acrossTypes() {
        Map<String, String> t = new LinkedHashMap<>();
        t.put("warehouse", "text");
        t.put("article", "text");
        t.put("consumption_value", "numeric");
        t.put("weight", "numeric");
        t.put("weight_total", "numeric");
        t.put("position", "bigint");
        t.put("position_population", "bigint");
        t.put("abc_class", "text");
        t.put("abc_class_before", "numeric");
        t.put("abc_class_count", "bigint");
        t.put("abc_class_count_share", "numeric");
        t.put("abc_class_share", "numeric");
        t.put("abc_class_population", "bigint");
        t.put("abc_class_unclassified", "bigint");
        t.put("_disputed", "bigint");
        return t;
    }

    private static SchemaCard.Table across(String within) {
        return MetricSchemaBuilder.entry("stock", "Stock", acrossTypes(), acrossCitation(within), null);
    }

    private static SchemaCard.Column column(SchemaCard.Table t, String name) {
        return t.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }

    private static final List<String> ACROSS_NAMES = List.of("weight", "weight_total", "position",
        "position_population", "abc_class", "abc_class_before", "abc_class_count", "abc_class_count_share",
        "abc_class_share", "abc_class_population", "abc_class_unclassified");

    @Test
    void everyAcrossColumnIsOnTheCardApartFromTheMeasures() {
        SchemaCard.Table t = across("[\"warehouse\"]");
        List<String> all = new ArrayList<>(List.of("warehouse", "article", "consumption_value"));
        all.addAll(ACROSS_NAMES);

        assertThat(t.columns()).extracting(SchemaCard.Column::name).containsExactlyElementsOf(all);
        assertThat(t.measures()).as("#2187: the declared measures only").containsExactly("consumption_value");
        assertThat(t.across()).containsExactlyElementsOf(ACROSS_NAMES);
        assertThat(t.description()).endsWith("one row per warehouse, article");
        assertThat(column(t, "abc_class_count").pgType()).isEqualTo("bigint");
    }

    @Test
    void theLabelColumnCarriesItsLabelsAndTheReading() {
        SchemaCard.Table t = across("[\"warehouse\"]");

        assertThat(column(t, "abc_class").allowedValues()).containsExactly("A", "B", "C");
        assertThat(column(t, "abc_class").description()).isEqualTo("pareto(consumption_value, bounds [80, 95], "
            + "labels [A, B, C]) within warehouse, prior mass, null and \u2264 0 unclassified: this group's class; "
            + "null when unclassified. The class sizes and value shares are columns of every row: read them with "
            + "SELECT DISTINCT \"warehouse\", \"abc_class\", \"abc_class_count\", \"abc_class_count_share\", "
            + "\"abc_class_share\", never with count(*).");
        assertThat(column(t, "abc_class_share").description())
            .isEqualTo("share of consumption_value this class carries (%)");
        assertThat(column(t, "weight_total").description())
            .isEqualTo("the total of consumption_value the share is taken of (EUR)");
        assertThat(column(t, "weight").description())
            .isEqualTo("share(consumption_value) over every group: this group's share of the total (%)");
        assertThat(column(t, "position_population").description()).isEqualTo("groups ranked");
        assertThat(column(t, "weight").allowedValues()).isEmpty();
    }

    /**
     * #2392: a quantile over an average has no value share. Its reading names the class sizes only, and says no column
     * holds a class's share of the value, so the 7B never reads the count share as one.
     */
    @Test
    void aCutWithoutAValueShareSaysSoInItsReading() {
        String citation = "{\"title\":\"Prix\",\"grouped\":true,\"measures\":["
            + "{\"column\":\"avg_order\",\"unit\":\"EUR\",\"expression\":\"avg(amount)\",\"definition\":\"avg(amount)\"}],"
            + "\"across\":[{\"entry\":\"price_band\",\"definition\":\"quantile(avg_order, bounds [50], labels [HIGH, LOW])"
            + " over every group, prior headcount, null unclassified\",\"labels\":[\"HIGH\",\"LOW\"],\"columns\":["
            + "{\"column\":\"price_band\",\"unit\":null,\"role\":\"label\","
            + "\"meaning\":\"this group's class; null when unclassified\"},"
            + "{\"column\":\"price_band_before\",\"unit\":\"%\",\"role\":\"before\","
            + "\"meaning\":\"share of the classified groups before this one: what sets its class\"},"
            + "{\"column\":\"price_band_count\",\"unit\":null,\"role\":\"class_count\",\"meaning\":\"groups in this class\"},"
            + "{\"column\":\"price_band_count_share\",\"unit\":\"%\",\"role\":\"class_count_share\","
            + "\"meaning\":\"share of the classified groups in this class\"},"
            + "{\"column\":\"price_band_population\",\"unit\":null,\"role\":\"classified\",\"meaning\":\"groups classified\"},"
            + "{\"column\":\"price_band_unclassified\",\"unit\":null,\"role\":\"unclassified\","
            + "\"meaning\":\"groups left unclassified (avg_order null)\"}]}]}";
        SchemaCard.Table t = MetricSchemaBuilder.entry("price", "Prix", Map.of("code", "text", "avg_order", "numeric",
            "price_band", "text"), citation, null);

        assertThat(column(t, "price_band").description()).endsWith("this group's class; null when unclassified. "
            + "The class sizes are columns of every row: read them with SELECT DISTINCT \"price_band\", "
            + "\"price_band_count\", \"price_band_count_share\", never with count(*). No column holds a class's share "
            + "of the value: avg_order does not add up, so a class carries no share of it.");
        assertThat(t.distributions()).containsExactly(new SchemaCard.Distribution("price_band", List.of(),
            List.of("price_band", "price_band_count", "price_band_count_share")));
    }

    @Test
    void theReadingNamesThePartitionFirst() {
        assertThat(across("[\"warehouse\"]").distributions()).containsExactly(new SchemaCard.Distribution("abc_class",
            List.of("warehouse"), List.of("abc_class", "abc_class_count", "abc_class_count_share", "abc_class_share")));

        SchemaCard.Table whole = across("[]");
        assertThat(whole.distributions().getFirst().within()).isEmpty();
        assertThat(column(whole, "abc_class").description()).contains("with SELECT DISTINCT \"abc_class\", ");
    }

    @Test
    void aLabelColumnWithoutItsMeaningStillReads() {
        String citation = "{\"title\":\"T\",\"measures\":[{\"column\":\"v\",\"unit\":null,\"expression\":\"sum(q)\","
            + "\"definition\":\"sum(q)\"}],\"across\":[{\"entry\":\"cls\",\"definition\":\"pareto(v)\",\"within\":[],"
            + "\"labels\":[\"A\",\"B\"],\"columns\":[{\"column\":\"cls_count\",\"unit\":null,\"role\":\"class_count\"},"
            + "{\"column\":\"cls\",\"unit\":null,\"role\":\"label\"},"
            + "{\"column\":\"cls_share\",\"unit\":\"%\",\"role\":\"class_share\"}]}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("v", "numeric");
        types.put("cls_count", "bigint");
        types.put("cls", "text");
        types.put("cls_share", "numeric");
        types.put("_disputed", "bigint");

        SchemaCard.Table t = MetricSchemaBuilder.entry("m", "M", types, citation, null);

        assertThat(column(t, "cls").allowedValues()).containsExactly("A", "B");
        assertThat(column(t, "cls").description()).startsWith("The class sizes and value shares are columns")
            .contains("SELECT DISTINCT \"cls_count\", \"cls\", \"cls_share\"");
        assertThat(column(t, "cls_count").description()).isEqualTo("pareto(v)");
        assertThat(t.distributions()).hasSize(1);
    }

    @Test
    void anEntryFromA1aCitationListsItsColumnsWithoutADistribution() {
        String citation = CITATION.substring(0, CITATION.lastIndexOf("}")) + ",\"across\":[{\"entry\":\"weight\","
            + "\"definition\":\"share(revenue) within region\",\"columns\":[{\"column\":\"weight\",\"unit\":\"%\"},"
            + "{\"column\":\"weight_total\",\"unit\":\"EUR\"}]}]}";
        Map<String, String> types = types();
        types.remove("_disputed");
        types.put("weight", "numeric");
        types.put("weight_total", "numeric");
        types.put("_disputed", "bigint");

        SchemaCard.Table t = MetricSchemaBuilder.entry("open_orders", "Open orders", types, citation, ENTITY);

        assertThat(t.columns()).extracting(SchemaCard.Column::name)
            .containsExactly("region", "month", "revenue", "orders", "weight", "weight_total");
        assertThat(t.measures()).containsExactly("revenue", "orders");
        assertThat(t.across()).containsExactly("weight", "weight_total");
        assertThat(column(t, "weight").description()).isEqualTo("share(revenue) within region (%)");
        assertThat(column(t, "weight_total").description()).isNull();
        assertThat(column(t, "weight").allowedValues()).isEmpty();
        assertThat(t.distributions()).isEmpty();
        assertThat(t.description()).endsWith("one row per region, month");
    }

    @Test
    void descriptionNeverHoldsTheFilter() {
        SchemaCard.Table t = entry();
        Stream<String> texts = Stream.concat(Stream.of(t.name(), t.label(), t.description()),
            t.columns().stream().flatMap(c -> Stream.of(c.name(), c.label(), c.description())));
        assertThat(texts.filter(s -> s != null)).noneMatch(s -> s.contains("cours") || s.contains("where"));
    }

    @Test
    void disputedIsNotOnTheCard() {
        assertThat(entry().columns()).extracting(SchemaCard.Column::name).doesNotContain("_disputed");
    }

    private static SchemaCard.Table oneMeasure(String citation) {
        Map<String, String> t = new LinkedHashMap<>();
        t.put("n", "bigint");
        t.put("_disputed", "bigint");
        return MetricSchemaBuilder.entry("n", "N", t, citation, null);
    }

    /** A metric with no groups is one row, as its citation says: its card entry says so, for ReaggregationGuard. */
    @Test
    void aMetricWithoutGroupsIsOneRowWithNoPer() {
        SchemaCard.Table table = oneMeasure("{\"title\":\"N\",\"grouped\":false,\"measures\":[{\"column\":\"n\","
            + "\"unit\":null,\"expression\":\"count(rows)\",\"definition\":\"count(rows) where s~x\"}]}");
        assertThat(table.description()).isEqualTo(" — declared metric, already aggregated, one row".strip());
        assertThat(table.oneRow()).isTrue();
        assertThat(table.columns().getFirst().description()).isEqualTo("count(rows)");
    }

    /**
     * A citation written before it carried {@code grouped} and each measure's expression: whether it is one row is
     * unknown, so the card does not say it; the measure is described by its whole definition.
     */
    @Test
    void anOlderCitationSaysNothingOfOneRow() {
        SchemaCard.Table table = oneMeasure(
            "{\"title\":\"N\",\"measures\":[{\"column\":\"n\",\"unit\":null,\"definition\":\"count(rows)\"}]}");
        assertThat(table.oneRow()).isFalse();
        assertThat(table.key()).as("#2882: nor of what names one").isEmpty();
        assertThat(table.columns().getFirst().description()).isEqualTo("count(rows)");
    }

    // resolve: which metrics, asked of which tenant and scope

    private static ListedMetric listed(String name, String status) {
        return listed(name, status, CITATION);
    }

    private static ListedMetric listed(String name, String status, String citation) {
        return new ListedMetric(new StoredMetric(name, "order", "sales", null, status,
            "valid".equals(status) ? null : "entity gone", 3, "kind: Metric", false), "Title " + name, citation);
    }

    private static class Stub extends MetricSchemaBuilder {
        long askedTenant;
        int askedEntities;
        Set<String> askedScopes;
        final List<List<String>> typesAsked = new ArrayList<>();
        Set<String> withoutView = Set.of();
        final List<ListedMetric> rows;

        Stub(List<ListedMetric> rows) {
            this.rows = rows;
            this.store = new MetricStore() {
                @Override public List<ListedMetric> list(long tenant, Optional<Set<String>> scopes) {
                    askedTenant = tenant;
                    askedScopes = scopes.orElseThrow();
                    return Stub.this.rows;
                }
                @Override public Optional<String> definition(long tenant, String name, int version) {
                    throw new AssertionError("the card reads no definition per metric: the list carries the citation");
                }
            };
        }

        @Override Map<String, Map<String, String>> viewTypes(List<String> metrics) {
            typesAsked.add(metrics);
            Map<String, Map<String, String>> out = new HashMap<>();
            for (String m : metrics) if (!withoutView.contains(m)) out.put(m, types());
            return out;
        }

        @Override EntityManifest entityOf(long tenant, String entity) { return ENTITY; }
    }

    @Test
    void invalidMetricIsAbsent() {
        Stub s = new Stub(List.of(listed("ok", "valid"), listed("broken", "invalid")));
        assertThat(s.resolve(7, "sales")).extracting(SchemaCard.Table::name).containsExactly("connector.metric_ok");
    }

    /** No N+1: the citations come with the list, and the views' column types in one catalogue read for them all. */
    @Test
    void theCatalogueIsReadOnceForEveryMetric() {
        Stub s = new Stub(List.of(listed("a", "valid"), listed("b", "valid"), listed("off", "invalid")));
        assertThat(s.resolve(7, "sales")).hasSize(2);
        assertThat(s.typesAsked).containsExactly(List.of("a", "b"));
    }

    /** One metric whose citation cannot be read never costs the card the others: it is left off. */
    @Test
    void aMetricWhoseCitationCannotBeReadIsLeftOff() {
        Stub s = new Stub(List.of(listed("ok", "valid"), listed("garbled", "valid", "{}"), listed("also_ok", "valid")));
        assertThat(s.resolve(7, "sales")).extracting(SchemaCard.Table::name)
            .containsExactly("connector.metric_ok", "connector.metric_also_ok");
    }

    /** One metric whose own read throws (its entity's here) never costs the card the others: it is left off. */
    @Test
    void aMetricWhoseReadThrowsIsLeftOff() {
        Stub s = new Stub(List.of(listed("ok", "valid"), listed("bad", "valid"), listed("also_ok", "valid"))) {
            @Override EntityManifest entityOf(long tenant, String entity) {
                if (askedEntities++ == 1) throw new IllegalStateException("EntityRegistry.find failed (SQLSTATE 57014)");
                return ENTITY;
            }
        };
        assertThat(s.resolve(7, "sales")).extracting(SchemaCard.Table::name)
            .containsExactly("connector.metric_ok", "connector.metric_also_ok");
    }

    /** A metric whose current definition is missing (re-applied or deleted since the list) is not described. */
    @Test
    void aMetricWithoutItsDefinitionIsAbsent() {
        assertThat(new Stub(List.of(listed("ok", "valid", null))).resolve(7, "sales")).isEmpty();
    }

    @Test
    void theStoreIsAskedForThisTenantAndScopeOnly() {
        Stub s = new Stub(List.of(listed("ok", "valid")));
        s.resolve(7, "sales");
        assertThat(s.askedTenant).isEqualTo(7);
        assertThat(s.askedScopes).containsExactly("sales");
    }

    @Test
    void anotherTenantsMetricIsAbsent() {
        // the store reads owner-filtered: a tenant that owns nothing gets nothing, and so does its card
        assertThat(new Stub(List.of()).resolve(8, "sales")).isEmpty();
    }

    @Test
    void aBlankOrPaddedScopeHasNoTables() {
        Stub s = new Stub(List.of(listed("ok", "valid")));
        assertThat(s.resolve(7, "")).isEmpty();
        assertThat(s.resolve(7, "  ")).isEmpty();
        assertThat(s.resolve(7, " sales ")).isEmpty();
        assertThat(s.resolve(7, null)).isEmpty();
    }

    @Test
    void aMetricWhoseViewIsGoneIsAbsent() {
        Stub s = new Stub(List.of(listed("ok", "valid"), listed("gone", "valid")));
        s.withoutView = Set.of("gone");
        assertThat(s.resolve(7, "sales")).extracting(SchemaCard.Table::name).containsExactly("connector.metric_ok");
    }

    // ── spec.over_time (#2248) ───────────────────────────────────────────────────────────────────

    private static final String RULE = "series of quantite by week of ordered_on (Europe/Paris): the 12 complete "
        + "weeks before the sources' coverage, from the group's first week, a week with no row counting 0";

    private static final String OVER_TIME = """
        {"title":"Weekly demand","grouped":true,
         "measures":[{"column":"quantite","unit":"u","expression":"sum(quantite)","definition":"sum(quantite)"}],
         "overTime":[{"entry":"demande","of":"quantite",
           "period":{"unit":"week","column":"ordered_on","zone":"Europe/Paris"},"horizon":12,
           "definition":"%s",
           "columns":[
             {"column":"demande_mean","unit":"u","role":"statistic","meaning":"the mean per period over the series of quantite"},
             {"column":"demande_stddev","unit":"u","role":"statistic","meaning":"the population standard deviation per period over the series of quantite"},
             {"column":"demande_period_start","unit":null,"role":"proof","meaning":"the first day of this group's first period in the series"},
             {"column":"demande_period_end","unit":null,"role":"proof","meaning":"the first day of the last complete period the sources' coverage attests"},
             {"column":"demande_period_count","unit":null,"role":"proof","meaning":"the periods in this group's series"},
             {"column":"demande_coverage_as_of","unit":null,"role":"proof","meaning":"the end of the sources' coverage the series was cut at"}]}]}"""
        .formatted(RULE);

    private static SchemaCard.Table overTime() {
        Map<String, String> t = new LinkedHashMap<>();
        t.put("article", "text");
        t.put("quantite", "numeric");
        t.put("demande_mean", "numeric");
        t.put("demande_stddev", "numeric");
        t.put("demande_period_start", "date");
        t.put("demande_period_end", "date");
        t.put("demande_period_count", "integer");
        t.put("demande_coverage_as_of", "timestamp with time zone");
        t.put("_disputed", "bigint");
        return MetricSchemaBuilder.entry("weekly_demand", "Weekly demand", t, OVER_TIME, null);
    }

    @Test
    void overTimeColumnsAreNotDimensions() {
        SchemaCard.Table t = overTime();
        assertThat(t.description()).endsWith("one row per article");
        assertThat(t.measures()).containsExactly("quantite");
        assertThat(t.across()).as("read as they are, never keys").containsExactly("demande_mean", "demande_stddev",
            "demande_period_start", "demande_period_end", "demande_period_count", "demande_coverage_as_of");
        assertThat(t.columns()).extracting(SchemaCard.Column::name).containsExactly("article", "quantite",
            "demande_mean", "demande_stddev", "demande_period_start", "demande_period_end", "demande_period_count",
            "demande_coverage_as_of");
        assertThat(t.columns()).extracting(SchemaCard.Column::pgType).contains("timestamp with time zone");
    }

    @Test
    void theCardStatesTheWindowRule() {
        SchemaCard.Table t = overTime();
        assertThat(column(t, "demande_mean").description())
            .isEqualTo(RULE + ": the mean per period over the series of quantite (u)");
        assertThat(column(t, "demande_stddev").description())
            .isEqualTo("the population standard deviation per period over the series of quantite (u)");
        assertThat(column(t, "demande_coverage_as_of").description())
            .isEqualTo("the end of the sources' coverage the series was cut at");
        assertThat(t.columns()).extracting(SchemaCard.Column::description).noneMatch(d -> d != null && d.matches(".*\\d{4}-.*"));
    }

    /** #2249: the xyz class is a class label of the card: text, its labels allowed, read as it is. */
    @Test
    void theXyzClassIsAClassLabelOfTheCard() {
        String citation = "{\"title\":\"Regularity\",\"grouped\":true,\"measures\":[{\"column\":\"quantite\","
            + "\"unit\":\"u\",\"expression\":\"sum(quantite)\",\"definition\":\"sum(quantite), by article\"}],"
            + "\"overTime\":[{\"entry\":\"xyz\",\"of\":\"quantite\",\"period\":{\"unit\":\"week\","
            + "\"column\":\"ordered_on\",\"zone\":\"UTC\"},\"horizon\":12,\"definition\":\"series of quantite; "
            + "class X when its cv\",\"labels\":[\"X\",\"Y\",\"Z\"],\"columns\":["
            + "{\"column\":\"xyz\",\"unit\":null,\"role\":\"class\",\"meaning\":\"the regularity\"},"
            + "{\"column\":\"xyz_cv\",\"unit\":null,\"role\":\"statistic\",\"meaning\":\"the cv\"}]}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("article", "text");
        types.put("quantite", "numeric");
        types.put("xyz", "text");
        types.put("xyz_cv", "numeric");
        types.put("_disputed", "bigint");
        SchemaCard.Table t = MetricSchemaBuilder.entry("demand_xyz", "Regularity", types, citation, null);
        assertThat(t.across()).contains("xyz", "xyz_cv");
        assertThat(column(t, "xyz").pgType()).isEqualTo("text");
        assertThat(column(t, "xyz").allowedValues()).containsExactly("X", "Y", "Z");
        assertThat(column(t, "xyz_cv").allowedValues()).isEmpty();
        assertThat(t.description()).endsWith("one row per article");
        DomainGuard.Violation label = new DomainGuard().check("SELECT article FROM " + t.name() + " WHERE xyz = 'W'",
            new SchemaCard("desk", List.of(t))).orElseThrow();
        assertThat(label.message()).as("refused as a class label, never as an entity value")
            .isEqualTo(AskSentences.outOfDomainLabel(null, "xyz", "W", List.of("X", "Y", "Z")));
    }

    // ── spec.periods (#2304) ─────────────────────────────────────────────────────────────────────

    private static final String TO_DATE = "over date_piece, the quarter to date against the previous quarter to the "
        + "same day (Europe/Paris)";
    private static final String FORMULA = "formula(round(((trimestre_ca_current - trimestre_ca_previous) / "
        + "trimestre_ca_previous) * 100, 1)), by famille; " + TO_DATE + " (%)";

    /** A family's sales, the quarter to date against the previous one, with its growth: the card of the compiled citation. */
    private static SchemaCard.Table periods() throws Exception {
        String yaml = """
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
                ca: { sum: "greatest(montant_ht, 0)", unit: EUR }
              periods:
                trimestre:
                  on: date_piece
                  period: quarter
                  compare: to_date
                  measures: [ca]
                  formulas:
                    croissance_ca: { formula: "round((ca_current - ca_previous) / ca_previous * 100, 1)", unit: "%" }
            """;
        Validated v = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml),
            new EntityColumns("ligne", Set.of("ventes"), Map.of("famille", "text", "montant_ht", "numeric",
                "date_piece", "date"), Map.of(), Set.of(), "Europe/Paris"));
        Map<String, String> t = new LinkedHashMap<>();
        t.put("famille", "text");
        t.put("ca", "numeric");
        for (String side : List.of("ca_current", "ca_previous", "croissance_ca")) t.put("trimestre_" + side, "numeric");
        for (String bound : List.of("current_start", "current_end", "previous_start", "previous_end"))
            t.put("trimestre_" + bound, "date");
        t.put("trimestre_days", "integer");
        t.put("trimestre_coverage_as_of", "timestamp with time zone");
        t.put("_disputed", "bigint");
        return MetricSchemaBuilder.entry("croissance", "Croissance par famille", t,
            new ObjectMapper().writeValueAsString(MetricCompiler.citation(v)), null);
    }

    /** #2304: a periods column is the group's own figure, read as it is: never a dimension, never a key. */
    @Test
    void periodsColumnsAreNotDimensions() throws Exception {
        SchemaCard.Table t = periods();
        assertThat(t.description()).endsWith("one row per famille");
        assertThat(t.measures()).containsExactly("ca");
        assertThat(t.across()).as("read as they are, never keys").containsExactly("trimestre_ca_current",
            "trimestre_ca_previous", "trimestre_croissance_ca", "trimestre_current_start", "trimestre_current_end",
            "trimestre_previous_start", "trimestre_previous_end", "trimestre_days", "trimestre_coverage_as_of");
        assertThat(AskToSqlAgent.keys(t)).containsExactly("famille");
        assertThat(t.columns()).extracting(SchemaCard.Column::name).startsWith("famille", "ca", "trimestre_ca_current")
            .endsWith("trimestre_coverage_as_of").doesNotContain("_disputed");
        assertThat(t.composed()).as("an entry's formula is never added").containsExactly(
            new SchemaCard.Composed("trimestre_croissance_ca", FORMULA, List.of("croissance"), null));
    }

    /**
     * #2304: the entry's rule, once, on its first column, then what each holds, a unit last; a formula by its own
     * definition, never added. The rule, never a bound: the bounds are each row's.
     */
    @Test
    void theCardStatesThePeriodRule() throws Exception {
        SchemaCard.Table t = periods();
        assertThat(column(t, "trimestre_ca_current").description())
            .isEqualTo(TO_DATE + ": ca over the current window (EUR)");
        assertThat(column(t, "trimestre_ca_previous").description()).isEqualTo("ca over the previous window (EUR)");
        assertThat(column(t, "trimestre_ca_previous").unit()).isEqualTo("EUR");
        // per group, as its refusal says (JoinedSumGuard.Refusal.Period): a metric's row is a group, never a row
        assertThat(column(t, "trimestre_croissance_ca").description()).isEqualTo(FORMULA
            + " — computed for each group from its two windows; never added or averaged over groups");
        assertThat(column(t, "trimestre_current_end").description())
            .isEqualTo("the day the current window ends on, exclusive");
        assertThat(column(t, "trimestre_coverage_as_of").pgType()).isEqualTo("timestamp with time zone");
        assertThat(t.columns()).extracting(SchemaCard.Column::description)
            .noneMatch(d -> d != null && d.matches(".*\\d{4}-.*"));
    }

    /**
     * #2330: a measure's words are its expression, its unit, then one clause per duration it reads, in declared order,
     * each its rule as the citation states it; a measure that reads none keeps its words.
     */
    @Test
    void measureWordsCarryDurations() throws Exception {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: retards
            spec:
              scope: achats
              title: Retards par fournisseur
              source: { entity: ligne }
              materialize: true
              by: [fournisseur]
              durations:
                delai_promis: { from: commande_le, to: promis_le, open: empty }
                retard: { from: promis_le, to: recu_le, open: coverage }
              measures:
                lignes: { count: rows }
                en_retard: { count: rows, where: [retard>7] }
                retard_moyen: { avg: retard, where: [delai_promis>=1], unit: days }
            """;
        Validated v = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml),
            new EntityColumns("ligne", Set.of("achats"), Map.of("fournisseur", "text", "commande_le", "date",
                "promis_le", "date", "recu_le", "date"), Map.of(), Set.of(), "Europe/Paris"));
        Map<String, String> t = new LinkedHashMap<>();
        t.put("fournisseur", "text");
        t.put("lignes", "bigint");
        t.put("en_retard", "bigint");
        t.put("retard_moyen", "numeric");
        t.put("_disputed", "bigint");
        SchemaCard.Table entry = MetricSchemaBuilder.entry("retards", "Retards par fournisseur", t,
            new ObjectMapper().writeValueAsString(MetricCompiler.citation(v)), null);
        String retard = "retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' "
            + "coverage";
        assertThat(column(entry, "lignes").description()).isEqualTo("count(rows)");
        assertThat(column(entry, "en_retard").description()).isEqualTo("count(rows) filter (retard>7); " + retard);
        assertThat(column(entry, "retard_moyen").description()).isEqualTo("avg(retard) filter (delai_promis>=1) (days); "
            + "delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; " + retard);
        assertThat(entry.columns()).extracting(SchemaCard.Column::name).doesNotContain("retard", "delai_promis");
    }
}
