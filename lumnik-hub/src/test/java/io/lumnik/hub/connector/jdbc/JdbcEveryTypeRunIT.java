package io.lumnik.hub.connector.jdbc;

import io.agroal.api.AgroalDataSource;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2723: a run reads a PostgreSQL table whatever the types of its columns, « everything else → TEXT » ({@code jdbc.md}):
 * one {@code text[]} or {@code xml} column made the whole table unreadable. The text is the one PostgreSQL writes, and a
 * second run over the same rows changes none.
 */
@QuarkusTest
class JdbcEveryTypeRunIT {

    private static final long TENANT = 1L;

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource ds;

    /** A column, its type, its value in SQL, and the text landed (null: NULL). */
    private record Cell(String column, String type, String sql, String landed) {
        static Cell asWritten(String column, String type, String value) {
            return new Cell(column, type, "'" + value + "'::" + type, value);
        }
    }

    private static final List<Cell> CELLS = List.of(
        Cell.asWritten("tags", "text[]", "{a,\"b, c\",NULL}"),
        Cell.asWritten("numbers", "int[]", "{1,2,3}"),
        Cell.asWritten("grid", "numeric[]", "{{1.50,2},{3,4}}"),
        Cell.asWritten("shorts", "smallint[]", "{1,2}"),
        Cell.asWritten("longs", "bigint[]", "{9007199254740993,NULL}"),
        Cell.asWritten("reals", "real[]", "{1.5,0.1}"),
        Cell.asWritten("doubles", "float8[]", "{1e+30,0.1,NaN}"),
        Cell.asWritten("names", "varchar[]", "{Zoé,\"a \\\"b\\\"\",\"\"}"),
        Cell.asWritten("oids", "oid[]", "{1,2}"),
        Cell.asWritten("flags", "boolean[]", "{t,f,NULL}"),
        Cell.asWritten("raws", "bytea[]", "{\"\\\\x0102\"}"),
        Cell.asWritten("days", "date[]", "{2026-12-27,1500-01-01}"),
        Cell.asWritten("nothing_in", "text[]", "{}"),
        new Cell("no_array", "text[]", "NULL", null),
        Cell.asWritten("doc", "xml", "<a b=\"1\">é</a>"),
        new Cell("no_doc", "xml", "NULL", null),
        Cell.asWritten("js", "json", "{\"b\": 1,  \"a\": [2]}"),
        Cell.asWritten("ip", "inet", "10.0.0.1/8"),
        Cell.asWritten("mac", "macaddr", "08:00:2b:01:02:03"),
        Cell.asWritten("uid", "uuid", "0b8a4c3e-1111-4222-8333-444455556666"),
        Cell.asWritten("span", "int4range", "[1,5)"),
        Cell.asWritten("words", "tsvector", "'a' 'b'".replace("'", "''")),
        Cell.asWritten("spot", "point", "(1.5,2)"),
        Cell.asWritten("bits", "bit(3)", "101"),
        Cell.asWritten("wait_for", "interval", "1 day 02:03:04"),
        new Cell("amount", "money", "12.5::money", null),
        new Cell("raw", "bytea", "'\\x0102'::bytea", null));

    /**
     * The driver asks for its binary format once a pooled connection has run a query a few times, and writes an array's
     * text itself then ({@code {"a","b"}}): the same rows would land otherwise. {@code -1} asks for it at once.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "prepareThreshold=-1"})
    void a_run_reads_every_type_and_a_second_one_changes_nothing(String setting) throws Exception {
        String table = "src_every_type_" + System.nanoTime();
        StringBuilder columns = new StringBuilder("code bigint PRIMARY KEY");
        StringBuilder values = new StringBuilder("1");
        for (Cell c : CELLS) {
            columns.append(", ").append(c.column()).append(' ').append(c.type());
            values.append(", ").append(c.sql());
        }
        execSql(ds, "CREATE TABLE public." + table + " (" + columns + ")");
        execSql(ds, "INSERT INTO public." + table + " VALUES (" + values + ")");
        execSql(ds, "GRANT SELECT ON public." + table + " TO lumnik_app");
        UUID connector = connector(table, setting);

        assertThat(engine.runSync(connector, new RunTrigger.Manual(TENANT))).isInstanceOf(RunStatus.Completed.class);

        Map<String, String> landed = row(table);
        for (Cell c : CELLS) {
            if (c.landed() != null || c.sql().equals("NULL")) {
                assertThat(landed.get(c.column())).as("%s %s", c.column(), c.type())
                    .isEqualTo(c.landed() == null ? null : c.landed().replace("''", "'"));
            }
        }

        assertThat(engine.runSync(connector, new RunTrigger.Manual(TENANT))).isInstanceOf(RunStatus.Completed.class);
        assertThat(row(table)).as("the row, its hash included, is the same").isEqualTo(landed);
    }

    private UUID connector(String table, String setting) throws Exception {
        String url;
        try (Connection c = ds.getConnection()) {
            String own = c.getMetaData().getURL();
            url = setting.isEmpty() ? own : own + (own.contains("?") ? "&" : "?") + setting;
        }
        return runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(TENANT);
            c.setName("every-type-" + table);
            c.setTypeId("jdbc-generic");
            c.setSyncMode(new SyncMode.FullRefresh());
            c.setConfig(Map.of("url", url, "user", "lumnik_app", "password", "lumnik_app_dev_password",
                "dialect", "postgres", "table-schema", "public", "table-name", table,
                "mode", "full", "pk-columns", List.of("code"), "chunk-size", 10));
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });
    }

    /** The one row landed for {@code table}, every column as text. */
    private Map<String, String> row(String table) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM connector.t_" + table)) {
            assertThat(rs.next()).isTrue();
            Map<String, String> row = new LinkedHashMap<>();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.put(rs.getMetaData().getColumnName(i), rs.getString(i));
            assertThat(rs.next()).as("one row").isFalse();
            return row;
        }
    }
}
