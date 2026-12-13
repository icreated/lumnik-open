package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2336: a read names the {@code core.metric_generation} row it read ({@link Availability#generation()}), so a later
 * verdict can be pinned to that result. It is internal: the {@code materialization} a door says never carries it.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricReaderGenerationIT {

    private static final String TABLE = "t_gen2336";
    private static final String ENTITY_VIEW = "v_acmegen2336";
    private static final String METRIC = "gen2336_orders";

    @Inject MetricMaterializer materializer;
    @Inject MetricReader reader;
    @Inject MetricViewCompiler compiler;
    @Inject MetricRefreshStore refreshes;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void aOneRowMaterialisedMetric() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "order_no", "amount numeric");
        RegisteredTables.register(adminDs, 1L, TABLE);
        execSql(adminDs, "INSERT INTO connector." + TABLE + " (tenant_id, order_no, amount) VALUES (1, 'A', 10)");
        String entity = """
            kind: Entity
            name: AcmeGen2336
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_gen2336
                map: { order_no: order_no, amount: amount }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(entity), entity, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: gen2336_orders
            spec:
              scope: desk
              title: Orders
              source:
                entity: AcmeGen2336
              materialize: true
              measures:
                total: { sum: amount, unit: EUR }
            """;
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    @AfterEach
    void clean() {
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'acmegen2336'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '"
            + TABLE + "'");
    }

    @Test
    void theReadNamesTheResultItRead() {
        long id = MetricBuilds.publish(adminDs, refreshes, materializer, 1L, METRIC);

        Availability read = reader.read(1L, METRIC, 10, Optional.empty()).materialized().orElseThrow();

        assertThat(read.generation()).isEqualTo(id);
    }

    @Test
    void noDoorSaysTheId() {
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, METRIC);

        Availability read = reader.read(1L, METRIC, 10, Optional.empty()).materialized().orElseThrow();

        assertThat(read.generation()).isNotNull();
        assertThat(read.said()).doesNotContainKey("generation").containsKey("state");
    }

    @Test
    void noGenerationHasNoId() {
        assertThat(Availability.NO_GENERATION.generation()).isNull();
    }
}
