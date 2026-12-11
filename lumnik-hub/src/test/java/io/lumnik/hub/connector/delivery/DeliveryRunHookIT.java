package io.lumnik.hub.connector.delivery;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.event.ConnectorRunCompleted;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.testsupport.LogProbe;
import io.lumnik.hub.testsupport.TestLocalPaths;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * #2359: a deadline is judged at the end of the first run that starts after it — the decision, the observation and
 * {@code lm connector get} say it once that run has ended, not at the next sweep. A judgment that fails there is
 * logged, and the sweep judges again.
 */
@QuarkusTest
class DeliveryRunHookIT {

    @Inject ConnectorEngine engine;
    @Inject DeliveryRunHook hook;
    @Inject ExpectedDeliverySweep sweep;
    @Inject @DataSource("admin") AgroalDataSource admin;

    @TempDir Path dir;
    private String name;
    private UUID connector;

    /**
     * A csv-file connector expecting a file every day by 07:00 UTC, observed since Monday morning (Monday judged,
     * nothing credited), whose one file was written on Sunday: whenever the test runs, a run starts after Tuesday's
     * deadline and finds no file for it.
     */
    @BeforeEach
    void expectingEveryMorning() throws Exception {
        Path file = dir.resolve("open-items.csv");
        Files.writeString(file, "code,label\nA1,x\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-11-29T06:00:00Z")));
        name = "drh-%d".formatted(System.nanoTime());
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
                path: %s
              parser: { has_header: true }
              expects: { every: day, by: '07:00' }
              after_process: none
            """.formatted(name, TestLocalPaths.relative(file));
        connector = UUID.fromString(given().config(YamlBody.CONFIG)
            .headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(yaml)
        .when().post("/api/platform/connectors/apply")
        .then().statusCode(200).extract().path("connectorId"));
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET baseline_at = '2026-11-30T06:00Z', "
            + "last_judged = '2026-11-30T07:00Z', replayed_started_at = NULL, replayed_id = NULL, consumed_at = NULL "
            + "WHERE connector_id = ?", ps -> ps.setObject(1, connector));
    }

    @AfterEach
    void dropTrigger() {
        Jdbc.update(admin, "it", "DROP TRIGGER IF EXISTS it_refuse ON connector.delivery_observation", ps -> { });
        Jdbc.update(admin, "it", "DROP FUNCTION IF EXISTS connector.it_refuse()", ps -> { });
    }

    @Test
    void the_run_that_looked_after_the_deadline_judges_it_when_it_ends() {
        Instant before = Instant.now();

        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);

        // no sweep: the run's end judged Tuesday 07:00 missed, and every deadline since
        await().atMost(Duration.ofSeconds(20)).until(() -> decisions() == 1);
        JsonPath said = given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200).extract().jsonPath();
        assertThat(said.getString("delivery[0].state")).isEqualTo("MISSED");
        assertThat(said.getString("delivery[0].streakSince")).startsWith("2026-12-01T07:00");
        assertThat(said.getString("delivery[0].lastFile")).startsWith("2026-11-29T06:00");
        assertThat(Instant.parse(said.getString("delivery[0].nextDeadline")))
            .as("never a deadline the run already looked past").isAfter(before);

        // the sweep after it: the streak still holds one decision
        sweep.sweep(Instant.now());
        assertThat(decisions()).isEqualTo(1);
    }

    /** The hook is called by hand over a run written by hand: no engine run, so no async judgment races the trigger. */
    @Test
    void a_judgment_that_fails_at_the_end_of_a_run_is_logged_and_the_sweep_judges_it() {
        UUID run = UUID.randomUUID();
        Instant started = Instant.parse("2026-12-01T07:10:00Z");   // looked after Tuesday's 07:00 UTC: no file
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at, files_unchanged) SELECT ?, tenant_id, connector_id, id, "
            + "'Completed', 'Incremental', 'test', ?, ?, 1 FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> {
                ps.setObject(1, run);
                ps.setTimestamp(2, Timestamp.from(started));
                ps.setTimestamp(3, Timestamp.from(started.plusSeconds(60)));
                ps.setObject(4, connector);
            });
        Jdbc.update(admin, "it", "CREATE FUNCTION connector.it_refuse() RETURNS trigger LANGUAGE plpgsql AS "
            + "$$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$", ps -> { });
        Jdbc.update(admin, "it", "CREATE TRIGGER it_refuse BEFORE UPDATE ON connector.delivery_observation "
            + "FOR EACH ROW WHEN (NEW.state = 'MISSED') EXECUTE FUNCTION connector.it_refuse()", ps -> { });

        assertThat(LogProbe.warnings(DeliveryJudgment.class,
                () -> hook.onRunCompleted(new ConnectorRunCompleted(connector, 1, run, started))))
            .anySatisfy(w -> assertThat(w).contains(name).contains("not judged this pass"));
        assertThat(decisions()).isZero();

        dropTrigger();
        sweep.sweep(Instant.now());

        assertThat(decisions()).isEqualTo(1);
    }

    private long decisions() {
        return Jdbc.queryOne(admin, "it", "SELECT count(*) FROM core.event_outbox WHERE tenant_id = 1 AND event_type = ?",
            ps -> ps.setString(1, "decision.freshness." + name), rs -> rs.getLong(1)).orElseThrow();
    }
}
