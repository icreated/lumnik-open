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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2722: a view does not guarantee its key. One row with an empty key column was read once, stored as the position, and
 * no later run read anything: {@code Completed}, {@code IN 0}, for ever. The run fails and names the column; once the
 * view leaves the row out, the table is read again, the position stored before included.
 */
@QuarkusTest
class JdbcNullKeyRunIT {

    private static final long TENANT = 1L;

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource ds;

    private String view;
    private String watermark;

    /** Fifty rows (a, b) = (1..5, 1..10), seen through a view that hides no NULL. */
    @BeforeEach
    void source() {
        view = "v_null_key_" + System.nanoTime();
        watermark = "at";
        execSql(ds, "CREATE TABLE public." + view + "_t (a int, b int, at timestamp, label text)");
        execSql(ds, "INSERT INTO public." + view + "_t SELECT 1 + (g - 1) / 10, 1 + (g - 1) % 10, "
            + "timestamp '2026-12-01' + g * interval '1 hour', 'r' || g FROM generate_series(1, 50) g");
        execSql(ds, "CREATE VIEW public." + view + " AS SELECT a, b, at, label, (a - 1) * 10 + b AS code "
            + "FROM public." + view + "_t");
        execSql(ds, "GRANT SELECT ON public." + view + " TO lumnik_app");
    }

    private void row(String a, String b) {
        execSql(ds, "INSERT INTO public." + view + "_t VALUES (" + a + ", " + b + ", timestamp '2026-12-01 05:30', 'x')");
    }

    private UUID connector(String mode, int chunk, String... pk) throws Exception {
        String url;
        try (Connection c = ds.getConnection()) {
            url = c.getMetaData().getURL();
        }
        return runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(TENANT);
            c.setName(view);
            c.setTypeId("jdbc-generic");
            c.setSyncMode(new SyncMode.Incremental());
            Map<String, Object> config = new HashMap<>(Map.of("url", url, "user", "lumnik_app", "password",
                "lumnik_app_dev_password", "dialect", "postgres", "table-schema", "public", "table-name", view,
                "mode", mode, "pk-columns", List.of(pk), "chunk-size", chunk));
            if (mode.equals("watermark")) config.put("watermark-column", watermark);
            c.setConfig(config);
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });
    }

    /** #2873: a password the source refuses: the run says so, and names no user. */
    @Test
    void a_refused_password_is_said_by_the_run() throws Exception {
        UUID connector = connector("full", 500, "code");
        execSql(ds, "UPDATE connector.connector SET config = jsonb_set(config, '{user}', '\"ghost_2873\"') WHERE id = '"
            + connector + "'");

        assertThat(run(connector)).isInstanceOf(RunStatus.Failed.class);

        assertThat(error(connector)).isEqualTo("could not open public." + view + " (SQLSTATE 28P01): the source refused the "
            + "user or the password");
    }

    private RunStatus run(UUID connector) {
        return engine.runSync(connector, new RunTrigger.Manual(TENANT));
    }

    private long landed() {
        return scalar(ds, "SELECT count(*) FROM connector.t_" + view);
    }

    private String error(UUID connector) {
        return Jdbc.queryOne(ds, "it", "SELECT error_message FROM connector.connector_run WHERE connector_id = ? "
            + "ORDER BY started_at DESC LIMIT 1", ps -> ps.setObject(1, connector), rs -> rs.getString(1)).orElse("");
    }

    /** Alone, first or second of a composite key, in the greatest group or before it; read in one chunk or cut. */
    @ParameterizedTest
    @CsvSource({
        "full, NULL, 3, code, code, 500", "full, NULL, 3, code, code, 7",
        "full, NULL, 3, a+b, a, 500", "full, NULL, 3, a+b, a, 7",
        "full, 5, NULL, a+b, b, 500", "full, 1, NULL, a+b, b, 500", "full, 1, NULL, a+b, b, 7", "full, 1, NULL, a+b, b, 9",
        "watermark, NULL, 3, code, code, 500", "watermark, 1, NULL, a+b, b, 7"})
    void a_first_run_over_an_empty_key_fails_and_names_the_column(String mode, String a, String b, String pk,
                                                                 String named, int chunk) throws Exception {
        row(a, b);
        UUID connector = connector(mode, chunk, pk.split("\\+"));

        assertThat(run(connector)).isInstanceOf(RunStatus.Failed.class);

        assertThat(error(connector)).contains("pk_columns").contains("(" + named + ")").contains("public." + view)
            .contains("NULL");
    }

    /** It came after a good run: the next one says so, and the one after the view is corrected reads everything. */
    @ParameterizedTest
    @CsvSource({"full, NULL, 3, code", "full, 5, NULL, a+b", "watermark, NULL, 3, code"})
    void a_key_emptied_later_fails_the_next_run_until_the_view_is_corrected(String mode, String a, String b, String pk)
        throws Exception {
        UUID connector = connector(mode, 500, pk.split("\\+"));
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(landed()).isEqualTo(50);

        execSql(ds, "INSERT INTO public." + view + "_t VALUES (" + a + ", " + b + ", timestamp '2026-12-20', 'x')");
        assertThat(run(connector)).isInstanceOf(RunStatus.Failed.class);
        assertThat(error(connector)).contains("pk_columns");

        execSql(ds, "DELETE FROM public." + view + "_t WHERE label = 'x'");
        execSql(ds, "INSERT INTO public." + view + "_t VALUES (6, 1, timestamp '2026-12-21', 'new')");
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(landed()).isEqualTo(51);
    }

    /** The position an earlier hub stored on the empty key selects nothing, ever: it is not one, the table restarts. */
    @Test
    void a_position_stored_on_an_empty_key_is_not_resumed_from() throws Exception {
        UUID connector = connector("full", 500, "code");
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        int moved = Jdbc.update(ds, "it", "UPDATE connector.connector_cursor SET cursor_value = jsonb_set(cursor_value, "
            + "'{pk,code}', 'null') WHERE connector_id = ?", ps -> ps.setObject(1, connector));
        assertThat(moved).isEqualTo(1);
        execSql(ds, "INSERT INTO public." + view + "_t VALUES (6, 1, timestamp '2026-12-21', 'new')");

        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);

        assertThat(landed()).isEqualTo(51);
    }

    /** The key changed by the manifest: the table is read from the start, and an empty key is looked for again. */
    @Test
    void a_read_restarted_by_another_key_looks_for_empty_ones_again() throws Exception {
        row("1", "NULL");
        UUID connector = connector("full", 7, "code");
        execSql(ds, "UPDATE public." + view + "_t SET b = 99 WHERE label = 'x'");
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        execSql(ds, "UPDATE public." + view + "_t SET b = NULL WHERE label = 'x'");
        assertThat(Jdbc.update(ds, "it", "UPDATE connector.connector_endpoint SET config = jsonb_set(config, "
            + "'{pk_columns}', '[\"a\", \"b\"]') WHERE connector_id = ?", ps -> ps.setObject(1, connector))).isEqualTo(1);

        assertThat(run(connector)).isInstanceOf(RunStatus.Failed.class);

        assertThat(error(connector)).contains("pk_columns (b) is NULL");
    }

    /** Infinity in the key is a value like another: paged past, stored, and gone on from by the next run. */
    @ParameterizedTest
    @CsvSource({"timestamp", "timestamptz", "date"})
    void an_infinite_time_in_the_key_is_paged_past(String type) throws Exception {
        validUntil(type);
        UUID connector = connector("full", 1, "code", "until");
        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(landed()).isEqualTo(3);

        execSql(ds, "INSERT INTO public." + view + " VALUES (2, 'infinity')");
        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);

        assertThat(landed()).isEqualTo(4);
    }

    /** Nothing comes after an infinite watermark: stored, it would silence every later run. Said by name. */
    @ParameterizedTest
    @CsvSource({"timestamp", "timestamptz", "date"})
    void an_infinite_watermark_fails_the_run_and_names_the_column(String type) throws Exception {
        validUntil(type);
        UUID connector = untilWatermark();

        assertThat(run(connector)).isInstanceOf(RunStatus.Failed.class);
        assertThat(error(connector)).contains("watermark_column until is infinity").contains("public." + view);

        execSql(ds, "DELETE FROM public." + view + " WHERE until = 'infinity'");
        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(run(connector)).as("a second run starts before -infinity's neighbours").isInstanceOf(RunStatus.Completed.class);
        execSql(ds, "DELETE FROM public." + view + " WHERE until <> '-infinity'");
        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);
    }

    /** The source where -infinity is all there is: a position like another. */
    @Test
    void a_watermark_of_minus_infinity_alone_is_gone_on_from() throws Exception {
        validUntil("timestamp");
        execSql(ds, "DELETE FROM public." + view + " WHERE until <> '-infinity'");
        UUID connector = untilWatermark();
        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);

        execSql(ds, "INSERT INTO public." + view + " VALUES (5, '2026-12-05')");
        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);

        assertThat(landed()).isEqualTo(2);
        assertThat(Jdbc.queryOne(ds, "it", "SELECT cursor_value->>'mark' FROM connector.connector_cursor "
            + "WHERE connector_id = ?", ps -> ps.setObject(1, connector), rs -> rs.getString(1)))
            .as("the mark moves on with the rows").hasValueSatisfying(mark -> assertThat(mark).startsWith("2026-12-05"));
    }

    /** The days {@code infinity} and {@code -infinity} fall on in the driver are real days too: gone on from, not started again. */
    @ParameterizedTest
    @CsvSource({"watermark, 500", "watermark, 1", "full, 500", "full, 1"})
    @Timeout(60)   // read as infinity, such a day started the table again at every chunk: the run never ended
    void a_real_date_infinity_falls_on_is_a_position_like_another(String mode, int chunk) throws Exception {
        for (String day : List.of("8994-08-16", "8994-08-17", "9055-12-02", "9055-12-03")) {
            validUntil("date");
            execSql(ds, "DELETE FROM public." + view + " WHERE until IN ('infinity', '-infinity')");
            execSql(ds, "INSERT INTO public." + view + " VALUES (1, '" + day + "')");
            watermark = "until";
            UUID connector = connector(mode, chunk, "code", "until");
            assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);

            execSql(ds, "INSERT INTO public." + view + " VALUES (1, date '" + day + "' + 1), (1, date '" + day + "' + 400)");
            assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);

            assertThat(landed()).as(day).isEqualTo(4);
            assertThat(read(connector)).as("the first row, of 2026, is not read again after " + day)
                .isEqualTo(mode.equals("full") ? 2 : 3);   // a watermark reads its last day again
            source();
        }
    }

    /**
     * What an earlier hub stored for {@code infinity} and {@code -infinity}: a date's text is also a real day's, and does not
     * say which. The table is read again from the start, once: the position stored then says it.
     */
    @ParameterizedTest
    @CsvSource({"watermark, date, 8994-08-16", "watermark, date, 8994-08-17", "watermark, date, 9055-12-02",
        "watermark, date, 9055-12-03", "watermark, timestamp, 292278994-08-17 00:00:00.0", "full, date, 8994-08-17",
        "full, date, 9055-12-03"})
    void a_position_an_earlier_hub_stored_on_infinity_is_read_again_from_the_start_once(String mode, String type, String stored)
        throws Exception {
        validUntil(type);
        execSql(ds, "DELETE FROM public." + view + " WHERE until = 'infinity'");
        watermark = "until";
        UUID connector = connector(mode, 500, "code", "until");
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(Jdbc.update(ds, "it", "UPDATE connector.connector_cursor SET cursor_value = cursor_value || jsonb_build_object("
            + "'pk', jsonb_build_object('code', 1, 'until', ?::text), 'pkTypes', jsonb_build_object('until', ?::text)) || "
            + "CASE WHEN jsonb_exists(cursor_value, 'value') THEN jsonb_build_object('value', ?::text, 'valueType', ?::text, 'mark', ?::text, "
            + "'markType', ?::text) ELSE '{}' END WHERE connector_id = ?", ps -> {
                for (int i = 1; i < 6; i += 2) {
                    ps.setString(i, stored);
                    ps.setString(i + 1, type);
                }
                ps.setObject(7, connector);
            })).isEqualTo(1);
        execSql(ds, "INSERT INTO public." + view + " VALUES (1, '2026-12-07')");

        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(landed()).isEqualTo(3);
        assertThat(read(connector)).as("from the start").isEqualTo(3);

        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);
        assertThat(read(connector)).as("once").isLessThan(3);
    }

    /** The rows the last run read. */
    private long read(UUID connector) {
        return Jdbc.queryOne(ds, "it", "SELECT records_in FROM connector.connector_run WHERE connector_id = ? "
            + "ORDER BY started_at DESC LIMIT 1", ps -> ps.setObject(1, connector), rs -> rs.getLong(1)).orElseThrow();
    }

    private UUID untilWatermark() throws Exception {
        watermark = "until";
        return connector("watermark", 500, "code", "until");
    }

    /** (1, -infinity), (1, 2026-12-01), (1, infinity). */
    private void validUntil(String type) {
        execSql(ds, "DROP VIEW public." + view);
        execSql(ds, "CREATE TABLE public." + view + " (code int, until " + type + ", PRIMARY KEY (code, until))");
        execSql(ds, "INSERT INTO public." + view + " VALUES (1, '-infinity'), (1, '2026-12-01'), (1, 'infinity')");
        execSql(ds, "GRANT SELECT ON public." + view + " TO lumnik_app");
    }

    /** #2722: « valid until » {@code infinity} lands as itself in each of the three types, and a second run changes nothing. */
    @Test
    void an_infinite_time_lands_as_itself() throws Exception {
        execSql(ds, "DROP VIEW public." + view);
        execSql(ds, "CREATE TABLE public." + view + " (code int PRIMARY KEY, ts timestamp, tz timestamptz, d date)");
        execSql(ds, "INSERT INTO public." + view + " VALUES (1, 'infinity', 'infinity', 'infinity'), "
            + "(2, '-infinity', '-infinity', '-infinity'), (3, '2026-12-01 10:00', '2026-12-01 10:00Z', '2026-12-01')");
        execSql(ds, "GRANT SELECT ON public." + view + " TO lumnik_app");
        UUID connector = connector("full", 500, "code");

        assertThat(run(connector)).as(error(connector)).isInstanceOf(RunStatus.Completed.class);

        List<String> rows = Jdbc.query(ds, "it", "SELECT ts::text, tz::text, d::text, _row_hash FROM connector.t_" + view
            + " WHERE code < 3 ORDER BY code", ps -> { }, rs -> rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3)
            + " " + rs.getString(4));
        assertThat(rows).satisfiesExactly(r -> assertThat(r).startsWith("infinity infinity infinity "),
            r -> assertThat(r).startsWith("-infinity -infinity -infinity "));
    }
}
