package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.run.RlsOidcProfile;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.StreamSupport;

import static io.lumnik.hub.lux.LuxContract.answer;
import static io.lumnik.hub.lux.LuxContract.rule;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2336: Lux under the database's tenant boundary, with real bearer JWTs. A shared vital over a shared metric is
 * evaluated per tenant, each over its own rows; a vital a tenant owns is absent to another.
 */
@QuarkusTest
@TestProfile(RlsOidcProfile.class)
class LuxRlsIT {

    private static final String TABLE = "t_luxrls2336";
    private static final String ENTITY = "luxrls2336";
    private static final String SCOPE = "luxrls";
    private static final String SHARED_METRIC = "luxrls_share";
    private static final String OWN_METRIC = "luxrls_own";
    private static final String SHARED = "lux-rls-shared";
    private static final String OWNED = "lux-rls-owned";
    private static final String STRAY = "lux-rls-stray";

    @Inject VitalStore vitals;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler compiler;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_" + ENTITY, "code", "status");
        String entity = """
            kind: Entity
            name: %s
            scopes: [%s]
            match: [code]
            sources:
              - table: %s
                map: { code: code, status: status }
            """.formatted(ENTITY, SCOPE, TABLE);
        assertThat(entities.apply(new EntityManifestParser().parse(entity), entity, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        metric(SHARED_METRIC, DeploymentTenancy.HUBADMIN_TENANT);
        // tenant 1 owes nothing; tenant 2 has one line overdue out of two
        execSql(adminDs, "INSERT INTO connector." + TABLE + " (tenant_id, code, status) VALUES "
            + "(1, 'A1', 'open'), (1, 'A2', 'open'), (2, 'B1', 'overdue'), (2, 'B2', 'open')");
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, SHARED_METRIC);
        MetricBuilds.publish(adminDs, refreshes, materializer, 2L, SHARED_METRIC);
        String shared = vital(SHARED, SHARED_METRIC);
        assertThat(vitals.upsert(VitalManifestParser.INSTANCE.parse(shared), shared, DeploymentTenancy.HUBADMIN_TENANT,
            null, null, null).outcome()).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.vital_manifest WHERE name IN ('" + SHARED + "', '" + OWNED + "', '"
            + STRAY + "')");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE source IN ('metric:" + SHARED_METRIC + "', 'metric:"
            + OWN_METRIC + "')");
        MetricBuilds.drop(adminDs, OWN_METRIC);
        MetricBuilds.drop(adminDs, SHARED_METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_" + ENTITY);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY + "'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '"
            + TABLE + "'");
    }

    @Test
    void aSharedVitalIsEvaluatedOverEachTenantsRows() {
        JsonNode one = rule(integrator(1L), SHARED);
        JsonNode two = rule(integrator(2L), SHARED);

        assertThat(one.at("/business/state").asText()).isEqualTo("healthy");
        assertThat(two.at("/business/state").asText()).isEqualTo("critical");
        assertThat(two.at("/business/reason").asText()).isEqualTo("rule.critical");
        assertThat(one.at("/business/evaluatedOn/generation").asLong())
            .isNotEqualTo(two.at("/business/evaluatedOn/generation").asLong());
    }

    @Test
    void aVitalATenantOwnsIsAbsentForAnother() {
        integrator(1L).config(YamlBody.CONFIG).contentType("application/yaml").body(vital(OWNED, SHARED_METRIC))
            .post("/api/vitals/apply").then().statusCode(200);

        assertThat(rule(integrator(1L), OWNED).at("/business/state").asText()).isEqualTo("healthy");
        integrator(2L).get("/api/platform/lux/" + OWNED).then().statusCode(404);
        assertThat(StreamSupport.stream(answer(integrator(2L), "/api/platform/lux").path("rules").spliterator(), false)
            .map(r -> r.path("id").asText()).toList()).contains("vital:" + SHARED).doesNotContain("vital:" + OWNED);
    }

    /** The rule's owner must read its metric: a shared rule over a metric one tenant owns does not fit it. */
    @Test
    void aSharedVitalOverATenantsOwnMetricIsInvalid() {
        metric(OWN_METRIC, 1L);
        String stray = vital(STRAY, OWN_METRIC);
        assertThat(vitals.upsert(VitalManifestParser.INSTANCE.parse(stray), stray, DeploymentTenancy.HUBADMIN_TENANT,
            null, null, null).outcome()).isInstanceOf(ScopeGuardedUpsert.Applied.class);

        JsonNode r = rule(integrator(1L), STRAY);

        assertThat(r.at("/business/state").asText()).isEqualTo("unknown");
        assertThat(r.at("/business/reason").asText()).isEqualTo("policy.invalid");
    }

    private void metric(String name, long from) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: %s
              title: Overdue share
              source:
                entity: %s
              materialize: true
              measures:
                lines: { count: rows }
                overdue: { count: rows, where: [status=overdue] }
                share: { formula: "overdue / lines", unit: ratio }
            """.formatted(name, SCOPE, ENTITY);
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, from))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    private static String vital(String name, String metric) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: %s
            spec:
              metric: %s
              measure: share
              above: { watch: 0.05, critical: 0.10 }
            """.formatted(name, metric);
    }

    private static RequestSpecification integrator(long tenant) {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_integrator"), null, tenant));
    }
}
