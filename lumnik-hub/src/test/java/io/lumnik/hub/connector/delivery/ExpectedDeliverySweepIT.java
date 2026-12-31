package io.lumnik.hub.connector.delivery;

import io.lumnik.hub.testsupport.TenantPause;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/** #2274: the sweep replays an endpoint's runs and opens one decision.freshness per streak. */
@QuarkusTest
class ExpectedDeliverySweepIT {

    private static final Instant NOW = Instant.parse("2026-12-04T00:00:00Z");

    @Inject ExpectedDeliverySweep sweep;
    @Inject DeliveryJudgment judgment;
    @Inject @DataSource("admin") AgroalDataSource admin;
    @Inject ObjectMapper json;

    private String name;
    private UUID connector;
    private UUID endpoint;

    @BeforeEach
    void apply() {
        observedSinceMonday("{ every: day, by: '07:00' }");
    }

    /** A connector applied with {@code expects}, its endpoint observed since Monday morning. */
    private void observedSinceMonday(String expects) {
        name = "erp-%d".formatted(System.nanoTime());
        connector = applyExpecting(expects);
        endpoint = Jdbc.queryOne(admin, "it", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        // observed since Monday morning: Monday judged, nothing credited
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET baseline_at = '2026-11-30T06:00Z', "
            + "last_judged = '2026-11-30T07:00Z', replayed_started_at = NULL, replayed_id = NULL, consumed_at = NULL "
            + "WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint));
    }

    private UUID applyExpecting(String expects) {
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: %s
              connector_type: csv-file
              tenant: 1
              scopes: [finance]
            spec:
              transport:
                kind: local
                path: export/open-items.csv
              expects: %s
              after_process: none
            """.formatted(name, expects);
        return UUID.fromString(given().config(YamlBody.CONFIG)
            .headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml; charset=UTF-8").body(yaml)   // a declared sentence is the business's words
        .when().post("/api/platform/connectors/apply")
        .then().statusCode(200).extract().path("connectorId"));
    }

    @AfterEach
    void dropTrigger() {
        Jdbc.update(admin, "it", "DROP TRIGGER IF EXISTS it_refuse ON connector.delivery_observation", ps -> { });
        Jdbc.update(admin, "it", "DROP FUNCTION IF EXISTS connector.it_refuse()", ps -> { });
    }

    private void run(String started, String coverage) {
        run(started, "Completed", coverage);
    }

    private void run(String started, String status, String coverage) {
        Instant s = Instant.parse(started + ":00Z");
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at, source_coverage_at, files_unchanged) "
            + "VALUES (?, 1, ?, ?, ?, 'Incremental', 'test', ?, ?, ?, ?)", ps -> {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, connector);
                ps.setObject(3, endpoint);
                ps.setString(4, status);
                ps.setTimestamp(5, Timestamp.from(s));
                ps.setTimestamp(6, Timestamp.from(s.plusSeconds(60)));
                ps.setTimestamp(7, coverage == null ? null : Timestamp.from(Instant.parse(coverage + ":00Z")));
                ps.setLong(8, coverage == null ? 1 : 0);
            });
    }

    private record Decision(String source, String entityKey, String dedupKey, JsonNode payload) {}

    private List<Decision> decisions() {
        return Jdbc.query(admin, "it", "SELECT source, entity_key, dedup_key, payload::text FROM core.event_outbox "
                + "WHERE tenant_id = 1 AND event_type = ? ORDER BY id", ps -> ps.setString(1, "decision.freshness." + name),
            rs -> new Decision(rs.getString(1), rs.getString(2), rs.getString(3), json.readTree(rs.getString(4))));
    }

    private String key() {
        String k = Jdbc.queryOne(admin, "it", "SELECT coalesce(decision_key, '') FROM connector.delivery_observation "
            + "WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint), rs -> rs.getString(1)).orElseThrow();
        return k.isEmpty() ? null : k;
    }

    @Test
    void a_missing_file_opens_one_decision_per_streak() {
        run("2026-12-01T07:10", null);
        run("2026-12-02T07:10", null);
        run("2026-12-03T07:10", null);

        sweep.sweep(NOW);
        sweep.sweep(NOW);   // a second pass judges nothing again

        List<Decision> d = decisions();
        assertThat(d).hasSize(1);
        assertThat(d.get(0).source()).isEqualTo("connector:" + name);
        assertThat(d.get(0).entityKey()).isEqualTo("default");
        assertThat(d.get(0).payload().get("evidence").get("occurrence").asText()).isEqualTo("2026-12-01T07:00:00Z");
        assertThat(d.get(0).payload().get("message").asText())
            .isEqualTo("the file expected by 07:00 (UTC) on 2026-12-01 did not come; last file: none read");
        assertThat(key()).isEqualTo(d.get(0).dedupKey());
    }

    /** #2869: a file that could not be read because the tenant was paused did not miss its hour. */
    @Test
    void a_paused_tenant_misses_no_delivery() {
        TenantPause.pause(admin, 1);
        try {
            sweep.sweep(NOW);
            assertThat(state()).isEqualTo("SUSPENDED the tenant is paused");
            TenantPause.resume(admin, 1);
            sweep.sweep(NOW);
            assertThat(state()).startsWith("HEALTHY");
            assertThat(decisions()).isEmpty();
        } finally {
            TenantPause.forget(admin, 1);
        }
    }

    /** #2869: the whole pause between two sweeps, a file due in it: not missed. One due after the return is. */
    @Test
    void a_short_pause_no_sweep_saw_misses_nothing_and_what_is_due_after_it_does() {
        TenantPause.pause(admin, 1);
        try {
            Jdbc.update(admin, "it", "UPDATE identity.tenant SET archived_at = NULL, resumed_at = '2026-12-01T07:03Z' WHERE id = 1", ps -> { });
            run("2026-12-01T07:10", null);
            sweep.sweep(NOW);
            assertThat(decisions()).as("due at 07:00, in the pause").isEmpty();

            run("2026-12-02T07:10", null);
            sweep.sweep(NOW);
            assertThat(decisions()).hasSize(1);
            assertThat(decisions().getFirst().payload().get("evidence").get("occurrence").asText()).isEqualTo("2026-12-02T07:00:00Z");
        } finally {
            TenantPause.forget(admin, 1);
        }
    }

    private String state() {
        return Jdbc.queryOne(admin, "it", "SELECT concat_ws(' ', state, reason) FROM connector.delivery_observation WHERE endpoint_id = ?",
            ps -> ps.setObject(1, endpoint), rs -> rs.getString(1)).orElseThrow();
    }

    /** #2374: a file a Partial run read to its end is a file read, whatever its encoding. */
    @Test
    void a_missing_file_names_the_last_file_a_partial_run_read() {
        run("2026-11-30T06:30", "Partial", "2026-11-30T06:00");
        run("2026-12-01T07:10", null);

        sweep.sweep(NOW);

        List<Decision> d = decisions();
        assertThat(d).hasSize(1);
        assertThat(d.get(0).payload().get("message").asText()).endsWith("last file: 2026-11-30 06:00");
    }

    /** #2281: the decision names the last file read at or before the deadline, credited or not. */
    @Test
    void a_missing_file_names_the_last_file_read() {
        run("2026-11-30T06:30", "2026-11-30T06:00");   // read before Monday's deadline: never credited
        run("2026-12-01T07:10", null);

        sweep.sweep(NOW);

        List<Decision> d = decisions();
        assertThat(d).hasSize(1);
        assertThat(d.get(0).payload().get("message").asText()).endsWith("last file: 2026-11-30 06:00");
        assertThat(d.get(0).payload().get("evidence").get("last_file").asText())
            .isEqualTo("2026-11-30T06:00:00Z");
    }

    /**
     * #2361: the expectation declares its sentence, through the apply door, padded as a manifest may write it. Adding it
     * keeps the observation and its baseline of Monday: had the re-apply started the expectation again, from now, these
     * runs would judge nothing (seen red by moving the epoch on any config change).
     */
    @Test
    void a_declared_message_is_the_decisions_sentence() {
        applyExpecting("{ every: day, by: '07:00', message: '  Export ERP attendu à {by} ({zone}) le {day} : "
            + "non reçu. Dernier fichier : {last_file}  ' }");
        run("2026-11-30T06:30", "2026-11-30T06:00");
        run("2026-12-01T07:10", null);

        sweep.sweep(NOW);

        List<Decision> d = decisions();
        assertThat(d).hasSize(1);
        assertThat(d.get(0).payload().get("message").asText())
            .isEqualTo("Export ERP attendu à 07:00 (UTC) le 2026-12-01 : non reçu. Dernier fichier : 2026-11-30 06:00");
    }

    /** {@code zone:} and {@code on:} left empty pass the apply door; the hub reads them as left out — UTC, every day. */
    @Test
    void an_expectation_with_an_empty_zone_and_on_is_judged() {
        observedSinceMonday("{ every: day, by: '07:00', zone: , on: }");
        run("2026-12-01T07:10", null);

        sweep.sweep(NOW);

        List<Decision> d = decisions();
        assertThat(d).hasSize(1);
        assertThat(d.get(0).payload().get("message").asText())
            .isEqualTo("the file expected by 07:00 (UTC) on 2026-12-01 did not come; last file: none read");
        assertThat(d.get(0).payload().get("evidence").get("expects").get("on")).hasSize(7);
    }

    @Test
    void one_replay_that_opens_two_streaks_keeps_the_second_key() {
        run("2026-12-01T07:10", null);
        run("2026-12-01T08:10", "2026-12-01T08:00");   // late: the streak ends
        run("2026-12-02T07:10", null);                 // a new one starts

        sweep.sweep(NOW);

        List<Decision> d = decisions();
        assertThat(d).hasSize(2);
        assertThat(key()).isEqualTo(d.get(1).dedupKey());
        assertThat(d.get(1).payload().get("message").asText()).endsWith("last file: 2026-12-01 08:00");
    }

    @Test
    void a_replay_that_ends_in_a_delivery_keeps_no_key() {
        run("2026-12-01T07:10", null);
        run("2026-12-01T08:10", "2026-12-01T08:00");
        run("2026-12-02T07:10", null);
        run("2026-12-02T09:00", "2026-12-02T08:30");

        sweep.sweep(NOW);

        assertThat(decisions()).hasSize(2);
        assertThat(key()).isNull();
    }

    @Test
    void a_rolled_back_sweep_writes_nothing_and_the_next_one_writes_once() {
        run("2026-12-01T07:10", null);
        Jdbc.update(admin, "it", "CREATE FUNCTION connector.it_refuse() RETURNS trigger LANGUAGE plpgsql AS "
            + "$$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$", ps -> { });
        Jdbc.update(admin, "it", "CREATE TRIGGER it_refuse BEFORE UPDATE ON connector.delivery_observation "
            + "FOR EACH ROW WHEN (NEW.state = 'MISSED') EXECUTE FUNCTION connector.it_refuse()", ps -> { });

        sweep.sweep(NOW);

        assertThat(decisions()).isEmpty();
        assertThat(key()).isNull();

        dropTrigger();
        sweep.sweep(NOW);

        assertThat(decisions()).hasSize(1);
    }

    private int judge() {
        return Jdbc.transaction(admin, "it", (Jdbc.TxFunction<Integer>) c -> judgment.judge(c, 1, connector, endpoint).opened());
    }

    /**
     * #2280 review: a door wrote the connector and its reconcile has not run yet — the observation still holds the
     * old epoch. Judging now would publish under a definition already replaced: the judge sees the facts differ and
     * leaves it to the reconcile.
     */
    @Test
    void a_connector_written_since_its_observation_judges_nothing() {
        run("2026-12-01T07:10", null);
        Jdbc.update(admin, "it", "UPDATE connector.connector SET delivery_epoch = delivery_epoch + 1 WHERE id = ?",
            ps -> ps.setObject(1, connector));

        assertThat(judge()).isZero();
        assertThat(decisions()).isEmpty();
    }

    @Test
    void an_expectation_changed_without_its_reconcile_judges_nothing() {
        run("2026-12-01T07:10", null);
        Jdbc.update(admin, "it", "UPDATE connector.connector SET config = jsonb_set(config, '{expects,by}', "
            + "'\"12:00\"') WHERE id = ?", ps -> ps.setObject(1, connector));

        assertThat(judge()).isZero();
        assertThat(decisions()).isEmpty();
    }

    /**
     * A door's write still in flight: the judge waits for it (it takes the connector's row in share), then sees its
     * new epoch and judges nothing. Without the lock it would judge the old definition while the door commits.
     */
    @Test
    void a_door_write_in_flight_is_waited_for_then_seen() throws Exception {
        run("2026-12-01T07:10", null);
        try (Connection door = admin.getConnection()) {
            door.setAutoCommit(false);
            Jdbc.update(door, "door", "UPDATE connector.connector SET delivery_epoch = delivery_epoch + 1 WHERE id = ?",
                ps -> ps.setObject(1, connector));

            CompletableFuture<Integer> judged = CompletableFuture.supplyAsync(this::judge, TestThreads.OWN);
            LockWaits.awaitBlockedBy(admin, door);
            door.commit();

            assertThat(judged.get(30, TimeUnit.SECONDS)).isZero();
        }
        assertThat(decisions()).isEmpty();
    }

    @Test
    void a_suspended_connector_opens_nothing() {
        given().headers(TestIdentity.tenantAndUser(1))
            .when().post("/api/platform/connectors/" + connector + "/pause").then().statusCode(200);
        run("2026-12-01T07:10", null);

        sweep.sweep(NOW);

        assertThat(decisions()).isEmpty();
    }
}
