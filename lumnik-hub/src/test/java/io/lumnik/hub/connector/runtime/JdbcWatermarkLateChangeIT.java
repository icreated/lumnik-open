package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.testsupport.JvmZone;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2717: a change that moved the watermark reaches the hub though the last run had already read that value, or one past
 * it: a change stamped with the very value the run stopped at, or a transaction that committed after the run passed.
 */
@QuarkusTest
class JdbcWatermarkLateChangeIT {

    private static final String DB_USER = "lumnik_app";
    private static final String DB_PASSWORD = "lumnik_app_dev_password";

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject UserTransaction utx;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private String url;
    private String table;

    @BeforeEach
    void name() throws Exception {
        try (Connection c = adminDs.getConnection()) { url = c.getMetaData().getURL(); }
        table = "late_" + Long.toHexString(System.nanoTime());
    }

    private void sql(String... statements) {
        for (String statement : statements) execSql(adminDs, statement);
    }

    private void source(String watermarkType) {
        sql("CREATE TABLE public." + table + " (k bigint PRIMARY KEY, upd " + watermarkType + ", label text)",
            "GRANT SELECT ON public." + table + " TO " + DB_USER);
    }

    private void put(long k, String upd, String label) {
        sql("INSERT INTO public." + table + " VALUES (" + k + ", '" + upd + "', '" + label + "') "
            + "ON CONFLICT (k) DO UPDATE SET upd = excluded.upd, label = excluded.label");
    }

    private UUID connector(String lookback) {
        return TenantContext.callAsSystem(() -> {
            try {
                utx.begin();
                Connector c = new Connector();
                c.setTenantId(1L);
                c.setName("jdbc-" + table);
                c.setTypeId("jdbc-generic");
                c.setConfig(Map.of("url", url, "user", DB_USER, "password", DB_PASSWORD, "dialect", "postgres"));
                connectors.persist(c);
                connectors.flush();
                ConnectorEndpoint ep = new ConnectorEndpoint();
                ep.setTenantId(1L);
                ep.setConnectorId(c.getId());
                ep.setName(table);
                ep.setMethod("GET");
                ep.setPath("/" + table);
                ep.setEnabled(true);
                Map<String, Object> config = new HashMap<>(Map.of("schema", "public", "name", table,
                    "mode", "watermark", "watermark_column", "upd", "pk_columns", List.of("k")));
                if (lookback != null) config.put("lookback", lookback);
                ep.setConfig(config);
                endpoints.persist(ep);
                utx.commit();
                return c.getId();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private void run(UUID id) {
        assertThat(engine.runSync(id, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
    }

    private List<String> hub() {
        return strings("SELECT k || '=' || label FROM connector.t_" + table + " WHERE tenant_id = 1 ORDER BY k");
    }

    private List<String> strings(String query) {
        return Jdbc.query(adminDs, "JdbcWatermarkLateChangeIT", query, _ -> {}, rs -> rs.getString(1));
    }

    /** The stored position as it would stand had the hub first seen its watermark {@code ago}. */
    private void seen(UUID id, String ago) {
        sql("UPDATE connector.connector_cursor SET cursor_value = jsonb_set(cursor_value, '{since}', "
            + "to_jsonb(to_char((now() - interval '" + ago + "') AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'))) "
            + "WHERE endpoint_id IN (SELECT id FROM connector.connector_endpoint WHERE connector_id = '" + id + "')");
    }

    /** records_in of each run, oldest first. */
    private List<String> read(UUID id) {
        return strings("SELECT records_in FROM connector.connector_run WHERE connector_id = '" + id + "' ORDER BY started_at");
    }

    /** #2877: 02:30 is an hour New York skips that night: read there as 03:30, it left out what changed at 02:45. */
    @Test
    void a_hub_started_again_in_another_zone_goes_on_from_the_same_time() throws Exception {
        source("timestamp");
        put(1, "2026-03-08 02:30", "a");
        UUID id = connector("0s");
        JvmZone.inZone("UTC", () -> run(id));
        put(2, "2026-03-08 02:45", "b");

        JvmZone.inZone("America/New_York", () -> run(id));

        assertThat(hub()).containsExactly("1=a", "2=b");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "date,           2026-01-09,             2026-01-10",
        "timestamp(0),   2026-01-10 08:00:00,    2026-01-10 08:00:05",
        "timestamptz,    2026-01-10 08:00:00+00, 2026-01-10 08:00:05.123456+00",
        "bigint,         41,                     42",
        "'numeric(12,3)', 41.5,                  42.125",
    })
    void a_change_stamped_with_the_value_the_run_stopped_at_arrives(String type, String before, String last) {
        source(type);
        put(1, before, "a");
        put(2, last, "b");
        put(3, last, "c");
        UUID id = connector(null);
        run(id);

        put(2, last, "b2");      // the same day, the same second, below the key the run stopped at
        put(4, last, "d");
        run(id);

        assertThat(hub()).containsExactly("1=a", "2=b2", "3=c", "4=d");
    }

    /** Session A stamps its row, session B stamps a later one and commits, a run passes, then A commits. No sleep. */
    @Test
    void a_transaction_that_commits_after_the_run_passed_arrives() throws Exception {
        source("timestamptz");
        put(2, "2026-01-10 08:00:00+00", "v1");
        put(4, "2026-01-10 08:00:00+00", "v1");
        UUID id = connector(null);
        run(id);
        try (Connection late = adminDs.getConnection(); Statement st = late.createStatement()) {
            late.setAutoCommit(false);
            st.execute("UPDATE public." + table + " SET upd = '2026-01-10 09:00:00+00', label = 'late' WHERE k = 2");
            put(4, "2026-01-10 09:00:09+00", "v2");
            run(id);
            assertThat(hub()).containsExactly("2=v1", "4=v2");
            late.commit();
            late.setAutoCommit(true);
        }

        run(id);

        assertThat(hub()).containsExactly("2=late", "4=v2");
    }

    /**
     * A quiet table reads its last rows again while a late change may still arrive, once more after that, then no more.
     * The engine fails a run whose stored position does not move: this one's does.
     */
    @Test
    void a_quiet_table_reads_its_last_rows_again_until_nothing_older_can_arrive() {
        source("timestamptz");
        for (int k = 1; k <= 3; k++) put(k, "2026-01-10 08:00:07+00", "v");
        put(9, "2026-01-01 08:00:00+00", "old");
        UUID id = connector(null);
        run(id);
        String written = "SELECT id || _row_hash || _run_id || _ingested_at FROM connector.t_" + table + " ORDER BY k";
        List<String> before = strings(written);

        run(id);
        run(id);
        seen(id, "11 minutes");
        run(id);
        run(id);

        assertThat(read(id)).containsExactly("4", "3", "3", "3", "0");
        assertThat(strings(written)).as("no row rewritten").isEqualTo(before);

        put(5, "2026-01-10 08:00:08+00", "new");
        run(id);
        run(id);
        assertThat(read(id)).as("a new change opens the margin again").endsWith("0", "1", "4");
    }

    /** A bulk load stamps every row with one day: read again until that day cannot be stamped any more, then no more. */
    @Test
    void a_day_shared_by_more_rows_than_a_chunk_stops_being_read_again() {
        source("date");
        sql("INSERT INTO public." + table + " SELECT g, '2026-01-10', 'v' FROM generate_series(1, 1200) g");
        UUID id = connector(null);
        run(id);

        run(id);
        seen(id, "23 hours");
        run(id);
        seen(id, "26 hours");
        run(id);
        run(id);

        assertThat(read(id)).containsExactly("1200", "1200", "1200", "1200", "0");
        assertThat(hub()).hasSize(1200);
    }

    /** A day, as a date or as a timestamp at midnight: a change of the day before, saved after midnight, arrives. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"date", "timestamp"})
    void a_change_of_the_day_before_saved_late_arrives(String type) {
        source(type);
        put(1, "2026-01-08", "a");
        put(2, "2026-01-10", "b");
        UUID id = connector(null);
        run(id);
        put(3, "2026-01-09", "late");

        run(id);

        assertThat(hub()).containsExactly("1=a", "2=b", "3=late");
        assertThat(read(id)).as("the 8th is not read again").containsExactly("2", "2");
    }

    /**
     * A load cut among rows sharing one number goes on from where it stopped: a number never settles, and starting the
     * group again each time would never get past it.
     */
    @Test
    void a_load_cut_among_rows_sharing_a_number_goes_on_from_there() {
        source("bigint");
        sql("INSERT INTO public." + table + " SELECT g, 1, 'v' FROM generate_series(1, 1200) g");
        UUID id = connector(null);
        run(id);
        sql("UPDATE connector.connector_cursor SET cursor_value = "
            + "jsonb_set(jsonb_set(cursor_value, '{pk,k}', '1000'), '{ended}', 'false') "
            + "WHERE endpoint_id IN (SELECT id FROM connector.connector_endpoint WHERE connector_id = '" + id + "')");

        run(id);
        run(id);

        assertThat(read(id)).as("the 200 left, then the last number again").containsExactly("1200", "200", "1200");
    }

    /** Midnight in Paris is 23:00 on a hub in UTC: a day all the same, read again until it is over. */
    @Test
    void a_day_rounded_in_the_sources_zone_stays_open_until_it_ends() {
        source("timestamptz");
        put(1, "2026-01-10 00:00:00+01", "a");
        put(2, "2026-01-10 00:00:00+01", "b");
        UUID id = connector(null);
        run(id);
        seen(id, "6 hours");
        run(id);
        put(1, "2026-01-10 00:00:00+01", "a2");

        run(id);

        assertThat(hub()).containsExactly("1=a2", "2=b");
    }

    /** The manifest applied again with another {@code lookback}: the stored position stays. */
    private void applyLookback(UUID id, String lookback) {
        TenantContext.runAsSystem(() -> {
            try {
                utx.begin();
                ConnectorEndpoint ep = endpoints.find("connectorId", id).firstResult();
                Map<String, Object> config = new HashMap<>(ep.getConfig());
                config.put("lookback", lookback);
                ep.setConfig(config);
                utx.commit();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /**
     * #2757 review: a longer margin opens a closed window again. The row saved late carries a date an hour before the
     * last one: no new maximum, no reset of the position.
     */
    @ParameterizedTest(name = "{0} then {1}")
    @CsvSource({"10m, 2h", "0s, 2h"})
    void a_longer_lookback_opens_a_closed_window_again(String before, String after) {
        source("timestamptz");
        put(1, "2026-01-10 07:00:07+00", "a");
        put(2, "2026-01-10 08:00:07+00", "b");
        UUID id = connector(before);
        run(id);
        seen(id, "3 hours");
        run(id);
        run(id);
        assertThat(read(id)).as("closed").endsWith("0");
        put(3, "2026-01-10 07:00:08+00", "late");
        run(id);
        assertThat(hub()).as("out of the margin it was closed with").containsExactly("1=a", "2=b");

        applyLookback(id, after);
        run(id);

        assertThat(hub()).containsExactly("1=a", "2=b", "3=late");
        run(id);
        assertThat(read(id)).as("read once more with the longer margin, then closed again").endsWith("0", "3", "0");
    }

    @Test
    void a_shorter_lookback_leaves_a_closed_window_closed() {
        source("timestamptz");
        put(1, "2026-01-10 08:00:07+00", "a");
        UUID id = connector("2h");
        run(id);
        seen(id, "3 hours");
        run(id);

        applyLookback(id, "10m");
        run(id);

        assertThat(read(id)).containsExactly("1", "1", "0");
    }

    /** A run stopped on its way back up to the mark: the next one starts from the same place, not from further back. */
    @Test
    void a_run_stopped_below_the_mark_does_not_move_the_start_back() {
        source("timestamptz");
        put(1, "2026-01-10 07:46:07+00", "a");
        put(2, "2026-01-10 07:55:07+00", "b");
        put(3, "2026-01-10 08:00:07+00", "c");
        UUID id = connector(null);
        run(id);
        sql("UPDATE connector.connector_cursor SET cursor_value = jsonb_set(jsonb_set(cursor_value, '{value}', "
            + "to_jsonb(replace(cursor_value->>'value', '08:00:07', '07:55:07'))), '{pk,k}', '2') "
            + "WHERE endpoint_id IN (SELECT id FROM connector.connector_endpoint WHERE connector_id = '" + id + "')");

        run(id);

        assertThat(read(id)).as("from 7:50, ten minutes before the mark").containsExactly("3", "2");
    }

    @Test
    void a_row_deleted_then_inserted_again_with_the_same_stamp_arrives() {
        source("date");
        put(1, "2026-01-10", "a");
        put(2, "2026-01-10", "b");
        UUID id = connector(null);
        run(id);
        sql("DELETE FROM public." + table + " WHERE k = 1");
        put(1, "2026-01-10", "again");

        run(id);

        assertThat(hub()).containsExactly("1=again", "2=b");
    }

    @Test
    void a_lookback_of_zero_reads_past_the_last_row_only() {
        source("timestamptz");
        put(1, "2026-01-10 08:00:00+00", "v");
        UUID id = connector("0s");
        run(id);

        run(id);

        assertThat(read(id)).containsExactly("1", "0");
    }

    @Test
    void a_declared_lookback_reads_that_far_back() {
        source("timestamptz");
        put(1, "2026-01-10 05:00:07+00", "too old");
        put(2, "2026-01-10 07:00:07+00", "in the window");
        put(3, "2026-01-10 08:00:07+00", "last");
        UUID id = connector("2h");
        run(id);

        run(id);

        assertThat(read(id)).containsExactly("3", "2");
    }
}
