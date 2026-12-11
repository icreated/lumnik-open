package io.lumnik.hub.connector.mapping.writer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.sql.TableLock;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static io.restassured.RestAssured.given;

/** #2337: a connector delete that waited too long for an index build answers in words, and changes nothing. */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
@Timeout(value = 60, unit = SECONDS)
class ConnectorDeleteWaitsForBuildIT {

    @Inject DynamicTableRegistry registry;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void aDeleteOutlastedByABuildIsA409InWordsAndTheTableStays() throws Exception {
        String table = "t_wait2337_" + System.nanoTime();
        UUID connector = UUID.randomUUID();
        exec("CREATE TABLE connector." + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL)");
        exec("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + connector
            + "', 1, 'wait2337-" + System.nanoTime() + "', 'csv-file')");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (1, 'm-" + table + "', 'connector', '" + table + "', '{}'::jsonb, '" + connector + "')");
        DynamicTableRegistry real = (DynamicTableRegistry) ClientProxy.unwrap(registry);
        real.buildWait(Duration.ofMillis(500));
        try (Connection build = adminDs.getConnection()) {
            assertThat(TableLock.tryBuilding(build, "connector", table)).isTrue();
            try {
                given().headers(TestIdentity.tenantAndUser(1))
                    .when().delete("/api/platform/connectors/" + connector)
                    .then().statusCode(409)
                    .body("error", equalTo("an index build on connector." + table
                        + " is still running; delete the connector again in a moment"));
            } finally {
                TableLock.releaseBuilding(build, "connector", table);
                real.buildWait(Duration.ofSeconds(60));
            }
        }
        assertThat(Jdbc.exists(adminDs, "ConnectorDeleteWaitsForBuildIT.table", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, "connector." + table))).as("nothing was dropped").isTrue();
        given().headers(TestIdentity.tenantAndUser(1)).when().delete("/api/platform/connectors/" + connector)
            .then().statusCode(204);
        assertThat(Jdbc.exists(adminDs, "ConnectorDeleteWaitsForBuildIT.gone", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, "connector." + table))).as("the retry drops it").isFalse();
    }

    private void exec(String sql) {
        Jdbc.update(adminDs, "ConnectorDeleteWaitsForBuildIT.exec", sql, ps -> { });
    }
}
