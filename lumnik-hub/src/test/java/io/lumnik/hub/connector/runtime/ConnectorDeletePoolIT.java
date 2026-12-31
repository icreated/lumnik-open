package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.search.ProjectionSink;
import io.lumnik.hub.search.ProjectionSinkGate;
import io.lumnik.hub.sql.TableLock;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

/**
 * #2930 review: a delete's purge holds one admin connection and the locks of its tables. As many purges as the pool has
 * connections, on tables of their own, all go through: none asks the pool for a second one that only another would free.
 */
@QuarkusTest
@TestProfile(EndpointRunConcurrencyBoundIT.SmallAdminPool.class)
class ConnectorDeletePoolIT {

    private static final int POOL = 4;

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final String id = UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    void clean() {
        for (int i = 0; i < POOL; i++) execSql(adminDs, "DROP TABLE IF EXISTS connector." + table(i));
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name LIKE 't_pool_" + id + "%'");
        execSql(adminDs, "DELETE FROM connector.connector WHERE name LIKE 'pool-" + id + "%'");
    }

    @Test
    void as_many_deletes_as_the_pool_has_connections_all_end() throws Exception {
        assertThat(adminDs.getConfiguration().connectionPoolConfiguration().maxSize()).isEqualTo(POOL);
        ProjectionSink sink = mock(ProjectionSink.class);   // without a provider the marks read nothing
        QuarkusMock.installMockForType(new ProjectionSinkGate() {
            @Override public Optional<ProjectionSink> resolve() { return Optional.of(sink); }
        }, ProjectionSinkGate.class);
        List<UUID> connectors = new ArrayList<>();
        for (int i = 0; i < POOL; i++) {
            execSql(adminDs, "CREATE TABLE connector." + table(i) + " (tenant_id bigint NOT NULL, _run_id uuid)");
            connectors.add(writer(i, "a"));
            writer(i, "b");   // the table stays, so its indexes are asked for too
        }

        List<CompletableFuture<Integer>> deletes = new ArrayList<>();
        // One holds the four tables until the four purges wait, a connection each; the other looks, outside any transaction.
        try (Connection rival = outOfThePool(); Connection looks = outOfThePool()) {
            int holder = Jdbc.queryOne(rival, "pid", "SELECT pg_backend_pid()", ps -> { }, rs -> rs.getInt(1)).orElseThrow();
            rival.setAutoCommit(false);
            for (int i = 0; i < POOL; i++) TableLock.exclusive(rival, "connector", table(i));
            for (UUID c : connectors) {
                deletes.add(CompletableFuture.supplyAsync(() -> given().headers(TestIdentity.tenantAndUser(1))
                    .when().delete("/api/platform/connectors/" + c).statusCode(), TestThreads.OWN));
            }
            await().atMost(Duration.ofSeconds(30)).until(() -> Jdbc.queryOne(looks, "waiting", "SELECT count(*) FROM pg_stat_activity "
                + "WHERE ? = ANY (pg_blocking_pids(pid))", ps -> ps.setInt(1, holder), rs -> rs.getInt(1)).orElseThrow() == POOL);
            rival.commit();
        }

        for (CompletableFuture<Integer> delete : deletes) assertThat(delete.get(60, TimeUnit.SECONDS)).isEqualTo(204);
        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE name LIKE 'pool-" + id + "%'")).isEqualTo(POOL);
    }

    private String table(int i) {
        return "t_pool_" + id + "_" + i;
    }

    private UUID writer(int i, String which) {
        UUID connector = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + connector + "', 1, 'pool-" + id + "-"
            + i + which + "', 'csv-file')");
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, connector_id) "
            + "VALUES (1, 'pool', 'connector', '" + table(i) + "', '{}'::jsonb, '" + connector + "')");
        return connector;
    }

    private Connection outOfThePool() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            return DriverManager.getConnection(c.getMetaData().getURL(), "lumnik_app", "lumnik_app_dev_password");
        }
    }
}
