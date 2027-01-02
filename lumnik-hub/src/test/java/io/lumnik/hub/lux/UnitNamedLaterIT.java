package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MaterializeOutcome;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TenantReads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.unit.UnitsManifestParser;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2719: a unit the tenant names converts the rows that wrote it before, at once and with no run. What was computed on
 * them before stops serving in the same transaction: Lux confirmed the old figure, and nothing asked for the new one.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class UnitNamedLaterIT {

    private static final String TABLE = "t_unit2719";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricMaterializer materializer;
    @Inject UnitsStore units;

    @BeforeEach
    void aRowWhoseUnitNobodyNamed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_unit2719", "sku", "v numeric", "vu");
        RegisteredTables.register(adminDs, 1L, TABLE);
        execSql(adminDs, "INSERT INTO connector." + TABLE + " (tenant_id, sku, v, vu) VALUES (1, 'A', 10, 'kg'), "
            + "(1, 'B', 90000, 'KGS.')");
        entity(1L, """
            kind: Entity
            name: Unit2719
            scopes: [desk]
            match: [sku]
            columns:
              weight: { unit: kg }
            sources:
              - table: t_unit2719
                map: { sku: sku, v: weight, vu: weight_unit }
                units: { weight: "{weight_unit}" }
            """);
        entity(1L, """
            kind: Entity
            name: UnitOver2719
            scopes: [desk]
            match: [sku]
            sources:
              - table: v_unit2719
                map: { sku: sku, weight: weight }
            """);
        metric("unit2719", "Unit2719");
        metric("unit2719over", "UnitOver2719");
        metric("unit2719by", "Unit2719", "weight", "  by: [sku]\n");
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.vital_manifest WHERE name LIKE 'vt-unit2719%'");
        execSql(adminDs, "DELETE FROM core.search_projection_mark WHERE search_index LIKE 'unit2719%'");
        execSql(adminDs, "DELETE FROM core.search_index WHERE name LIKE 'unit2719%'");
        MetricBuilds.drop(adminDs, "unit2719end");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_unitdesk2719");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_unitjoin2719");
        for (String m : List.of("unit2719by", "unit2719", "unit2719over")) MetricBuilds.drop(adminDs, m);
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = 'unit2719by'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_unitover2719");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_unit2719");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name IN ('unit2719', 'unitover2719', 'unitjoin2719', 'unitdesk2719')");
        execSql(adminDs, "DELETE FROM core.units_manifest WHERE owner_tenant_id IN (1, 2)");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = '" + TABLE + "'");
    }

    private void entity(long tenant, String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, tenant);
    }

    private void metric(String name, String entity) {
        metric(name, entity, "weight", "");
    }

    private void metric(String name, String entity, String column, String by) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata: { name: %s }
            spec:
              scope: desk
              title: Weight
              source: { entity: %s }
              materialize: true
            %s  measures:
                total: { sum: %s, unit: kg }
            """.formatted(name, entity, by, column);
        metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L);
        build(name);
    }

    private Due due(String metric) {
        return Jdbc.queryOne(adminDs, "due", "SELECT tenant_id, metric, request_seq, definition_version, attempts "
            + "FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, metric), rs ->
            new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    private void build(String metric) {
        assertThat(materializer.materialize(due(metric))).isEqualTo(MaterializeOutcome.PUBLISHED);
    }

    /** What the metric serves: its total, or nothing. */
    private Optional<String> served(String metric) {
        return TenantReads.query(adminDs, 1, "served", "SELECT trim_scale(total)::text FROM " + MetricCompiler.viewName(metric),
            _ -> {}, rs -> rs.getString(1)).stream().findFirst();
    }

    private boolean owed(String metric) {
        return Jdbc.exists(adminDs, "owed", "SELECT 1 FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?",
            ps -> ps.setString(1, metric));
    }

    private long units(long tenant, String spec) {
        String yaml = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: depot2719 }\nspec:\n" + spec;
        return units.apply(UnitsManifestParser.INSTANCE.parse(yaml), yaml, tenant, null);
    }

    private static final String KGS = "  units:\n    \"KGS.\": { is: 1 kg }\n";

    @Test
    void luxConfirmsNoFigureComputedBeforeTheUnitWasNamed() {
        String vital = """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata: { name: vt-unit2719 }
            spec:
              metric: unit2719
              measure: total
              above: { watch: 100, critical: 1000 }
            """;
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml").body(vital)
            .post("/api/vitals/apply").then().log().ifValidationFails().statusCode(200);
        assertThat(rule().at("/business/state").asText()).isEqualTo("healthy");

        units(1L, KGS);

        assertThat(rule().at("/business/state").asText()).as("the old figure is not said again").isEqualTo("unknown");
        build("unit2719");
        assertThat(rule().at("/business/state").asText()).isEqualTo("critical");
    }

    private static JsonNode rule() {
        return LuxContract.rule(given().headers(TestIdentity.tenantAndUser(1)), "vt-unit2719");
    }

    @Test
    void aMetricOverAnEntityReadingTheReplacedOneIsComputedAgainToo() {
        assertThat(served("unit2719over")).contains("10");

        units(1L, KGS);

        for (String m : List.of("unit2719", "unit2719over")) {
            assertThat(served(m)).as(m + " serves nothing until it is computed").isEmpty();
            build(m);
            assertThat(served(m)).as(m).contains("90010");
        }
    }

    /**
     * #2768 review: Unit2719 → unit2719by → an Entity joining it → a metric over that one. It serves on, and its figure is
     * right: no metric reads a value its Entity joins, from it or through another Entity, so none is computed on the
     * withdrawn result. The day one may, it must stop serving with it, and wait for it to be computed again.
     */
    @Test
    void aMetricOverAnEntityJoiningAWithdrawnOneReadsNoneOfItsFigures() {
        entity(1L, """
            kind: Entity
            name: UnitJoin2719
            scopes: [desk]
            match: [sku]
            sources:
              - table: t_unit2719
                map: { sku: sku, v: written }
            joins:
              - metric: unit2719by
                on: { sku: sku }
                map: { total: weight_total }
            """);
        metric("unit2719end", "UnitJoin2719", "written", "");

        units(1L, KGS);

        assertThat(served("unit2719by")).isEmpty();
        assertThat(served("unit2719end")).as("the values as written, no unit in them").contains("90010");
        for (String reading : List.of("by: [weight_total]", "where: [\"weight_total>0\"]"))
            assertThatThrownBy(() -> metric("unit2719end", "UnitJoin2719", "written", "  " + reading + "\n")).as(reading)
                .hasMessageContaining("UnitJoin2719 has no column 'weight_total'");
        assertThatThrownBy(() -> metric("unit2719end", "UnitJoin2719", "weight_total", ""))
            .hasMessageContaining("UnitJoin2719 has no column 'weight_total'");
        assertThatThrownBy(() -> entity(1L, """
            kind: Entity
            name: UnitDesk2719
            scopes: [desk]
            match: [sku]
            sources:
              - table: v_unitjoin2719
                map: { sku: sku, weight_total: weight_total }
            """)).hasMessageContaining("an Entity does not read a metric's values through another yet");
    }

    @Test
    void anApplyThatNamesNoUnitAsksForNothing() {
        units(1L, KGS);
        build("unit2719");
        build("unit2719over");

        units(1L, "  display: { locale: fr-FR }\n" + KGS);
        units(2L, "  units:\n    barrique: { is: 225 L }\n");

        assertThat(owed("unit2719")).as("a display, or another tenant's unit").isFalse();
        assertThat(served("unit2719")).contains("90010");
    }

    @Test
    void aSearchIndexOverItIsProjectedAgain() {
        execSql(adminDs, "INSERT INTO core.search_index (tenant_id, name, entity, language, manifest, manifest_yaml, status) "
            + "VALUES (1, 'unit2719', 'Unit2719', 'simple', '{}', 'kind: SearchIndex', 'valid'), "
            + "(1, 'unit2719over', 'UnitOver2719', 'simple', '{}', 'kind: SearchIndex', 'valid')");

        units(1L, KGS);

        assertThat(Jdbc.query(adminDs, "mark", "SELECT search_index FROM core.search_projection_mark WHERE tenant_id = 1 AND "
            + "search_index LIKE 'unit2719%' AND mark_kind = 'ALL'", _ -> {}, rs -> rs.getString(1)))
            .as("and one over an Entity reading it").containsExactlyInAnyOrder("unit2719", "unit2719over");
    }
}
