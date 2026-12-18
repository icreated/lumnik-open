package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.testsupport.ValidationWarnings;
import io.lumnik.hub.validator.ConnectorValidationService;
import io.lumnik.hub.validator.ValidationResult;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2150: the metric demo's three files, read as the hub reads them — the typed source validates, the entity sits on
 * the table that source lands, and the metric validates over that entity with the types the source gives it. The
 * page cannot show a manifest the hub refuses. {@code MetricAskClosedIT} applies the entity and the metric for real.
 */
@QuarkusTest
public class MetricDemoFilesTest {

    public static final String SOURCE = "docs/apps/demo/sources/31-orders-typed.yaml";
    public static final String ENTITY = "docs/apps/demo/entities/56-order.yaml";
    public static final String METRIC = "docs/apps/demo/metrics/10-open-orders.yaml";

    /** What the typed source lands: {@code parse-number} makes a decimal, {@code parse-date} without a time a date. */
    static final Map<String, String> LANDED = Map.of("order_no", "text", "code", "text", "status", "text",
        "amount", "numeric", "ordered_on", "date");

    @Inject ConnectorValidationService connectors;
    @Inject ObjectMapper mapper;

    @Test
    void theTypedSourceValidatesWithNoUnknownKey() {
        ValidationResult r = connectors.validate(mapper.valueToTree(new Yaml().load(read(SOURCE))));

        assertThat(r.errors()).isEmpty();
        assertThat(ValidationWarnings.unknownKeyPaths(r)).isEmpty();
    }

    @Test
    void theEntityReadsTheTableTheTypedSourceLands() {
        Map<String, Object> source = new Yaml().load(read(SOURCE));
        @SuppressWarnings("unchecked")
        String connector = (String) ((Map<String, Object>) source.get("metadata")).get("name");

        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));

        assertThat(e.sources()).singleElement().satisfies(s -> {
            assertThat(s.table()).isEqualTo("t_" + connector.replace('-', '_'));
            assertThat(s.map()).containsOnlyKeys(LANDED.keySet());
        });
        assertThat(e.scopes()).containsExactly("desk");
    }

    @Test
    void theMetricValidatesOverTheTypedEntity() {
        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.entity()).isEqualTo(e.name());
        assertThat(m.scope()).isEqualTo("desk");

        MetricValidator.Validated v = MetricValidator.validate(m,
            new EntityColumns(e.name(), Set.copyOf(e.scopes()), LANDED, Map.of(), Set.copyOf(e.match()), e.zone()));
        assertThat(v.unitByMeasure()).containsEntry("open_amount", "EUR");
        assertThat(m.measures()).containsOnlyKeys("open_amount", "open_orders");
    }

    /** #2299: the rate example of the page, a filtered count over its unfiltered one. */
    static final String RATE_METRIC = "docs/apps/demo/metrics/16-dispute-rate.yaml";

    @Test
    void theRateMetricValidatesOverTheTypedEntityAndThePageShowsIt() {
        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(RATE_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.entity()).isEqualTo(e.name());
        assertThat(m.measures().get("en_litige")).isInstanceOf(Measure.Filtered.class);
        MetricValidator.Validated v = MetricValidator.validate(m,
            new EntityColumns(e.name(), Set.copyOf(e.scopes()), LANDED, Map.of(), Set.copyOf(e.match()), e.zone()));
        assertThat(v.unitByMeasure()).containsEntry("taux_litige", "%").containsEntry("montant_en_litige", "EUR");
        assertThat(read("docs/apps/metrics.md")).contains("--8<-- \"" + RATE_METRIC + "\"")
            .contains("$ lm metric apply -f " + RATE_METRIC + "\n");
    }

    /** The disputed example of the page: the due orders over {@code OrderDue}, its two typed sources. */
    static final String DUE_METRIC = "docs/apps/demo/metrics/20-due-orders.yaml";
    static final String DUE_ENTITY = "docs/apps/demo/entities/55-order-due.yaml";
    static final List<String> DUE_SOURCES = List.of("docs/apps/demo/sources/70-due-erp.yaml",
        "docs/apps/demo/sources/72-due-partner-typed.yaml");

    /** What the typed sources land and the entity fuses: a timestamp and a date make a timestamp, a number a decimal. */
    static final Map<String, String> DUE_LANDED = Map.of("order_no", "text", "due", "timestamp with time zone",
        "amount", "numeric");

    @Test
    void theDueSourcesValidateAndTheEntityReadsTheTablesTheyLand() {
        EntityManifest e = new EntityManifestParser().parse(read(DUE_ENTITY));
        for (String source : DUE_SOURCES) {
            ValidationResult r = connectors.validate(mapper.valueToTree(new Yaml().load(read(source))));
            assertThat(r.errors()).as(source).isEmpty();
            assertThat(ValidationWarnings.unknownKeyPaths(r)).as(source).isEmpty();
        }
        assertThat(e.sources()).extracting(s -> s.table()).containsExactly(
            DUE_SOURCES.stream().map(MetricDemoFilesTest::landedTable).toArray(String[]::new));
        assertThat(e.scopes()).containsExactly("desk");
    }

    @Test
    void theDueMetricValidatesOverOrderDue() {
        EntityManifest e = new EntityManifestParser().parse(read(DUE_ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(DUE_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.name()).isEqualTo("due_orders");
        assertThat(m.entity()).isEqualTo(e.name()).isEqualTo("OrderDue");
        assertThat(m.scope()).isEqualTo("desk");

        MetricValidator.Validated v = MetricValidator.validate(m,
            new EntityColumns(e.name(), Set.copyOf(e.scopes()), DUE_LANDED, Map.of(), Set.copyOf(e.match()), e.zone()));
        assertThat(v.unitByMeasure()).containsEntry("due_amount", "EUR");
        assertThat(m.measures()).containsOnlyKeys("due_amount", "dated_orders");
    }

    /** The page shows the file itself, and the gesture types its path. */
    @Test
    void thePageIncludesTheDueMetricFile() {
        String page = read("docs/apps/metrics.md");

        assertThat(page).contains("--8<-- \"" + DUE_METRIC + "\"")
            .contains("$ lm metric apply -f " + DUE_METRIC + "\n")
            .doesNotContain("name: due_orders");
    }

    /** #2156: the heavy-metrics example, the typed orders per week, computed after each run instead of at read. */
    static final String WEEKLY_METRIC = "docs/apps/demo/metrics/30-orders-by-week.yaml";

    @Test
    void theWeeklyMetricIsMaterialisedAndValidatesOverTheTypedEntity() {
        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(WEEKLY_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.name()).isEqualTo("orders_by_week");
        assertThat(m.materialize()).isTrue();
        assertThat(m.entity()).isEqualTo(e.name());
        assertThat(m.scope()).isEqualTo("desk");
        assertThat(m.grain()).isEqualTo(new MetricManifest.Grain("week", "ordered_on"));

        MetricValidator.Validated v = MetricValidator.validate(m,
            new EntityColumns(e.name(), Set.copyOf(e.scopes()), LANDED, Map.of(), Set.copyOf(e.match()), e.zone()));
        assertThat(v.unitByMeasure()).containsEntry("weekly_amount", "EUR");
        assertThat(m.measures()).containsOnlyKeys("weekly_amount", "weekly_orders");

        assertThat(read("docs/apps/metrics.md")).contains("--8<-- \"" + WEEKLY_METRIC + "\"")
            .contains("$ lm metric apply -f " + WEEKLY_METRIC + "\n");
    }

    /** #2288: the metric an Entity joins, and the customer Entity that joins it, as the page shows them. */
    static final String JOINED_METRIC = "docs/apps/demo/metrics/15-open-by-customer.yaml";
    static final String JOINING_ENTITY = "docs/apps/demo/entities/15-customer-exposure.yaml";

    @Test
    void theJoinedMetricIsMaterialisedByCodeAndTheCustomerEntityJoinsItWhole() {
        EntityManifest orders = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(JOINED_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.materialize()).isTrue();
        assertThat(m.entity()).isEqualTo(orders.name());
        assertThat(m.grain()).isNull();
        MetricValidator.validate(m, new EntityColumns(orders.name(), Set.copyOf(orders.scopes()), LANDED, Map.of(),
            Set.copyOf(orders.match()), orders.zone()));

        EntityManifest customers = new EntityManifestParser().parse(read(JOINING_ENTITY));
        assertThat(customers.metricJoins()).singleElement().satisfies(j -> {
            assertThat(j.metric()).isEqualTo(m.name());
            assertThat(j.on().keySet()).containsExactlyElementsOf(m.by());
            assertThat(m.measures().keySet()).containsAll(j.map().keySet());
        });
        assertThat(customers.scopes()).containsExactly(m.scope());

        assertThat(read("docs/entities-metric-joins.md")).contains("--8<-- \"" + JOINED_METRIC + "\"")
            .contains("--8<-- \"" + JOINING_ENTITY + "\"");
    }

    /** #2300: the share still in progress, a formula over two metrics joined to the customer, as the page shows it. */
    static final String ORDERED_METRIC = "docs/apps/demo/metrics/17-ordered-by-customer.yaml";
    static final String OPEN_SHARE_ENTITY = "docs/apps/demo/entities/16-customer-open-share.yaml";
    static final String TYPED_ERP = "docs/apps/demo/sources/11-erp-typed.yaml";

    @Test
    void theOpenShareEntityDeclaresAFormula() {
        ValidationResult r = connectors.validate(mapper.valueToTree(new Yaml().load(read(TYPED_ERP))));
        assertThat(r.errors()).isEmpty();
        assertThat(ValidationWarnings.unknownKeyPaths(r)).isEmpty();

        EntityManifest orders = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        assertThat(parser.unknownKeys(read(ORDERED_METRIC))).isEmpty();
        MetricManifest ordered = parser.parse(read(ORDERED_METRIC));
        MetricManifest open = parser.parse(read(JOINED_METRIC));
        assertThat(ordered.materialize()).isTrue();
        assertThat(ordered.where()).isEmpty();
        assertThat(ordered.by()).containsExactly("code");
        MetricValidator.Validated v = MetricValidator.validate(ordered, new EntityColumns(orders.name(),
            Set.copyOf(orders.scopes()), LANDED, Map.of(), Set.copyOf(orders.match()), orders.zone()));
        assertThat(v.unitByMeasure()).containsEntry("ordered_amount", "EUR");

        EntityManifest share = new EntityManifestParser().parse(read(OPEN_SHARE_ENTITY));
        assertThat(share.sources()).singleElement()
            .satisfies(s -> assertThat(s.table()).isEqualTo(landedTable(TYPED_ERP)));
        assertThat(share.metricJoins()).extracting(EntityManifest.MetricJoin::metric)
            .containsExactly(open.name(), ordered.name());
        for (MetricManifest m : List.of(open, ordered)) {
            EntityManifest.MetricJoin j = share.metricJoins().stream().filter(x -> x.metric().equals(m.name()))
                .findFirst().orElseThrow();
            assertThat(j.on().keySet()).containsExactlyElementsOf(m.by());
            assertThat(m.measures().keySet()).containsAll(j.map().keySet());
            assertThat(share.scopes()).containsExactly(m.scope());
        }
        assertThat(share.formulas()).containsOnlyKeys("part_en_cours");
        EntityManifest.Formula f = share.formulas().get("part_en_cours");
        assertThat(share.withFormulaOperands(List.of("part_en_cours")))
            .containsExactly("part_en_cours", "open_amount", "ordered_amount");
        MetricUnits.checkStrict(f.expr(), f.unit(), Map.of("open_amount", "EUR", "ordered_amount", "EUR"), Set.of(),
            "formulas.part_en_cours", Vocabulary.CATALOGUE);
        assertThat(f.unit()).isEqualTo("%");

        assertThat(read("docs/entities-metric-joins.md")).contains("--8<-- \"" + ORDERED_METRIC + "\"")
            .contains("--8<-- \"" + OPEN_SHARE_ENTITY + "\"");
    }

    /** #2161: the across example, each product's share of the ordered value, its rank and its ABC class. */
    public static final String ABC_METRIC = "docs/apps/demo/metrics/40-products-abc.yaml";

    @Test
    void theProductsAbcDemoValidatesOverTheTypedOrders() {
        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(ABC_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.name()).isEqualTo("products_abc");
        assertThat(m.entity()).isEqualTo(e.name());
        assertThat(m.scope()).isEqualTo("desk");
        assertThat(m.by()).containsExactly("code");
        assertThat(m.across().entries()).containsOnlyKeys("weight", "position", "abc_class");

        MetricValidator.Validated v = MetricValidator.validate(m,
            new EntityColumns(e.name(), Set.copyOf(e.scopes()), LANDED, Map.of(), Set.copyOf(e.match()), e.zone()));
        assertThat(v.unitByMeasure()).containsEntry("order_value", "EUR");
        assertThat(v.across()).extracting(AcrossColumns.AcrossColumn::column)
            .contains("abc_class", "abc_class_count", "abc_class_count_share", "abc_class_share");
    }

    /** #2332: the sb example, each product's Syntetos–Boylan class over 20 complete weeks of orders. */
    public static final String SB_METRIC = "docs/apps/demo/metrics/73-orders-sb.yaml";

    @Test
    void theOrdersSbDemoValidatesOverTheTypedOrders() {
        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(SB_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.name()).isEqualTo("demand_sb");
        assertThat(m.entity()).isEqualTo(e.name());
        assertThat(m.overTime().entries().get("sb").preset())
            .isEqualTo(new SeriesPreset.SyntetosBoylan(SeriesPreset.SyntetosBoylan.BOUNDS));

        MetricValidator.Validated v = MetricValidator.validate(m,
            new EntityColumns(e.name(), Set.copyOf(e.scopes()), LANDED, Map.of(), Set.copyOf(e.match()), e.zone()));
        assertThat(v.overTime()).extracting(OverTimeColumns.OverTimeColumn::column)
            .startsWith("sb", "sb_adi", "sb_cv2", "sb_mean", "sb_stddev", "sb_negative_periods", "sb_active_periods");
    }

    /** #2333: the season example, XYZ over the weeks of July to September. */
    public static final String SEASON_METRIC = "docs/apps/demo/metrics/74-orders-season.yaml";

    @Test
    void theOrdersSeasonDemoValidatesOverTheTypedOrders() {
        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(SEASON_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.name()).isEqualTo("demand_season");
        assertThat(m.overTime().entries().get("xyz").season()).isEqualTo(new OverTime.Season(7, 9));
        assertThat(MetricValidator.validate(m, new EntityColumns(e.name(), Set.copyOf(e.scopes()), LANDED, Map.of(),
            Set.copyOf(e.match()), e.zone())).overTime()).isNotEmpty();
    }

    /** #2191: the quantile example, each product's quartile by ordered value, head first: Q4 the top one. */
    public static final String QUARTILE_METRIC = "docs/apps/demo/metrics/50-products-quartile.yaml";

    @Test
    void theProductsQuartileDemoValidatesOverTheTypedOrders() {
        EntityManifest e = new EntityManifestParser().parse(read(ENTITY));
        MetricManifestParser parser = new MetricManifestParser();
        String yaml = read(QUARTILE_METRIC);

        assertThat(parser.unknownKeys(yaml)).isEmpty();
        MetricManifest m = parser.parse(yaml);
        assertThat(m.name()).isEqualTo("products_quartile");
        assertThat(m.entity()).isEqualTo(e.name());
        assertThat(m.scope()).isEqualTo("desk");
        assertThat(m.across().entries()).containsOnlyKeys("value_quarter");
        assertThat(m.across().entries().get("value_quarter"))
            .isInstanceOfSatisfying(AcrossMeasure.Cut.class, c -> assertThat(c.axis()).isEqualTo(AcrossMeasure.Axis.HEADCOUNT));

        MetricValidator.Validated v = MetricValidator.validate(m,
            new EntityColumns(e.name(), Set.copyOf(e.scopes()), LANDED, Map.of(), Set.copyOf(e.match()), e.zone()));
        assertThat(v.across()).extracting(AcrossColumns.AcrossColumn::column)
            .contains("value_quarter", "value_quarter_count", "value_quarter_share");
        assertThat(read("docs/apps/metrics-across.md")).contains("--8<-- \"" + QUARTILE_METRIC + "\"");
    }

    /** The demo's orders, as the CSV holds them: twelve rows of order_no, code, status, amount, ordered_on. */
    public static List<String[]> demoOrders() {
        List<String> lines = read("docs/apps/demo/data/acme-orders.csv").lines().toList();
        assertThat(lines.get(0)).isEqualTo("order_no,code,status,amount,ordered_on");
        return lines.stream().skip(1).filter(l -> !l.isBlank()).map(l -> l.split(",", -1)).toList();
    }

    /** The table a connector lands: {@code t_} and its name, dashes as underscores. */
    private static String landedTable(String source) {
        Map<String, Object> root = new Yaml().load(read(source));
        @SuppressWarnings("unchecked")
        String connector = (String) ((Map<String, Object>) root.get("metadata")).get("name");
        return "t_" + connector.replace('-', '_');
    }

    public static String read(String relative) {
        try {
            return Files.readString(Path.of(System.getProperty("basedir", ".")).toAbsolutePath().getParent()
                .resolve(relative));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
