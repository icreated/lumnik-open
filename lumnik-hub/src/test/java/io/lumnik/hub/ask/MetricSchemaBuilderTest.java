package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.metric.MetricStore;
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
        Map.of("region", new EntityManifest.ColumnMeta("Region", "Sales region", null, List.of(), null, null)),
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
        assertThat(t.columns().get(2).description()).isEqualTo("sum(amount) (EUR)");
        assertThat(t.columns().get(3).description()).isEqualTo("count(rows)");
        assertThat(t.oneRow()).as("grouped").isFalse();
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
            + "{\"column\":\"cls\",\"unit\":null,\"role\":\"label\"}]}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("v", "numeric");
        types.put("cls_count", "bigint");
        types.put("cls", "text");
        types.put("_disputed", "bigint");

        SchemaCard.Table t = MetricSchemaBuilder.entry("m", "M", types, citation, null);

        assertThat(column(t, "cls").allowedValues()).containsExactly("A", "B");
        assertThat(column(t, "cls").description()).startsWith("The class sizes and value shares are columns")
            .contains("SELECT DISTINCT \"cls_count\", \"cls\"");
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
}
