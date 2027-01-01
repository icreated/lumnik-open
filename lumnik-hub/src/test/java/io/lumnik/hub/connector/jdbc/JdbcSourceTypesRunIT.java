package io.lumnik.hub.connector.jdbc;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.api.types.SyncMode;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2877: a source has types the hub's own database does not. A database of its own stands for it: one that shared the hub's
 * would share its extensions too, and hide the fault.
 */
@QuarkusTest
class JdbcSourceTypesRunIT {

    private static final long TENANT = 1L;

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource ds;
    @ConfigProperty(name = "quarkus.datasource.\"admin\".username") String admin;
    @ConfigProperty(name = "quarkus.datasource.\"admin\".password") String password;

    private final String table = "src_types_" + System.nanoTime();
    private final String database = "source_" + System.nanoTime();
    private String url;

    @BeforeEach
    void source() throws Exception {
        execSql(ds, "CREATE DATABASE " + database);
        try (Connection c = ds.getConnection()) {
            url = c.getMetaData().getURL().replaceFirst("(//[^/]+/)[^?]+", "$1" + database);
        }
        at("CREATE EXTENSION citext");
        at("CREATE TYPE etat AS ENUM ('new', 'done')");
    }

    @AfterEach
    void gone() {
        execSql(ds, "DROP DATABASE " + database + " WITH (FORCE)");
    }

    private void at(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, admin, password); Statement st = c.createStatement()) {
            for (String sql : statements) st.execute(sql);
        }
    }

    @Test
    void a_type_the_hub_does_not_have_lands_as_its_text() throws Exception {
        at("CREATE TABLE " + table + " (k int PRIMARY KEY, mail citext, price money, state etat, small money, era timestamp, day date)",
            "INSERT INTO " + table + " VALUES (1, 'A@x.fr', '$1,234.50', 'done', '$12.50', '4712-01-01 00:00 BC', '4712-01-01 BC'), "
                + "(2, NULL, NULL, NULL, NULL, '0001-01-01 12:00', '0001-01-01')");
        UUID connector = connector("full", null, "k");

        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);

        String read = "mail || ' ' || price || ' ' || state || ' ' || small";
        assertThat(landed(read, 1)).isEqualTo("A@x.fr 1234.5 done 12.5");
        assertThat(landed("(era AT TIME ZONE 'UTC')::text || ' ' || day::text", 1)).isEqualTo("4712-01-01 00:00:00 BC 4712-01-01 BC");
        assertThat(landed("(era AT TIME ZONE 'UTC')::text || ' ' || day::text", 2)).isEqualTo("0001-01-01 12:00:00 0001-01-01");
        String hash = landed("_row_hash", 1);
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(landed("_row_hash", 1)).as("read again, the row is the same").isEqualTo(hash);
    }

    /** Each was a failure of the database at each run, or worse: {@code citext} sorts one way and compares another. */
    @ParameterizedTest
    @CsvSource({"e, etat, 'new'", "b, bytea, '\\x01'", "m, citext, 'A@x.fr'", "i, inet, '10.0.0.1'", "p, money, '$5.00'"})
    void a_key_the_hub_cannot_go_on_from_is_refused_by_name(String column, String type, String value) throws Exception {
        at("CREATE TABLE " + table + " (n int, " + column + " " + type + ", PRIMARY KEY (n, " + column + "))",
            "INSERT INTO " + table + " VALUES (1, '" + value + "'::" + type + ")");
        UUID connector = connector("full", null, "n", column);

        assertThat(run(connector)).isInstanceOf(RunStatus.Failed.class);

        assertThat(error(connector)).isEqualTo("column " + column + " of public." + table + " cannot be the key or the watermark: the "
            + "hub cannot go on from a value of its type, " + type + " — read the table through a view that gives the column as text, "
            + "or declare other columns");
    }

    /** The hub's column was a date: PostgreSQL takes a timestamp for one, and drops its hour without a word. */
    @ParameterizedTest
    @CsvSource({"timestamp, 2026-01-04 23:30", "timestamptz, 2026-01-04 23:30+00", "timestamp, 2026-01-04 00:00"})
    void a_date_that_became_a_time_stops_the_run_and_names_the_column(String type, String value) throws Exception {
        at("CREATE TABLE " + table + " (k int PRIMARY KEY, signed_on date)", "INSERT INTO " + table + " VALUES (1, '2026-01-03')");
        UUID connector = connector("full", null, "k");
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        at("ALTER TABLE " + table + " ALTER signed_on TYPE " + type, "INSERT INTO " + table + " VALUES (2, '" + value + "')");

        assertThat(run(connector)).isInstanceOf(RunStatus.Failed.class);

        assertThat(error(connector)).startsWith("column signed_on of connector.t_" + table + " is a date since its first rows, and the "
            + "source now gives it with a time, which would be lost: to retype it, ");
        assertThat(landed("signed_on::text", 1)).isEqualTo("2026-01-03");
    }

    private RunStatus run(UUID connector) {
        return engine.runSync(connector, new RunTrigger.Manual(TENANT));
    }

    private String landed(String expression, int k) {
        return Jdbc.queryOne(ds, "landed", "SELECT " + expression + " FROM connector.t_" + table + " WHERE k = ?",
            ps -> ps.setInt(1, k), rs -> rs.getString(1)).orElseThrow();
    }

    private String error(UUID connector) {
        return Jdbc.queryOne(ds, "it", "SELECT error_message FROM connector.connector_run WHERE connector_id = ? "
            + "ORDER BY started_at DESC LIMIT 1", ps -> ps.setObject(1, connector), rs -> rs.getString(1)).orElse("");
    }

    private UUID connector(String mode, String watermark, String... pk) throws Exception {
        return runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(TENANT);
            c.setName(table);
            c.setTypeId("jdbc-generic");
            c.setSyncMode(new SyncMode.Incremental());
            Map<String, Object> config = new HashMap<>(Map.of("url", url, "user", admin, "password", password, "dialect",
                "postgres", "table-schema", "public", "table-name", table, "mode", mode, "pk-columns", List.of(pk)));
            if (watermark != null) config.put("watermark-column", watermark);
            c.setConfig(config);
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });
    }
}
