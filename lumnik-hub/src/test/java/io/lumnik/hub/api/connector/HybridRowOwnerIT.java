package io.lumnik.hub.api.connector;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2812: a row of a shared hybrid table belongs to the connector and the endpoint that last changed it. Written by the
 * real writer, taken by the real doors: a connector delete and an endpoint purge remove what that connector, or that
 * endpoint, wrote last, and the dry run announces exactly that.
 */
@QuarkusTest
class HybridRowOwnerIT {

    private static final long TENANT = 1L;

    /** A connector's endpoint, as the writer stamps it. */
    private record Writer(UUID connector, UUID endpoint) {}

    @Inject HybridJsonbWriter writer;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<UUID> connectors = new ArrayList<>();
    private String table;
    private Writer a;
    private Writer b;

    @BeforeEach
    void two_connectors_on_one_table() {
        table = "ext.owner_" + System.nanoTime();
        a = endpointOf(connector("a"));
        b = endpointOf(connector("b"));
    }

    @AfterEach
    void drop() {
        for (UUID c : connectors) execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + c + "'");
        execSql(adminDs, "DROP TABLE IF EXISTS " + table);
        execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_schema || '.' || table_name = '" + table + "'");
    }

    @Test
    void deleting_the_first_writer_keeps_the_version_another_wrote_since() {
        write(a, "k1", 10);
        write(a, "k2", 20);
        write(b, "k1", 11);

        assertThat(goingWith(a)).isEqualTo(1);
        delete(a);

        assertThat(rows()).isEqualTo(Map.of("k1", 11L));
    }

    @Test
    void deleting_the_last_writer_takes_its_version_with_it() {
        write(a, "k1", 10);
        write(a, "k2", 20);
        write(b, "k1", 11);

        assertThat(goingWith(b)).isEqualTo(1);
        delete(b);

        assertThat(rows()).isEqualTo(Map.of("k2", 20L));
    }

    /** #903 leaves such a row alone, so it says nothing of who else sends it. */
    @Test
    void a_row_another_connector_sent_unchanged_stays_the_first_ones() {
        write(a, "k1", 10);
        write(b, "k1", 10);

        assertThat(goingWith(b)).isZero();
        assertThat(goingWith(a)).isEqualTo(1);
        delete(a);

        assertThat(rows()).isEmpty();
    }

    @Test
    void purging_an_endpoint_keeps_the_rows_another_connector_changed_since() {
        write(a, "k1", 10);
        write(a, "k2", 20);
        write(b, "k1", 11);

        purges(a, 1);

        assertThat(rows()).isEqualTo(Map.of("k1", 11L));
        purges(b, 1);
        assertThat(rows()).isEmpty();
    }

    @Test
    void purging_an_endpoint_keeps_the_rows_another_endpoint_of_its_connector_changed_since() {
        Writer second = endpointOf(a.connector());
        write(a, "k1", 10);
        write(a, "k2", 20);
        write(second, "k1", 11);

        purges(a, 1);

        assertThat(rows()).isEqualTo(Map.of("k1", 11L));
        purges(second, 1);
        assertThat(rows()).isEmpty();
    }

    /** The dry run announces {@code expected} rows, and the purge takes as many. */
    private void purges(Writer w, int expected) {
        String purge = "/api/platform/connectors/" + w.connector() + "/endpoints/" + w.endpoint() + "/purge";
        for (String url : List.of(purge + "?dryRun=true", purge)) {
            int going = given().headers(TestIdentity.tenantAndUser(TENANT)).when().post(url)
                .then().statusCode(200).extract().path("deleted");
            assertThat(going).as(url).isEqualTo(expected);
        }
    }

    /** The rows of the table a delete of the connector announces. */
    private int goingWith(Writer w) {
        List<Integer> rows = given().headers(TestIdentity.tenantAndUser(TENANT))
            .when().delete("/api/platform/connectors/" + w.connector() + "?dryRun=true")
            .then().statusCode(200).extract().path("tables.findAll { it.table == '" + table + "' }.rows");
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private void delete(Writer w) {
        given().headers(TestIdentity.tenantAndUser(TENANT)).when().delete("/api/platform/connectors/" + w.connector())
            .then().statusCode(204);
    }

    private void write(Writer w, String key, int amount) {
        HybridJsonbSpec spec = new HybridJsonbSpec(table, "$.id", List.of(
            new PromotedColumn("amount", "$.amount", SqlType.BIGINT, Optional.empty())));
        Map<String, Object> system = new HashMap<>(Map.of("_row_hash", key + "-" + amount, "_run_id", UUID.randomUUID()));
        runInTxAsSystem(utx, () -> writer.write(spec, List.of(Map.of("id", key, "amount", amount)), List.of(system),
            TENANT, w.connector(), w.endpoint()));
    }

    /** Each key the table holds, and its amount. */
    private Map<String, Long> rows() {
        Map<String, Long> held = new TreeMap<>();
        Jdbc.query(adminDs, "rows", "SELECT external_id, amount FROM " + table, ps -> {},
            rs -> held.put(rs.getString(1), rs.getLong(2)));
        return held;
    }

    private UUID connector(String name) {
        UUID id = UUID.randomUUID();
        connectors.add(id);
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + id + "', " + TENANT
            + ", 'owner-" + name + "-" + id + "', 'rest-generic')");
        return id;
    }

    private Writer endpointOf(UUID connector) {
        UUID id = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
            + id + "', '" + connector + "', " + TENANT + ", 'ep-" + id + "', '/', '{\"target\":{\"table\":\"" + table
            + "\"}}'::jsonb)");
        return new Writer(connector, id);
    }
}
