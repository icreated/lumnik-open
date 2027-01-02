package io.lumnik.hub.unit;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.EntitySchemaBuilder;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.TenantReads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2541: a shared Entity, and a shared metric, read the catalogue only (#2526) — whoever reads them. A unit a tenant
 * defines, a sack of 25 kg, is that tenant's: the same word written in a shared source is a label there, never converted
 * with the tenant's factor nor compared as the tenant's mass.
 */
@QuarkusTest
class SharedSourceUnitsIT {

    private static final long HUB = DeploymentTenancy.HUBADMIN_TENANT;
    private static final String ENTITY = """
        kind: Entity
        name: SharedSack2541
        match: [code]
        scopes: [depot]
        columns:
          weight: { unit: sac }
          cap: { unit: kg }
        sources:
          - table: t_shared_sack
            map: { code: code, weight: weight, cap: cap }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntitySchemaBuilder entityCards;
    @Inject SchemaCardStore cards;

    @BeforeEach
    void sharedEntity() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, "t_shared_sack", "v_sharedsack2541", "code", "weight numeric",
            "cap numeric");
        execSql(adminDs, "INSERT INTO connector.t_shared_sack VALUES (1, 'A', 2, 30), (1, 'B', 6, 30)");
        apply(HUB, "/api/entities/apply", ENTITY).statusCode(200);
        // tenant 1 counts in sacks of 25 kg; the shared Entity's sac is only a word
        execSql(adminDs, "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) VALUES ('depot', "
            + "'apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: depot }\nspec:\n  units:\n"
            + "    sac: { is: 25 kg }\n', 1)");
    }

    @AfterEach
    void clean() {
        for (String sql : List.of("DELETE FROM core.vital_manifest WHERE name LIKE 'ss-%'",
                "DELETE FROM core.process_manifest WHERE name LIKE 'ss-%'",
                "DELETE FROM connector.export_manifest WHERE name LIKE 'ss-%'",
                "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1",
                "DELETE FROM connector.schema_card WHERE scope = 'depot'",
                "DROP VIEW IF EXISTS connector.v_ssdepot", "DROP TABLE IF EXISTS connector.t_ss_depot",
                "DELETE FROM connector.entity_manifest WHERE name = 'ssdepot'",
                "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = 't_ss_depot'"))
            execSql(adminDs, sql);
        MetricBuilds.drop(adminDs, "ss_bycode");
        MetricBuilds.drop(adminDs, "ss_kilos");
        MetricBuilds.drop(adminDs, "ss_sacks");
        for (String sql : List.of("DROP VIEW IF EXISTS connector.v_sharedsack2541",
                "DROP TABLE IF EXISTS connector.t_shared_sack",
                "DELETE FROM connector.entity_manifest WHERE name = 'sharedsack2541'",
                "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = 't_shared_sack'"))
            execSql(adminDs, sql);
    }

    /** A tenant's metric sums the shared Entity's sacks as written — 8 — never as 25 kg each. */
    @Test
    void aTenantsMetricReadsASharedEntitysWordAsWritten() {
        apply(1L, "/api/metrics/apply", metric("ss_kilos", "kilos: { sum: weight, unit: kg }", false)).statusCode(200);
        BigDecimal kilos = TenantReads.query(adminDs, 1, "SharedSourceUnitsIT.kilos", "SELECT kilos FROM "
            + MetricCompiler.viewName("ss_kilos"), ps -> {}, rs -> rs.getBigDecimal(1)).getFirst();
        assertThat(kilos).isEqualByComparingTo("8");
    }

    /** A tenant's Export cannot deliver the shared Entity's sacks in kg: the hub converts no word. */
    @Test
    void aTenantsExportDoesNotConvertASharedEntitysWord() {
        apply(1L, "/api/exports/apply", export("- code\n- { name: weight, unit: kg }")).statusCode(400)
            .body("error", equalTo("spec.columns[1].unit: the hub does not convert sac into kg"));
    }

    /** A tenant's Process compares the shared Entity's sacks with a column in kg as written: no two units apart. */
    @Test
    void aTenantsProcessComparesASharedEntitysWordAsWritten() {
        cards.save(1L, "registry", new SchemaCard("depot", entityCards.resolve(1L, "depot")));
        apply(1L, "/api/processes/apply", "apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: ss-cap }\n"
            + "spec:\n  scope: depot\n  on: { event: data.row.changed, table: connector.v_sharedsack2541 }\n"
            + "  when: [ \"weight>{cap}\" ]\n  emit: { type: decision.ss-cap, message: \"{code}\", key: code }\n")
            .statusCode(200);
    }

    /** A tenant's vital in kg over a shared metric's sacks: a word, not a mass apart from kg — applied. */
    @Test
    void aTenantsVitalReadsASharedMetricsWordAsWritten() {
        apply(HUB, "/api/metrics/apply", metric("ss_sacks", "sacks: { sum: weight, unit: sac }", true))
            .statusCode(200);
        apply(1L, "/api/vitals/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: ss-sacks
            spec:
              metric: ss_sacks
              measure: sacks
              unit: kg
              above: { watch: 5, critical: 10 }
            """).statusCode(200);
    }

    /**
     * A tenant's Entity never joins a shared metric (#2288): a joined measure's unit is always written by the joining
     * Entity's owner, so the Entity's own units read it (#2541). Were it allowed, the shared metric's word sac would be
     * read as the tenant's 25 kg in every Process and Export over the Entity.
     */
    @Test
    void aTenantsEntityJoinsNoSharedMetric() throws Exception {
        apply(HUB, "/api/metrics/apply", SACKS_BY_CODE).statusCode(200);
        EntitySourceTableFixture.create(adminDs, "t_ss_depot", "v_ssdepot", "code");
        apply(1L, "/api/entities/apply", JOINING_DEPOT).statusCode(400).body("error", equalTo("joins: metric "
            + "'ss_bycode' is shared: an Entity joins a metric of its own owner, a shared Entity a shared metric"));
    }

    /** Tenant 1's depot, joining the shared sacks by code. */
    private static final String JOINING_DEPOT = """
        kind: Entity
        name: SsDepot
        match: [code]
        scopes: [depot]
        sources:
          - table: t_ss_depot
            map: { code: code }
        joins:
          - metric: ss_bycode
            on: { code: code }
            map: { sacks: sacks }
        """;

    /** The shared Entity's sacks by code, materialised to be joined. */
    private static final String SACKS_BY_CODE = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: ss_bycode
        spec:
          scope: depot
          title: Sacks by code
          source: { entity: SharedSack2541 }
          materialize: true
          by: [code]
          measures:
            sacks: { sum: weight, unit: sac }
        """;

    private static String metric(String name, String measures, boolean materialize) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: depot
              title: Sacks
              source: { entity: SharedSack2541 }
              measures:
                %s
            """.formatted(name, measures) + (materialize ? "  materialize: true\n" : "");
    }

    private static String export(String columns) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: ss-out
            spec:
              scope: depot
              source:
                entity: SharedSack2541
              columns:
            %s
              order: [code]
              format:
                kind: csv
              destination:
                kind: sftp
                host: exchange.example.com
                user: lumnik
                path: /out/export.csv
                key_env: TEST_SFTP_KEY
                host_key_fingerprint: "SHA256:AAAA"
              mode: snapshot
            """.formatted(columns.indent(4).stripTrailing());
    }

    private static ValidatableResponse apply(long tenant, String door, String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(tenant))
            .contentType("application/yaml; charset=UTF-8").body(yaml).post(door).then().log().ifValidationFails();
    }
}
