package io.lumnik.hub.entity;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.PAYMENTS;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.SALES;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2300: an Entity's formulas are computed by its view, on each row, from the columns the row holds — here two
 * materialised metrics joined by the commercial — under RLS, each tenant its own results; the apply refuses a formula
 * that cannot be computed honestly (a text operand, an operand of no known unit under {@code -}, a chain past the SQL
 * limit), by the door, each a {@code 400} naming the formula.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityFormulaIT {

    private static final long T2 = 2L;
    private static final long T3 = 3L;
    /** A metric over EfCommercial: refused, and dropped first in case it was not, since it would hold the view. */
    private static final String OVER_THE_ENTITY = "ef_taux_max";

    @Inject AgroalDataSource defaultDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject EntityRegistry registry;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject SchemaCardStore cards;

    private EntityFormulaFixture fixture;

    @BeforeEach
    void seed() throws Exception {
        fixture = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        clean();
        fixture.seed(List.of(T2, T3));
    }

    @AfterEach
    void clean() {
        MetricBuilds.drop(adminDs, OVER_THE_ENTITY);
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE name = 'ef-taux'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_efvue");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'efvue'");
        registry.remove("EfVue");
        fixture.drop();
    }

    private void apply(String yaml) {
        fixture.apply(yaml);
    }

    /** The apply door, as the hub's own tenant: the metrics it joins are shared, so is the Entity. */
    private ValidatableResponse applyByTheDoor(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then();
    }

    private void sale(long tenant, String ligne, String commercial, String montant) {
        execSql(adminDs, "INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + tenant
            + ", '" + ligne + "', '" + commercial + "', " + montant + ")");
    }

    private void payment(long tenant, String piece, String commercial, String montant) {
        execSql(adminDs, "INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES ("
            + tenant + ", '" + piece + "', '" + commercial + "', " + montant + ")");
    }

    private void rep(long tenant, String matricule, String commercial) {
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + tenant
            + ", '" + matricule + "', " + (commercial == null ? "NULL" : "'" + commercial + "'") + ")");
    }

    /** V-01 sold 100000, took 2000 back and was paid 85750: 85750 / 98000 = 87.5 %. */
    private void seedV01(long tenant) {
        rep(tenant, "M-1", "V-01");
        sale(tenant, "L-1", "V-01", "100000");
        sale(tenant, "L-2", "V-01", "-2000");
        payment(tenant, "P-1", "V-01", "85750");
    }

    private void build(long tenant, String metric) {
        MetricBuilds.publish(adminDs, refreshes, materializer, tenant, metric);
    }

    /** The commercial's row as {@code tenant} reads the Entity's view, under row-level security. */
    private Map<String, Object> row(long tenant, String matricule) {
        return Jdbc.transaction(defaultDs, "EntityFormulaIT.row", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            return Jdbc.queryOne(c, "EntityFormulaIT.read", "SELECT * FROM connector.v_efcommercial WHERE matricule = ?",
                ps -> ps.setString(1, matricule), rs -> {
                    Map<String, Object> out = new HashMap<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++)
                        out.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    return out;
                }).orElseThrow();
        });
    }

    private String storedYaml() {
        return Jdbc.queryOne(adminDs, "EntityFormulaIT.stored", "SELECT yaml_text FROM connector.entity_manifest "
            + "WHERE name = 'efcommercial'", ps -> {}, rs -> rs.getString(1)).orElseThrow();
    }

    @Test
    void aRowCarriesItsFormula() {
        apply(commercial(TAUX));
        seedV01(T2);
        build(T2, SALES);
        build(T2, PAYMENTS);

        assertThat((BigDecimal) row(T2, "M-1").get("taux_encaisse")).isEqualByComparingTo("87.5");
    }

    @Test
    void aGroupAbsentFromAPublishedResultComputesWithZero() {
        apply(commercial(TAUX));
        seedV01(T2);
        rep(T2, "M-2", "V-02");
        sale(T2, "L-3", "V-02", "50000");   // sales, and no payment at all
        build(T2, SALES);
        build(T2, PAYMENTS);

        Map<String, Object> r = row(T2, "M-2");
        assertThat((BigDecimal) r.get("encaisse")).isEqualByComparingTo("0");
        assertThat((BigDecimal) r.get("taux_encaisse")).isEqualByComparingTo("0.0");
    }

    @Test
    void noResultOnOneSideReadsEmpty() {
        apply(commercial(TAUX));
        seedV01(T2);
        build(T2, SALES);   // ef_encaisse applied, not computed yet

        Map<String, Object> r = row(T2, "M-1");
        assertThat((BigDecimal) r.get("ca")).isEqualByComparingTo("100000");
        assertThat(r).containsKey("taux_encaisse");
        assertThat(r.get("taux_encaisse")).as("no result: never an invented figure").isNull();
    }

    @Test
    void aRowWithoutItsKeyReadsEmpty() {
        apply(commercial(TAUX + "  net: { formula: \"ca - avoirs\", unit: EUR }\n"));
        seedV01(T2);
        rep(T2, "M-0", null);
        build(T2, SALES);
        build(T2, PAYMENTS);

        Map<String, Object> r = row(T2, "M-0");
        assertThat(r).containsKeys("taux_encaisse", "net");
        assertThat(r.get("net")).as("a row that meets no group is not a group of nothing: never 0").isNull();
        assertThat(r.get("taux_encaisse")).isNull();
    }

    @Test
    void aZeroDenominatorReadsEmpty() {
        apply(commercial(TAUX));
        seedV01(T2);
        rep(T2, "M-3", "V-03");
        sale(T2, "L-4", "V-03", "3000");
        sale(T2, "L-5", "V-03", "-3000");   // ca = avoirs
        payment(T2, "P-2", "V-03", "100");
        build(T2, SALES);
        build(T2, PAYMENTS);

        Map<String, Object> r = row(T2, "M-3");
        assertThat(r).containsKey("taux_encaisse");
        assertThat(r.get("taux_encaisse")).as("a division by zero is empty, never an error").isNull();
        assertThat((BigDecimal) row(T2, "M-1").get("taux_encaisse")).isEqualByComparingTo("87.5");
    }

    @Test
    void aFormulaOverAFormulaIsExpandedInline() {
        apply(commercial("""
              net: { formula: "ca - avoirs", unit: EUR }
              taux: { formula: "round(encaisse / net * 100, 1)", unit: "%" }
            """));
        seedV01(T2);
        build(T2, SALES);
        build(T2, PAYMENTS);

        Map<String, Object> r = row(T2, "M-1");
        assertThat((BigDecimal) r.get("net")).isEqualByComparingTo("98000");
        assertThat((BigDecimal) r.get("taux")).isEqualByComparingTo("87.5");
    }

    @Test
    void aFormulaOverTheRowAloneNeedsNoMetric() {
        String alone = commercial("  double_plafond: { formula: \"plafond * 2\", unit: EUR }\n")
            .replaceAll("(?s)joins:.*formulas:", "formulas:");
        apply(alone);
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial, plafond) VALUES (2, "
            + "'M-1', 'V-01', 5000)");

        assertThat((BigDecimal) row(T2, "M-1").get("double_plafond")).isEqualByComparingTo("10000");
    }

    @Test
    void aTextOperandIsRefusedAtApply() {
        applyByTheDoor(commercial("  x: { formula: \"commercial * 2\", unit: EUR }\n")).statusCode(400)
            .body("error", Matchers.containsString("formulas.x.formula: commercial is text in EfCommercial"));
    }

    @Test
    void aMappedColumnUnderMinusIsRefused() {
        applyByTheDoor(commercial("  x: { formula: \"encaisse - plafond\", unit: EUR }\n")).statusCode(400)
            .body("error", Matchers.containsString("formulas.x.formula: '-' needs operands of a known unit: plafond"));
        applyByTheDoor(commercial("  x: { formula: \"encaisse / plafond\", unit: \"%\" }\n")).statusCode(200);
    }

    /** #2474: a near miss of a known unit is said, never refused, and the unit is stored as written. */
    @Test
    void aNearMissUnitIsSaidAndKeptAsWritten() {
        applyByTheDoor(commercial("  x: { formula: \"encaisse / plafond\", unit: Kg }\n")).statusCode(200)
            .body("warnings", Matchers.hasItem("formulas.x.unit: unit \"Kg\" is not one the hub knows; did you mean "
                + "\"kg\"? It is compared as written and will never be converted."));
        assertThat(storedYaml()).contains("unit: Kg");

        applyByTheDoor(commercial("  x: { formula: \"encaisse / plafond\", unit: lots }\n")).statusCode(200)
            .body("warnings", Matchers.nullValue());
    }

    /** #2474: a metric's door says it too, beside the metric it applied. */
    @Test
    void aMetricSaysANearMissUnit() {
        apply(commercial(TAUX));
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T2)).contentType("application/yaml")
            .body("""
                apiVersion: apps.lumnik.io/v1
                kind: Metric
                metadata:
                  name: %s
                spec:
                  scope: ventes
                  title: Plafond
                  source:
                    entity: EfCommercial
                  measures:
                    plafond: { sum: plafond, unit: Kg }
                """.formatted(OVER_THE_ENTITY)).post("/api/metrics/apply").then().statusCode(200)
            .body("warnings", Matchers.contains("spec.measures.plafond.unit: unit \"Kg\" is not one the hub knows; "
                + "did you mean \"kg\"? It is compared as written and will never be converted."));
    }

    /** #2476: a measure declared in another unit than its column holds, or over a unit read per row, is said. */
    @Test
    void aMetricSaysWhatItsColumnsUnitMeans() {
        applyByTheDoor(commercial(TAUX) + "columns:\n  plafond: { unit: \"{commercial}\" }\n").statusCode(200);
        metricByTheDoor("plafond: { sum: plafond, unit: EUR }").statusCode(200)
            .body("warnings", Matchers.contains("spec.measures.plafond.sum: plafond's unit is read from each row "
                + "(commercial), and a sum adds the numbers whatever their unit. Pin it with where: [commercial=…], "
                + "or add commercial to by. Or let the Entity convert it: one unit in columns.plafond.unit, each source's in its units."));
        metricByTheDoor("plafond: { sum: plafond, unit: EUR, where: [commercial=EUR] }").statusCode(200)
            .body("warnings", Matchers.nullValue());
        // #2489: a value the hub does not know (a code) pins, and says nothing, as it did
        metricByTheDoor("plafond: { sum: plafond, unit: EUR, where: [commercial=V-01] }").statusCode(200)
            .body("warnings", Matchers.nullValue());
    }

    /**
     * #2483: the preparation state, both ways. A metric in the unit its Entity is about to hold waits invalid, its views
     * dropped, served by nothing, and the Entity's apply makes it valid; an Entity moving under a metric invalidates it,
     * whoever owns it, and the metric's re-apply makes it valid. No figure in one unit is served under another's label.
     */
    @Test
    void aMetricAndItsEntityMoveToANewUnitInEitherOrderWithoutALie() {
        String waits = "spec.measures.plafond.unit: the measure declares USD, and its column plafond holds EUR — EUR and "
            + "USD are two currencies, and the hub never converts one: read the amount your source already converted, "
            + "or keep each currency apart; the metric waits, invalid, until they agree";
        applyByTheDoor(commercial(TAUX) + "columns:\n  plafond: { unit: EUR }\n").statusCode(200);

        // the metric first: stored, invalid, no view
        metricByTheDoor("plafond: { sum: plafond, unit: USD }").statusCode(200)
            .body("status", Matchers.equalTo("invalid")).body("invalidReason", Matchers.equalTo(waits));
        assertThat(metricState()).isEqualTo("invalid: " + waits);
        assertThat(metricViewExists()).isFalse();
        assertThat(definitionOfItsVersion()).as("#2489: compiled whole, its definition kept, before it waits")
            .contains("\"unit\": \"USD\"");
        // then its Entity: compiled, valid
        applyByTheDoor(commercial(TAUX) + "columns:\n  plafond: { unit: USD }\n").statusCode(200);
        assertThat(metricState()).isEqualTo("valid: ");
        assertThat(metricViewExists()).isTrue();

        // the Entity first: the metric, another tenant's, is invalidated
        applyByTheDoor(commercial(TAUX) + "columns:\n  plafond: { unit: EUR }\n").statusCode(200);
        assertThat(metricState()).isEqualTo("invalid: " + waits);
        // then the metric, in the Entity's unit: valid
        metricByTheDoor("plafond: { sum: plafond, unit: EUR }").statusCode(200).body("status", Matchers.nullValue());
        assertThat(metricState()).isEqualTo("valid: ");
    }

    /** The citation of the definition the manifest's version names; "" when none (#2489: the preparation path compiles). */
    private String definitionOfItsVersion() {
        return Jdbc.queryOne(adminDs, "EntityFormulaIT.definition", "SELECT coalesce((SELECT d.citation::text FROM "
            + "core.metric_definition d JOIN core.metric_manifest m ON d.name = m.name AND d.version = m.definition_version "
            + "WHERE m.name = ?), '')", ps -> ps.setString(1, OVER_THE_ENTITY), rs -> rs.getString(1)).orElseThrow();
    }

    private String metricState() {
        return Jdbc.queryOne(adminDs, "EntityFormulaIT.metricState", "SELECT status || ': ' || coalesce(invalid_reason, '') "
            + "FROM core.metric_manifest WHERE name = ?", ps -> ps.setString(1, OVER_THE_ENTITY), rs -> rs.getString(1))
            .orElseThrow();
    }

    private boolean metricViewExists() {
        return Jdbc.queryOne(adminDs, "EntityFormulaIT.metricView", "SELECT to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, MetricCompiler.viewName(OVER_THE_ENTITY)), rs -> rs.getBoolean(1)).orElseThrow();
    }

    private ValidatableResponse metricByTheDoor(String measure) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T2)).contentType("application/yaml")
            .body("""
                apiVersion: apps.lumnik.io/v1
                kind: Metric
                metadata:
                  name: %s
                spec:
                  scope: ventes
                  title: Plafond
                  source:
                    entity: EfCommercial
                  measures:
                    %s
                """.formatted(OVER_THE_ENTITY, measure)).post("/api/metrics/apply").then();
    }

    /** #2436: a mapped column holds the unit its {@code columns.<name>.unit} declares as a text; one read per row does not. */
    @Test
    void aMappedColumnHoldsTheUnitItsColumnDeclares() {
        String minus = commercial("  x: { formula: \"encaisse - plafond\", unit: EUR }\n");
        applyByTheDoor(minus + "columns:\n  plafond: { unit: EUR }\n").statusCode(200);
        applyByTheDoor(minus + "columns:\n  plafond: { unit: USD }\n").statusCode(400)
            .body("error", Matchers.containsString("formulas.x.formula: '-'"));
        applyByTheDoor(minus + "columns:\n  plafond: { unit: \"{commercial}\" }\n").statusCode(400)
            .body("error", Matchers.containsString("'-' needs operands of a known unit: plafond"));
        String one = commercial("  x: { formula: \"round(plafond, 0)\", unit: USD }\n");
        applyByTheDoor(one).statusCode(200);   // no unit declared: taken as written
        applyByTheDoor(one + "columns:\n  plafond: { unit: EUR }\n").statusCode(400)
            .body("error", Matchers.containsString("formulas.x"));
    }

    @Test
    void aChainPastTheSqlLimitIsRefused() {
        String before = commercial(TAUX);
        applyByTheDoor(before).statusCode(200);
        // f1 is 15 characters of SQL, and each next one twice its operand in parentheses: 22 * 2^(n-1) - 7. f12 is
        // 45049, under 64 KiB; f13 is 90105, the first past it; f14 is never expanded. Declared deepest first, so f14's
        // expansion meets f13 alone before the formulas' sum could pass the limit
        List<String> chain = new ArrayList<>(List.of("  f1: { formula: \"ca + ca\", unit: EUR }\n"));
        for (int n = 2; n <= 14; n++)
            chain.add(0, "  f" + n + ": { formula: \"f" + (n - 1) + " + f" + (n - 1) + "\", unit: EUR }\n");
        applyByTheDoor(commercial(String.join("", chain))).statusCode(400)
            .body("error", Matchers.containsString("formulas.f13: the formula expands past 64 KiB of SQL; reference "
                + "fewer formulas"));
        assertThat(storedYaml()).as("nothing stored").isEqualTo(before);
    }

    @Test
    void formulasPastTheSqlLimitTogetherAreRefused() {
        String before = commercial(TAUX);
        applyByTheDoor(before).statusCode(200);
        // f1..f10 as above: 22436 characters together, f10 alone 11257; each g is f10 and a literal, 11263. With the
        // names, g3 brings the sum to about 56 K, g4 past 64 KiB: each formula is far under the limit alone
        StringBuilder set = new StringBuilder("  f1: { formula: \"ca + ca\", unit: EUR }\n");
        for (int n = 2; n <= 10; n++)
            set.append("  f").append(n).append(": { formula: \"f").append(n - 1).append(" + f").append(n - 1)
                .append("\", unit: EUR }\n");
        for (int k = 1; k <= 5; k++) set.append("  g").append(k).append(": { formula: \"f10 + ").append(k)
            .append("\", unit: EUR }\n");
        applyByTheDoor(commercial(set.toString())).statusCode(400)
            .body("error", Matchers.containsString("formulas.g4: the formulas up to this one expand past 64 KiB of SQL "
                + "together; declare fewer formulas or reference fewer"));
        assertThat(storedYaml()).as("nothing stored").isEqualTo(before);
    }

    /** A formula follows a joined column's limits (#2300): another Entity built on this view maps none of it. */
    @Test
    void anotherEntityDoesNotReadAFormulaThroughThisOnesView() {
        apply(commercial(TAUX));
        applyByTheDoor("""
            kind: Entity
            name: EfVue
            scopes: [ventes]
            match: [matricule]
            sources:
              - table: v_efcommercial
                map: { matricule: matricule, taux_encaisse: taux_lu }
            """).statusCode(400)
            .body("error", Matchers.containsString("sources[0] maps 'taux_encaisse', a formula of EfCommercial"))
            .body("error", Matchers.containsString("an Entity does not read another's formulas yet"));
    }

    /** Nor does a Workflow over the Entity's view take one as its status, key, order or due date. */
    @ParameterizedTest
    @ValueSource(strings = {
        "on: { table: connector.v_efcommercial, column: taux_encaisse, key: matricule }",
        "on: { table: connector.v_efcommercial, column: commercial, key: taux_encaisse }",
        "on: { table: connector.v_efcommercial, column: commercial, key: matricule, order: taux_encaisse }",
        "on: { table: connector.v_efcommercial, column: commercial, key: matricule }\n  "
            + "due: { column: taux_encaisse, states: [\"A\"] }"})
    void aWorkflowDoesNotWatchAFormula(String on) {
        apply(commercial(TAUX));
        cards.save(DeploymentTenancy.HUBADMIN_TENANT, "registry", new SchemaCard("ventes", List.of(new SchemaCard.Table(
            "connector.v_efcommercial", "EfCommercial", List.of(new SchemaCard.Column("taux_encaisse", "numeric",
                "Taux d'encaissement"))))));
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body("""
                apiVersion: apps.lumnik.io/v1
                kind: Workflow
                metadata: { name: ef-taux }
                spec:
                  scope: ventes
                  provenance: declared
                  %s
                  states:
                    - { code: "A", initial: true }
                    - { code: "B", terminal: true }
                  transitions:
                    - { from: ["A"], to: "B" }
                """.formatted(on)).post("/api/workflows/apply").then().statusCode(400)
            .body("error", Matchers.containsString("'taux_encaisse' of connector.v_efcommercial is a formula of "
                + "EfCommercial"))
            .body("error", Matchers.containsString("a workflow does not watch a formula yet"));
    }

    /** Nor does a metric over the Entity read one: a formula is not among the columns a metric reads. */
    @Test
    void aMetricOverTheEntityDoesNotReadAFormula() {
        apply(commercial(TAUX));
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T2)).contentType("application/yaml")
            .body("""
                apiVersion: apps.lumnik.io/v1
                kind: Metric
                metadata:
                  name: %s
                spec:
                  scope: ventes
                  title: Taux maximal
                  source:
                    entity: EfCommercial
                  measures:
                    taux: { max: taux_encaisse, unit: "%%" }
                """.formatted(OVER_THE_ENTITY)).post("/api/metrics/apply").then().statusCode(400)
            .body("error", Matchers.equalTo("spec.measures.taux.max: EfCommercial has no column 'taux_encaisse'"));
    }

    /** Nor does the Entity's CSV snapshot ({@code lm entity export}) write one. */
    @Test
    void theEntitysCsvSnapshotDoesNotWriteAFormula() {
        apply(commercial(TAUX));
        seedV01(T2);
        build(T2, SALES);
        build(T2, PAYMENTS);
        assertThat((BigDecimal) row(T2, "M-1").get("taux_encaisse")).isEqualByComparingTo("87.5");

        String csv = given().headers(TestIdentity.tenantAndUser(T2)).get("/api/exports/entities/EfCommercial/download")
            .then().statusCode(200).extract().asString();
        assertThat(csv.lines().findFirst().orElseThrow()).contains("\"matricule\"").doesNotContain("taux_encaisse");
        assertThat(csv).contains("\"M-1\"").doesNotContain("87.5");
    }

    @Test
    void anotherTenantsResultsNeverMeet() {
        apply(commercial(TAUX));
        seedV01(T2);
        rep(T3, "M-1", "V-01");
        build(T2, SALES);
        build(T2, PAYMENTS);

        Map<String, Object> other = row(T3, "M-1");
        assertThat(other).containsKey("taux_encaisse");
        assertThat(other.get("taux_encaisse")).as("tenant 3 has no result").isNull();
        assertThat((BigDecimal) row(T2, "M-1").get("taux_encaisse")).isEqualByComparingTo("87.5");
    }
}
