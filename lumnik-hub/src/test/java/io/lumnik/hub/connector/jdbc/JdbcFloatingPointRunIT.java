package io.lumnik.hub.connector.jdbc;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.api.types.SyncMode;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.MultiTargetWriter;
import io.lumnik.hub.connector.mapping.writer.RowHasher;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/** #2831: a {@code real} or {@code double precision} of a source lands with the digits the source shows. */
@QuarkusTest
class JdbcFloatingPointRunIT {

    private static final long TENANT = 1L;

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject RowHasher hasher;
    @Inject MultiTargetWriter writer;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource ds;

    @Test
    void a_real_and_a_double_precision_land_as_the_source_shows_them() throws Exception {
        String table = source("code bigint PRIMARY KEY, r real, d double precision",
            "(1, 19999.99, 12345678901234.56), (2, 1234567.5, 9007199254740991), (3, 'NaN', '-Infinity'), (4, 20000, 1e20)");

        run(connector(table, "code"));

        assertThat(landed(table, "code || '|' || r || '|' || d", "code"))
            .isEqualTo("1|19999.99|12345678901234.56,2|1234567.5|9007199254740991,3|NaN|-Infinity,4|20000|100000000000000000000");
    }

    /** Two keys that differ past the sixth digit are two rows. */
    @Test
    void two_real_keys_do_not_merge() throws Exception {
        String table = source("code real PRIMARY KEY, v text", "(1234567, 'a'), (1234568, 'b')");

        run(connector(table, "code"));

        assertThat(landed(table, "code || '|' || v", "code")).isEqualTo("1234567|a,1234568|b");
    }

    /**
     * A row an earlier release landed rounded is put right when the table is read again; a row it landed right is not
     * written. What it landed is PostgreSQL's own cast of the source: 6 or 15 digits, which a subnormal does not have —
     * {@code 1.4e-45} landed as {@code 1.4013e-45}.
     */
    @Test
    void a_row_landed_rounded_is_put_right_by_the_next_read_of_the_table() throws Exception {
        Map<Long, List<Object>> rows = new TreeMap<>(Map.of(1L, List.of(19999.99f, 12345678901234.56d), 2L, List.of(1.5f, 0.1d),
            3L, List.of(Float.MIN_VALUE, 0.5d), 4L, List.of(0f, Double.MIN_VALUE)));
        String table = source("code bigint PRIMARY KEY, r real, d double precision", rows.entrySet().stream()
            .map(e -> "(" + e.getKey() + ", '" + e.getValue().get(0) + "', '" + e.getValue().get(1) + "')").collect(Collectors.joining(", ")));
        UUID connector = connector(table, "code");
        run(connector);
        for (var row : rows.entrySet()) {
            execSql(ds, "UPDATE connector.t_" + table + " t SET r = s.r::numeric, d = s.d::numeric, _row_hash = '"
                + hasher.hash(Map.of("code", row.getKey(), "r", row.getValue().get(0), "d", row.getValue().get(1)))
                + "' FROM public." + table + " s WHERE s.code = t.code AND t.code = " + row.getKey());
        }
        // the value as the driver hands it: of a subnormal PostgreSQL writes one digit, 1e-45, and Java two
        String asRead = " FROM connector.t_" + table + " t JOIN (VALUES " + rows.entrySet().stream().map(e -> "(" + e.getKey() + ", "
            + new BigDecimal(e.getValue().get(0).toString()).toPlainString() + ", "
            + new BigDecimal(e.getValue().get(1).toString()).toPlainString() + ")").collect(Collectors.joining(", ")) + ") s (code, r, d) USING (code)";
        assertThat(text("SELECT string_agg(t.code::text, ',' ORDER BY t.code)" + asRead + " WHERE t.r <> s.r OR t.d <> s.d"))
            .as("landed rounded").isEqualTo("1,3,4");
        String untouched = text("SELECT _run_id FROM connector.t_" + table + " WHERE code = 2");

        readAgain(connector);

        assertThat(text("SELECT count(*)::text" + asRead + " WHERE t.r = s.r AND t.d = s.d")).isEqualTo("4");
        assertThat(text("SELECT _run_id FROM connector.t_" + table + " WHERE code = 2")).isEqualTo(untouched);
    }

    /**
     * The key itself was rounded: the row under its true key is another row. It lands beside the old one, and the run
     * does not fail on the hash the two would share.
     */
    @Test
    void a_row_whose_key_landed_rounded_lands_under_its_true_key() throws Exception {
        String table = source("code real PRIMARY KEY, v text", "(1234567, 'a')");
        UUID connector = connector(table, "code");
        run(connector);
        execSql(ds, "UPDATE connector.t_" + table + " SET code = 1234570, _row_hash = '"
            + hasher.hash(Map.of("code", 1234567f, "v", "a")) + "'");

        readAgain(connector);

        assertThat(landed(table, "code", "code")).isEqualTo("1234567,1234570");
    }

    /** A drop folder's or a topic's table has no key: a row read again after the upgrade must not land a second time. */
    @Test
    void a_table_without_a_key_keeps_the_hash_its_rows_were_stored_with() {
        String table = "t_float_keyless_" + System.nanoTime();
        MappingTarget target = new MappingTarget(null, new MappingTarget.Table("connector", table, true,
            MappingTarget.OnConflict.SKIP, List.of()), null, null);
        Map<String, Object> row = Map.of("lat", 48.858222222222224d);

        writer.write(target, List.of(row), TENANT, UUID.randomUUID(), "csv:float", 1, "csv:float", null, List.of());

        assertThat(text("SELECT lat || '|' || _row_hash FROM connector." + table))
            .isEqualTo("48.858222222222224|" + hasher.hash(row));
    }

    private String source(String columns, String rows) throws Exception {
        String table = "src_float_" + System.nanoTime();
        execSql(ds, "CREATE TABLE public." + table + " (" + columns + ")");
        execSql(ds, "INSERT INTO public." + table + " VALUES " + rows);
        execSql(ds, "GRANT SELECT ON public." + table + " TO lumnik_app");
        return table;
    }

    private void run(UUID connector) {
        assertThat(engine.runSync(connector, new RunTrigger.Manual(TENANT))).isInstanceOf(RunStatus.Completed.class);
    }

    /** What {@code lm endpoint reset-cursor} then a run do. */
    private void readAgain(UUID connector) throws Exception {
        execSql(ds, "DELETE FROM connector.connector_cursor WHERE connector_id = '" + connector + "'");
        run(connector);
    }

    private String landed(String table, String row, String order) throws Exception {
        return text("SELECT string_agg((" + row + ")::text, ',' ORDER BY " + order + ") FROM connector.t_" + table);
    }

    private String text(String sql) {
        return Jdbc.queryOne(ds, "JdbcFloatingPointRunIT.text", sql, _ -> { }, rs -> rs.getString(1)).orElse(null);
    }

    private UUID connector(String table, String key) throws Exception {
        return runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(TENANT);
            c.setName("float-" + table);
            c.setTypeId("jdbc-generic");
            c.setSyncMode(new SyncMode.FullRefresh());
            c.setConfig(Map.of("url", ds.getConfiguration().connectionPoolConfiguration().connectionFactoryConfiguration().jdbcUrl(),
                "user", "lumnik_app", "password", "lumnik_app_dev_password",
                "dialect", "postgres", "table-schema", "public", "table-name", table,
                "mode", "full", "pk-columns", List.of(key), "chunk-size", 10));
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });
    }
}
