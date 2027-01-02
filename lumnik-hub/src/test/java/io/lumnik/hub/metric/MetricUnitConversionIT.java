package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.EntitySchemaBuilder;
import io.lumnik.hub.ask.MetricSchemaBuilder;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.TenantReads;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * #2507: a measure is computed in the unit it declares. Its column holds another known unit of the same dimension: the
 * hub converts the aggregate's result — kg read in t, °C in °F through an average, a unit read per row and pinned by a
 * where. An Entity moving kg to t leaves every figure where it was. What the hub cannot convert waits, invalid.
 */
@QuarkusTest
class MetricUnitConversionIT {

    private static final String METRIC = "mu_weights";
    private static final String WAITS = "mu_waits";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntitySchemaBuilder entityCards;
    @Inject MetricSchemaBuilder metricCards;
    @Inject SchemaCardStore cards;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;

    private static String entity(String weightUnit, String sourceUnits) {
        return """
            kind: Entity
            name: MuItem
            match: [sku]
            scopes: [mu]
            columns:
              weight: { unit: %s }
              temp: { unit: °C }
              chlore: { unit: "{chlore_unite}" }
            sources:
              - table: t_mu_items
                map: { sku: sku, weight: weight, temp: temp, chlore: chlore, chlore_unite: chlore_unite }
            %s""".formatted(weightUnit, sourceUnits);
    }

    private static String metric(String name, String measures) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: mu
              title: Poids
              source: { entity: MuItem }
              measures:
            %s""".formatted(name, measures.indent(4));
    }

    @BeforeEach
    void entity() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, "t_mu_items", "v_muitem", "sku", "weight numeric",
            "temp double precision", "chlore numeric", "chlore_unite");
        execSql(adminDs, "INSERT INTO connector.t_mu_items VALUES (1, 'A', 1500, 20, 2, 'g/L'), (1, 'B', 500, 30, 3, 'mg/L')");
        apply("/api/entities/apply", entity("kg", "")).statusCode(200);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.units_manifest");
        execSql(adminDs, "DELETE FROM connector.schema_card WHERE scope = 'mu'");
        MetricBuilds.drop(adminDs, METRIC);
        MetricBuilds.drop(adminDs, WAITS);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_muitem");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_mu_items");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'muitem'");
    }

    @Test
    void aMeasureIsServedInTheUnitItDeclares() throws Exception {
        apply("/api/metrics/apply", metric(METRIC, """
            tonnes: { sum: weight, unit: t }
            kilos: { sum: weight, unit: kg }
            heavy: { sum: weight, unit: t, where: [sku=A] }
            warmth: { avg: temp, unit: °F }
            hottest: { max: temp, unit: °F }
            chlorine: { sum: chlore, unit: mg/L, where: [chlore_unite=g/L] }
            back: { formula: "tonnes * 1000", unit: kg }
            """)).statusCode(200).body("status", nullValue());
        Map<String, BigDecimal> figures = figures();
        assertThat(figures.get("tonnes")).isEqualByComparingTo("2");          // 1500 + 500 kg
        assertThat(figures.get("kilos")).isEqualByComparingTo("2000");
        assertThat(figures.get("heavy")).isEqualByComparingTo("1.5");
        assertThat(figures.get("warmth")).isEqualByComparingTo("77");         // 25 °C
        assertThat(figures.get("hottest")).isEqualByComparingTo("86");        // 30 °C
        assertThat(figures.get("chlorine")).isEqualByComparingTo("2000");     // 2 g/L
        assertThat(figures.get("back")).isEqualByComparingTo("2000");
    }

    /**
     * #2541: a measure in the tenant's own unit is served in it — 2000 kg is 80 sacks of 25 kg — and an Entity holding
     * its column in sacks is read in kg: the metric reads its owner's units, as the catalogue's.
     */
    @Test
    void aMeasureInTheTenantsOwnUnitIsServedInIt() throws Exception {
        sacks();
        apply("/api/metrics/apply", metric(METRIC, """
            sacks: { sum: weight, unit: sacs }
            kilos: { sum: weight, unit: kg }
            """)).statusCode(200).body("status", nullValue());
        assertThat(figures().get("sacks")).isEqualByComparingTo("80");
        apply("/api/entities/apply", entity("sac", "    units: { weight: kg }\n")).statusCode(200);
        assertThat(state(METRIC)).isEqualTo("valid: ");
        assertThat(figures().get("sacks")).isEqualByComparingTo("80");
        assertThat(figures().get("kilos")).isEqualByComparingTo("2000");
    }

    /**
     * #2541: a background build, with no caller to read a tenant's units from, validates the metric again in its
     * owner's units, as its apply did: a formula adding sacks to their alias builds — the catalogue alone reads two
     * labels and would refuse it — 80 sacks and 60 more.
     */
    @Test
    void aBackgroundBuildReadsTheMetricInItsOwnersUnits() {
        sacks();
        apply("/api/metrics/apply", metric(METRIC, """
            sacks: { sum: weight, unit: sacs }
            heavy: { sum: weight, unit: sac, where: [sku=A] }
            both: { formula: "sacks + heavy", unit: sac }
            """) + "  materialize: true\n").statusCode(200).body("status", nullValue());
        long generation = MetricBuilds.publish(adminDs, refreshes, materializer, 1, METRIC);
        assertThat(Jdbc.queryOne(adminDs, "MetricUnitConversionIT.point", "SELECT (measures ->> 'both')::numeric "
            + "FROM core.metric_point WHERE generation_id = ?", ps -> ps.setLong(1, generation),
            rs -> rs.getBigDecimal(1)).orElseThrow()).isEqualByComparingTo("140");
    }

    /** Tenant 1's units: a sack of 25 kg. */
    private void sacks() {
        execSql(adminDs, "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) VALUES ('depot', "
            + "'apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: depot }\nspec:\n  units:\n"
            + "    sac: { is: 25 kg, aliases: [sacs] }\n', 1)");
    }

    /** The Entity moves kg to t, its source still writing kg: the metric stays valid, every figure where it was. */
    @Test
    void anEntityMovingToAnotherUnitLeavesTheFiguresWhereTheyWere() throws Exception {
        apply("/api/metrics/apply", metric(METRIC, """
            tonnes: { sum: weight, unit: t }
            kilos: { sum: weight, unit: kg }
            """)).statusCode(200);
        apply("/api/entities/apply", entity("t", "    units: { weight: kg }\n")).statusCode(200);
        assertThat(state(METRIC)).isEqualTo("valid: ");
        Map<String, BigDecimal> figures = figures();
        assertThat(figures.get("tonnes")).isEqualByComparingTo("2");
        assertThat(figures.get("kilos")).isEqualByComparingTo("2000");
    }

    /** Another dimension, a sum across two zeros: stored, served by nothing, the reason said. */
    @Test
    void whatTheHubCannotConvertWaitsInvalid() {
        apply("/api/metrics/apply", metric(WAITS, "length: { sum: weight, unit: m }")).statusCode(200)
            .body("status", equalTo("invalid")).body("invalidReason", equalTo("spec.measures.length.unit: the measure "
                + "declares m, and its column weight holds kg — kg is a mass and m a length: one cannot become the other; "
                + "the metric waits, invalid, until they agree"));
        apply("/api/metrics/apply", metric(WAITS, "heat: { sum: temp, unit: °F }")).statusCode(200)
            .body("status", equalTo("invalid")).body("invalidReason", equalTo("spec.measures.heat.unit: the measure "
                + "declares °F, and its column temp holds °C — °C and °F do not share their zero: a sum in one is no sum "
                + "in the other; the metric waits, invalid, until they agree"));
    }

    /**
     * #2523: a tenant reading in us units. Beside the figures as stored, the door shows each column the display moves in
     * its counterpart, rounded once; the rows and the definition keep the stored ones. No display, no block. A gap in
     * °C is no reading: it stays as stored (review).
     */
    @Test
    void aTenantsDisplayShowsTheFiguresBesideTheStoredOnes() {
        apply("/api/metrics/apply", metric(METRIC, """
            kilos: { sum: weight, unit: kg }
            warmth: { avg: temp, unit: °C }
            hottest: { max: temp, unit: °C }
            coolest: { min: temp, unit: °C }
            range: { formula: "hottest - coolest", unit: °C }
            many: { count: rows }
            """)).statusCode(200);
        read().body("$", not(hasKey("display")));
        apply("/api/units/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata: { name: us-office }
            spec: { display: { locale: en-US, system: us } }
            """).statusCode(200);
        read().body("rows[0].kilos", equalTo(2000)).body("definition.measures.find { it.column == 'kilos' }.unit",
                equalTo("kg"))
            .body("display.units", equalTo(Map.of("kilos", "lb", "warmth", "°F", "hottest", "°F", "coolest", "°F")))
            .body("display.rows[0].kilos", equalTo(4409)).body("display.rows[0].warmth", equalTo(77.0f))
            .body("display.rows[0].hottest", equalTo(86.0f)).body("display.rows[0]", not(hasKey("range")))
            .body("display.rows[0]", not(hasKey("many"))).body("rows[0].range", equalTo(10));
    }

    /**
     * #2542: a tenant shows masses in its own sacks — 2000 kg read as 80 sacks — and a measure it declared in its sacks
     * reads, under a display in kg, as 2000 kg: its own unit read as its own on both sides of the display. So do its
     * views, over the metric and over its Entity once it holds the column in sacks.
     */
    @Test
    void aTenantsDisplayShowsFiguresInItsOwnUnit() {
        String depot = """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata: { name: depot }
            spec:
              units: { sac: { is: 25 kg } }
              display: { mass: %s }
            """;
        apply("/api/units/apply", depot.formatted("sac")).statusCode(200);
        apply("/api/metrics/apply", metric(METRIC, """
            kilos: { sum: weight, unit: kg }
            sacks: { sum: weight, unit: sac }
            """)).statusCode(200);
        read().body("rows[0].kilos", equalTo(2000)).body("rows[0].sacks", equalTo(80))
            .body("display.units", equalTo(Map.of("kilos", "sac"))).body("display.rows[0].kilos", equalTo(80));
        apply("/api/units/apply", depot.formatted("kg")).statusCode(200);
        read().body("display.units", equalTo(Map.of("sacks", "kg"))).body("display.rows[0].sacks", equalTo(2000));

        List<SchemaCard.Table> tables = new ArrayList<>(entityCards.resolve(1L, "mu"));
        tables.addAll(metricCards.resolve(1L, "mu"));
        cards.save(1L, "registry", new SchemaCard("mu", tables));
        post("/api/views/render", view(MetricSchemaBuilder.cardTableName(METRIC), "[kilos, sacks]"))
            .body("rows[0]._display.values", equalTo(Map.of("sacks", 2000)))
            .body("rows[0]._display.units", equalTo(Map.of("sacks", "kg")));
        apply("/api/entities/apply", entity("sac", "    units: { weight: kg }\n")).statusCode(200);
        post("/api/views/render", view("connector.v_muitem", "[sku, weight]"))
            .body("rows.find { it.sku == 'A' }._display.values", equalTo(Map.of("weight", 1500)))   // 60 sacks
            .body("rows.find { it.sku == 'A' }._display.units", equalTo(Map.of("weight", "kg")));
    }

    /**
     * #2523: a view over the Entity and one over the metric. Each column says the unit it is stored in; under a us display
     * naming mg/L for a concentration, each row shows under _display the figures it moves — a gap in °C left out, a unit
     * read per row as its row reads it — and one record's detail each field's, beside its value.
     */
    @Test
    void aViewShowsItsUnitsAndItsFiguresInTheTenantsDisplay() {
        apply("/api/metrics/apply", metric(METRIC, """
            kilos: { sum: weight, unit: kg }
            warmth: { avg: temp, unit: °C }
            hottest: { max: temp, unit: °C }
            coolest: { min: temp, unit: °C }
            range: { formula: "hottest - coolest", unit: °C }
            """)).statusCode(200);
        List<SchemaCard.Table> tables = new ArrayList<>(entityCards.resolve(1L, "mu"));
        tables.addAll(metricCards.resolve(1L, "mu"));
        cards.save(1L, "registry", new SchemaCard("mu", tables));
        String overEntity = view("connector.v_muitem", "[sku, weight, temp, chlore, chlore_unite]");
        String overMetric = view(MetricSchemaBuilder.cardTableName(METRIC), "[kilos, warmth, range]");

        post("/api/views/render", overEntity).body("columns.find { it.name == 'weight' }.unit", equalTo("kg"))
            .body("columns.find { it.name == 'temp' }.unit", equalTo("°C"))
            .body("columns.find { it.name == 'chlore' }.unit", equalTo("{chlore_unite}"))
            .body("columns.find { it.name == 'sku' }", not(hasKey("unit")))
            .body("rows.find { it.sku == 'A' }", not(hasKey("_display")));
        apply("/api/units/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata: { name: us-office }
            spec: { display: { locale: en-US, system: us, concentration: mg/L } }
            """).statusCode(200);

        post("/api/views/render", overEntity).body("rows.find { it.sku == 'A' }.weight", equalTo("1500"))
            .body("rows.find { it.sku == 'A' }._display.values",
                equalTo(Map.of("weight", 3307, "temp", 68.0f, "chlore", 2000)))   // A's 2 g/L
            .body("rows.find { it.sku == 'A' }._display.units",
                equalTo(Map.of("weight", "lb", "temp", "°F", "chlore", "mg/L")));
        // a page of it too; B's 500 kg has 3 digits: 1102.3 lb is shown 1100; its 3 mg/L is already in mg/L
        post("/api/views/render?pageSize=10", overEntity)
            .body("rows.find { it.sku == 'B' }._display.values", equalTo(Map.of("weight", 1100, "temp", 86.0f)));
        post("/api/views/render", overMetric).body("columns.find { it.name == 'warmth' }.unit", equalTo("°C"))
            .body("rows[0].kilos", equalTo(2000))
            .body("rows[0]._display.values", equalTo(Map.of("kilos", 4409, "warmth", 77.0f)))
            .body("rows[0]._display.units", equalTo(Map.of("kilos", "lb", "warmth", "°F")));
        post("/api/views/detail?key=A", overEntity)
            .body("fields.find { it.name == 'weight' }.value", equalTo("1500"))
            .body("fields.find { it.name == 'weight' }.unit", equalTo("kg"))
            .body("fields.find { it.name == 'weight' }.display", equalTo(Map.of("value", 3307, "unit", "lb")))
            .body("fields.find { it.name == 'chlore' }.unit", equalTo("g/L"))   // its row's, not {chlore_unite}
            .body("fields.find { it.name == 'chlore' }.display", equalTo(Map.of("value", 2000, "unit", "mg/L")))
            .body("fields.find { it.name == 'chlore_unite' }", not(hasKey("display")))
            .body("fields.find { it.name == 'sku' }", not(hasKey("unit")));
        bSaysItsOwnUnit(overEntity);
    }

    /** #2523 review: B's record says its own unit, mg/L, already the one shown: no display. */
    private static void bSaysItsOwnUnit(String overEntity) {
        post("/api/views/detail?key=B", overEntity).body("fields.find { it.name == 'chlore' }.unit", equalTo("mg/L"))
            .body("fields.find { it.name == 'chlore' }", not(hasKey("display")));
    }

    private static String view(String table, String columns) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: View
            metadata: { name: mu-view }
            spec:
              scope: mu
              table: %s
              columns: %s
            """.formatted(table, columns);
    }

    private static ValidatableResponse post(String door, String view) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1")
            .contentType("application/yaml; charset=UTF-8").body(view).post(door).then().statusCode(200)
            .log().ifValidationFails();
    }

    private static ValidatableResponse read() {
        return given().header("X-Tenant-Id", "1").get("/api/metrics/" + METRIC).then().statusCode(200)
            .log().ifValidationFails();
    }

    /** measure → figure, read from the metric's live view. */
    private Map<String, BigDecimal> figures() throws Exception {
        Map<String, BigDecimal> figures = new LinkedHashMap<>();
        try (Connection c = TenantReads.connection(adminDs, 1); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + MetricCompiler.viewName(METRIC))) {
            assertThat(rs.next()).isTrue();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++)
                if (!rs.getMetaData().getColumnName(i).startsWith("_"))
                    figures.put(rs.getMetaData().getColumnName(i), rs.getBigDecimal(i));
        }
        return figures;
    }

    private String state(String metric) {
        return Jdbc.queryOne(adminDs, "MetricUnitConversionIT.state", "SELECT status || ': ' || "
            + "coalesce(invalid_reason, '') FROM core.metric_manifest WHERE name = ?", ps -> ps.setString(1, metric),
            rs -> rs.getString(1)).orElseThrow();
    }

    /** In UTF-8, said: YamlBody's default charset is ISO-8859-1, and the hub would read °F as two other characters. */
    private static ValidatableResponse apply(String door, String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1")
            .contentType("application/yaml; charset=UTF-8").body(yaml).post(door).then().log().ifValidationFails();
    }

}
