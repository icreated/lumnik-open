package io.lumnik.hub.connector.jdbc;

import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.testsupport.TestOutbound;
import io.lumnik.jdbc.postgresql.PostgresDialect;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A real {@code jsonb} column, read by the jdbc reader and promoted (#2120): an Odoo 16+ translated {@code name}
 * reaches the hub as a French name, with no view in the source database.
 */
@Testcontainers
class JdbcPromoteIT {

    @Container
    static PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName("s").withUsername("u").withPassword("p");

    static final HikariPoolRegistry REGISTRY = new HikariPoolRegistry(TestOutbound.ADDRESSES);

    @BeforeAll
    static void seed() throws Exception {
        try (Connection c = DriverManager.getConnection(PG.getJdbcUrl(), "u", "p");
             var st = c.createStatement()) {
            st.execute("CREATE TABLE product_template (id BIGINT PRIMARY KEY, name JSONB)");
            st.execute("INSERT INTO product_template VALUES"
                + " (1, '{\"en_US\": \"Office chair\", \"fr_FR\": \"Chaise de bureau\"}'),"
                + " (2, '{\"en_US\": \"Desk lamp\"}'),"
                + " (3, NULL)");
        }
    }

    @AfterAll
    static void evict() {
        REGISTRY.evictAll();
    }

    @Test
    void a_jsonb_name_lands_as_its_french_name_beside_the_json() {
        JdbcChunkReader reader = new JdbcChunkReader(PG.getJdbcUrl(), "u", "p", "postgres",
            "public", "product_template", null, List.of("id"),
            JdbcChunkReader.Mode.FULL, new PostgresDialect(), REGISTRY, ZoneOffset.UTC, JdbcChunkReader.DEFAULT_LOOKBACK);
        List<Map<String, Object>> read =
            ((ReadResult.HasMore<Map<String, Object>>) reader.read(10, ConnectorCursor.empty(), null)).records();

        JdbcPromote.Rows rows = JdbcPromote.apply(JdbcPromote.entries(Map.of("promote", List.of(Map.of(
                "name", "name_fr", "column", "name", "path", "$.fr_FR", "fallback", "$.en_US", "type", "text")))),
            read);

        assertThat(rows.rows()).extracting(r -> r.get("name_fr"))
            .containsExactly("Chaise de bureau", "Desk lamp", null);
        assertThat(rows.rows().getFirst().get("name").toString()).contains("\"fr_FR\"");
        assertThat(rows.unreadable()).isZero();
    }
}
