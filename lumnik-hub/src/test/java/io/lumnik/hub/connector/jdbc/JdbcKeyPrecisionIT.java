package io.lumnik.hub.connector.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.testsupport.JdbcRunDriver;
import io.lumnik.hub.testsupport.JdbcRunDriver.Drained;
import io.lumnik.hub.testsupport.JdbcRunDriver.Fixture;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2607: a jdbc key keeps exactly its precision between the run's ceiling, the row read, the persisted cursor and the
 * resume parameters. A key that loses digits on one of them is lost silently and for good: above a rounded ceiling it
 * is left out of this run, then sits behind the next cursor.
 *
 * <p>Through the engine, as a run reads (the ceiling measured by {@code runStart}, then 500-row chunks), from a
 * PostgreSQL source on the hub's own database. A {@code timestamp} key is checked here, not assumed.
 */
@QuarkusTest
class JdbcKeyPrecisionIT {

    private static final String USER = "lumnik_app";
    private static final String PASSWORD = "lumnik_app_dev_password";
    private static final ObjectMapper M = new ObjectMapper();

    @Inject JdbcRunDriver driver;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<String> made = new ArrayList<>();
    private String url;

    @BeforeEach
    void url() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            url = c.getMetaData().getURL();
        }
    }

    @AfterEach
    void drop() {
        for (String table : made) {
            execSql(adminDs, "DROP TABLE IF EXISTS public." + table);
            execSql(adminDs, "DROP TABLE IF EXISTS connector.t_" + table);
        }
        made.clear();
    }

    /** Two keys in one second, on either side of the millisecond a ceiling of the driver's java.sql.Time rounds to. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "time(6)      | 12:00:00.123             | 12:00:00.123456",
        "timetz       | 12:00:00.123+02          | 12:00:00.123456+02",
        "timestamp(6) | 2026-01-01 12:00:00.123  | 2026-01-01 12:00:00.123456",
        "timestamptz  | 2026-01-01 12:00:00.123Z | 2026-01-01 12:00:00.123456Z"})
    void two_keys_either_side_of_the_rounded_ceiling_are_both_read(String type, String below, String above)
            throws Exception {
        String table = table("k " + type + " PRIMARY KEY", "VALUES ('" + below + "'), ('" + above + "')");

        Drained run = driver.ingest(fixture(table, null));

        assertThat(run.processed()).as("the key above the rounded ceiling is read too").isEqualTo(2);
        assertThat(driver.hubCount(table)).isEqualTo(2);
    }

    /**
     * 501 keys a microsecond apart, all in one millisecond: the first chunk ends between two of them. The cut guard
     * tells them apart, the cursor resumes after the 500th, and the run ends.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {"time(6) | 12:00:00", "timetz | 12:00:00+02", "timestamp(6) | 2026-01-01 12:00:00"})
    void a_chunk_cut_inside_one_millisecond_reads_every_row_once(String type, String start) throws Exception {
        String table = table("k " + type + " PRIMARY KEY", "SELECT '" + start + "'::" + type + " + g * interval '1 microsecond'"
            + " FROM generate_series(1, 501) g");

        Drained run = driver.ingest(fixture(table, null));

        assertThat(run.processed()).as("every row, once").isEqualTo(501);
        assertThat(run.chunks()).as("the table really was cut").isGreaterThanOrEqualTo(2);
        assertThat(driver.hubCount(table)).isEqualTo(501);
    }

    /**
     * A timetz at 24:00 keeps its offset: PostgreSQL orders 24:00+02 before 23:00+01 and 22:00+00, the same instant.
     * The first chunk ends on 24:00+02; resumed at its instant, 22:00+00, the next read skipped 23:00+01. As the
     * watermark, so that the hub's own key is {@code k}: it stores a timetz as its instant (#2601).
     */
    @Test
    void a_timetz_at_24_00_resumes_at_its_own_offset() throws Exception {
        String table = table("k bigint PRIMARY KEY, w timetz", "SELECT g, '12:00:00+00'::timetz + g * interval"
            + " '1 microsecond' FROM generate_series(1, 499) g"
            + " UNION ALL VALUES (500, '24:00:00+02'::timetz), (501, '23:00:00+01'), (502, '22:00:00+00')");

        Drained run = driver.ingest(fixture(table, "w"));

        assertThat(run.processed()).as("every row, once").isEqualTo(502);
    }

    /** A watermark is the first key: 501 rows, one value each, cut after the 500th, resumed from the cursor's value. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "bigint        | 1000 + g",
        "numeric(20,6) | 123456789012.123456 + g * 0.000001",
        "real          | (g * 0.1)::real",
        "date          | '2026-01-01'::date + g",
        "time(6)      | '12:00:00'::time(6) + g * interval '1 microsecond'",
        "timestamp(6) | '2026-01-01 12:00:00'::timestamp(6) + g * interval '1 microsecond'"})
    void a_watermark_resumes_after_its_last_value(String type, String value) throws Exception {
        String table = table("k bigint PRIMARY KEY, w " + type, "SELECT g, " + value + " FROM generate_series(1, 501) g");

        Drained run = driver.ingest(fixture(table, "w"));

        assertThat(run.processed()).as("every row, once").isEqualTo(501);
    }

    /** The watermark discovery proposes for a table with no timestamp: its numeric primary key. */
    @Test
    void a_primary_key_serving_as_the_watermark_resumes_after_its_last_value() throws Exception {
        String table = table("k bigint PRIMARY KEY", "SELECT g FROM generate_series(1, 501) g");

        Drained run = driver.ingest(fixture(table, "k"));

        assertThat(run.processed()).as("every row, once").isEqualTo(501);
    }

    /**
     * A cursor written before #2607 holds the watermark as text, which PostgreSQL refused: the run failed on every
     * resume. A primary key serving as the watermark resumes from its key's typed value, the same one.
     */
    @Test
    void a_primary_key_watermark_stuck_on_a_cursor_written_before_resumes() throws Exception {
        String table = table("k bigint PRIMARY KEY", "SELECT g FROM generate_series(1, 501) g");
        ConnectorCursor before = new ConnectorCursor(M.readTree("{\"type\":\"JdbcWatermark\",\"col\":\"k\","
            + "\"value\":\"500\",\"keys\":[\"k\"],\"pk\":{\"k\":500}}"), Instant.now());

        Drained run = driver.drain(fixture(table, "k"), before);

        assertThat(run.processed()).as("the row the last run stopped at (#2717), and the one after").isEqualTo(2);
    }

    /** A cursor persisted before #2607 holds a time key to the second: it still resumes, after that second. */
    @Test
    void a_cursor_persisted_before_still_resumes() throws Exception {
        String table = table("k time(6) PRIMARY KEY", "SELECT '12:00:00'::time(6) + g * interval '1 microsecond'"
            + " FROM generate_series(0, 2) g");
        ConnectorCursor before = new ConnectorCursor(M.readTree("{\"type\":\"JdbcWatermark\",\"col\":\"\",\"keys\":[\"k\"],"
            + "\"pk\":{\"k\":\"12:00:00\"},\"pkTypes\":{\"k\":\"time\"}}"), Instant.now());

        Drained run = driver.drain(fixture(table, null), before);

        assertThat(run.processed()).as("the two keys after 12:00:00").isEqualTo(2);
    }

    /** A source table of {@code columns}, its key {@code k}, filled by {@code rows} and readable by the hub. */
    private String table(String columns, String rows) {
        String table = "kp" + System.nanoTime();
        made.add(table);
        execSql(adminDs, "CREATE TABLE public." + table + " (" + columns + ")");
        execSql(adminDs, "INSERT INTO public." + table + " " + rows);
        execSql(adminDs, "GRANT SELECT ON public." + table + " TO " + USER);
        return table;
    }

    /** A connector over {@code table}, keyed on {@code k}; {@code watermark} null is a full scan. */
    private Fixture fixture(String table, String watermark) {
        return driver.fixture(url, USER, PASSWORD, null, "public", table, "k", watermark);
    }
}
