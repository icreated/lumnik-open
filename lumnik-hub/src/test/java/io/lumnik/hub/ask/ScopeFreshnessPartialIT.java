package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which runs date the rows a connector wrote, and with what (#2343).
 *
 * <p>{@code lm ask} prints "data as of …" from what the runs of the connectors that wrote the rows read attest: a
 * {@code Completed} run its {@code source_coverage_at} (a queried source's is its start), a {@code Partial} run its own
 * when it read its source to the end (#2351), its start otherwise. Partial must count: such a run WROTE everything it
 * read and simply did not read everything there was. On a topic whose retention keeps overtaking the cursor — the very
 * condition Partial exists to report — every run ends Partial, so the dial would show a stale timestamp, or nothing,
 * while fresh rows landed on every run.
 *
 * <p>Both directions, because the rule has to keep refusing as well: a {@code Failed} run wrote nothing it can vouch
 * for, and a {@code Completed} run that saw nothing new attests nothing: neither dates anything.
 */
@QuarkusTest
class ScopeFreshnessPartialIT {

    private static final long TENANT = 1L;
    private static final String TABLE = "t_freshness_probe";
    private static final List<String> READ = List.of("connector." + TABLE);

    @Inject ScopeFreshness freshness;
    @Inject DynamicTableRegistry registry;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private UUID connectorId;

    private void execSql(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @BeforeEach
    void seedConnector() {
        execSql("DELETE FROM connector.connector_run WHERE connector_id IN "
              + "(SELECT id FROM connector.connector WHERE name LIKE 'freshness-probe-%')");
        execSql("DELETE FROM connector.dynamic_table WHERE table_name = '" + TABLE + "'");
        execSql("DELETE FROM connector.connector WHERE name LIKE 'freshness-probe-%'");
        execSql("CREATE TABLE IF NOT EXISTS connector." + TABLE + " (code text)");
        connectorId = UUID.randomUUID();
        execSql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, created_at, updated_at) "
              + "VALUES ('" + connectorId + "', " + TENANT + ", 'freshness-probe-" + System.nanoTime()
              + "', 'kafka', '{}'::jsonb, true, ARRAY[]::text[], now(), now())");
        registry.register(TENANT, TABLE, "connector", TABLE, Map.of("code", "text"), connectorId);   // its writer
    }

    @AfterEach
    void dropTheTable() {
        execSql("DELETE FROM connector.dynamic_table WHERE table_name = '" + TABLE + "'");
        execSql("DROP TABLE IF EXISTS connector." + TABLE);
    }

    /** A run started at {@code startedAt}, ended five minutes later, attesting {@code attested}. */
    private void seedRun(String status, String startedAt, String attested) {
        execSql("INSERT INTO connector.connector_run "
              + "(id, tenant_id, connector_id, status, sync_mode, started_at, ended_at, source_coverage_at, triggered_by) "
              + "VALUES ('" + UUID.randomUUID() + "', " + TENANT + ", '" + connectorId + "', '"
              + status + "', 'Incremental', '" + startedAt + "'::timestamptz, "
              + "'" + startedAt + "'::timestamptz + interval '5 minutes', "
              + (attested == null ? "NULL" : "'" + attested + "'::timestamptz") + ", 'MANUAL')");
    }

    /** A completed run of a queried source: it attests its start. */
    private void completed(String startedAt) {
        seedRun("Completed", startedAt, startedAt);
    }

    @Test
    void a_partial_run_dates_the_rows_with_its_start_because_it_landed_them() {
        seedRun("Partial", "2026-09-12 10:00:00+00", null);

        assertThat(freshness.asOf(TENANT, READ).orElseThrow().toString())
            .as("a partial run that attests nothing wrote everything it read: it read from its start")
            .startsWith("2026-09-12T10:00");
    }

    @Test
    void the_newest_landing_wins_whichever_of_the_two_it_was() {
        completed("2026-09-11 10:00:00+00");
        seedRun("Partial", "2026-09-12 10:00:00+00", null);

        assertThat(freshness.asOf(TENANT, READ).orElseThrow().toString())
            .as("the partial run is the more recent landing, so it is the answer")
            .startsWith("2026-09-12T10:00");
    }

    @Test
    void a_completed_run_is_dated_by_what_it_attests_not_by_its_end() {
        completed("2026-09-11 10:00:00+00");

        assertThat(freshness.asOf(TENANT, READ).orElseThrow().toString())
            .as("a queried source attests when it was asked")
            .startsWith("2026-09-11T10:00");
    }

    /** A newest-first walk meets a NULL first (#907): the run that attests nothing must not shadow an older one. */
    @Test
    void a_completed_run_that_saw_nothing_new_moves_no_date() {
        completed("2026-09-11 10:00:00+00");
        seedRun("Completed", "2026-09-12 10:00:00+00", null);

        assertThat(freshness.asOf(TENANT, READ).orElseThrow().toString())
            .as("a run that read nothing new attests nothing")
            .startsWith("2026-09-11T10:00");
    }

    @Test
    void a_failed_run_dates_nothing() {
        seedRun("Failed", "2026-09-12 10:00:00+00", "2026-09-12 10:00:00+00");

        assertThat(freshness.asOf(TENANT, READ))
            .as("a failed run cannot vouch for what landed — the rule must still refuse")
            .isEmpty();
    }
}
