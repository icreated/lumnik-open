package io.lumnik.hub.api.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.api.types.SyncMode;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.connector.runtime.RunCancelRequests;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * {@code POST /api/platform/runs/{id}/cancel} — the door onto {@link ConnectorEngine#cancel(UUID)}.
 * Four refusals/acceptances, in the order the resource checks them: tenant boundary (404), terminal
 * status (409), not-in-flight-on-this-hub (409), and the accepted request (202) — plus the lost-race
 * case where the run ends between the resource's own Running read and its call to {@code cancel()}.
 */
@QuarkusTest
class RunCancelIT {

    private static final long TENANT = 1L;
    private static final String DB_USER = "lumnik_app";
    private static final String DB_PASSWORD = "lumnik_app_dev_password";

    // A spy, not a plain @Inject: the lost-race test below stubs cancel() for one specific run id
    // while every other call (including this class's own live-run test) falls through to the real
    // ConnectorEngine bean — Quarkus installs this same spy instance app-wide, so RunAdminResource's
    // own injected engine field sees the stub too.
    @InjectSpy ConnectorEngine engine;
    @Inject RunCancelRequests requests;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorRunRepository runs;
    @Inject UserTransaction utx;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    // ─────────────────────────────────────────────────────────────────────────────
    // Case 4 (order in resource) — a live run: 202, then the row actually reaches Cancelled.
    // ─────────────────────────────────────────────────────────────────────────────
    @Test
    @Timeout(120)
    void liveRun_isAccepted_andEndsCancelled() throws Exception {
        UUID connectorId = createSlowJdbcConnector("src_run_cancel_door", "src_id", 20_000, 20);

        AtomicBoolean accepted = new AtomicBoolean(false);
        AtomicBoolean ended = new AtomicBoolean(false);
        AtomicReference<UUID> acceptedRunId = new AtomicReference<>();
        AtomicReference<Throwable> watchdogFailure = new AtomicReference<>();

        Thread watchdog = new Thread(() -> {
            while (!ended.get() && !accepted.get()) {
                try {
                    for (UUID rid : runningRunIds(connectorId)) {
                        var response = given()
                            .headers(TestIdentity.tenantAndUser(TENANT))
                            .when().post("/api/platform/runs/" + rid + "/cancel");
                        if (response.statusCode() == 202) {
                            response.then()
                                .body("status", equalTo("cancellation requested"))
                                .body("runId", equalTo(rid.toString()));
                            acceptedRunId.set(rid);
                            accepted.set(true);
                            break;
                        }
                    }
                    // Asked between the row's Running and its loop's start, the cancel is written on the run (#2894): read as
                    // the tick reads it, which is off in tests.
                    while (accepted.get() && !ended.get()) {
                        requests.read();
                        Thread.sleep(30);
                    }
                } catch (Throwable t) {
                    // A wrong body (or any other assertion failure) must surface as ITS OWN failure,
                    // not be swallowed by this daemon thread and misreported later as "202 never
                    // arrived" — see finding 4.
                    watchdogFailure.set(t);
                    accepted.set(true);
                    return;
                }
                try { Thread.sleep(30); } catch (InterruptedException _) { return; }
            }
        }, "run-cancel-door-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        Future<RunStatus> future = engine.submitAsync(connectorId, new RunTrigger.Manual(TENANT));
        future.get(90, TimeUnit.SECONDS);
        // The run can end before the watchdog has read the 202 that ended it (59 ms on the runner): wait for it.
        ended.set(true);
        watchdog.join(TimeUnit.SECONDS.toMillis(20));

        if (watchdogFailure.get() != null) {
            throw new AssertionError("watchdog thread failed", watchdogFailure.get());
        }
        assertThat(accepted.get())
            .as("the door must have answered 202 while a chunk loop was actually watching the run")
            .isTrue();
        assertThat(readStatus(acceptedRunId.get())).isEqualTo("Cancelled");
    }

    /**
     * #2894: two hubs on one database, the cancel answered by the one that does not run it — here the first answer of
     * {@code cancel}. Stubbed before the run starts: the engine's own threads call the spy as soon as it does. The ask is
     * written on the run, and the hub that runs it reads it.
     */
    @Test
    @Timeout(120)
    void aRunOfAnotherHub_isAccepted_andThatHubEndsIt() throws Exception {
        UUID connectorId = createSlowJdbcConnector("src_run_cancel_other_hub", "src_id", 20_000, 20);
        AtomicBoolean otherHub = new AtomicBoolean(true);
        Mockito.doAnswer(asked -> otherHub.getAndSet(false) ? false : asked.callRealMethod()).when(engine).cancel(any());
        Future<RunStatus> future = engine.submitAsync(connectorId, new RunTrigger.Manual(TENANT));
        List<UUID> running = runningRunIds(connectorId);
        while (running.isEmpty() && !future.isDone()) running = runningRunIds(connectorId);
        assertThat(running).as("the run is under way").hasSize(1);
        UUID runId = running.getFirst();
        given().headers(TestIdentity.tenantAndUser(TENANT))
            .when().post("/api/platform/runs/" + runId + "/cancel")
            .then().statusCode(202).body("status", equalTo("cancellation requested")).body("runId", equalTo(runId.toString()));

        assertThat(future.isDone()).as("asked, and not read yet").isFalse();
        // as the tick does, again and again: the row says Running before the run's loop starts, and a read in between finds no run
        while (!future.isDone()) {
            requests.read();
            Thread.sleep(30);
        }
        future.get();   // done is also what a worker that failed is: its exception must come out
        assertThat(readStatus(runId)).as("the hub that runs it read the ask").isEqualTo("Cancelled");
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Case 2 — a terminal run: 409 naming the status, row untouched.
    // ─────────────────────────────────────────────────────────────────────────────
    @Test
    void terminalRun_is409_andRowUnchanged() throws Exception {
        UUID runId = seedRun(TENANT, "Completed");

        given()
            .headers(TestIdentity.tenantAndUser(TENANT))
            .when().post("/api/platform/runs/" + runId + "/cancel")
            .then().statusCode(409)
                .body("error", equalTo("run " + runId + " already ended (Completed)"));

        assertThat(readStatus(runId)).isEqualTo("Completed");
    }

    /** #2740: a run that waits its turn says since when, by its id and in the list; one that does not says nothing. */
    @Test
    void aRunThatWaitsItsTurnSaysSinceWhen() throws Exception {
        UUID waits = seedRun(TENANT, "Running");
        UUID reads = seedRun(TENANT, "Running");
        Mockito.doReturn(Instant.parse("2026-12-27T10:00:00Z")).when(engine).waitsTurnSince(waits);

        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/platform/runs/" + waits)
            .then().statusCode(200).body("status", equalTo("Running")).body("waitsTurnSince", equalTo("2026-12-27T10:00:00Z"));
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/platform/runs/" + reads)
            .then().statusCode(200).body("waitsTurnSince", nullValue());
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/platform/runs")
            .then().statusCode(200).body("find { it.id == '" + waits + "' }.waitsTurnSince", equalTo("2026-12-27T10:00:00Z"));
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Case 3 — an orphan Running row no chunk loop in this JVM is watching: 409, row untouched.
    // ─────────────────────────────────────────────────────────────────────────────
    @Test
    void orphanRunningRow_is409_notInFlight() throws Exception {
        UUID runId = seedRun(TENANT, "Running");

        given()
            .headers(TestIdentity.tenantAndUser(TENANT))
            .when().post("/api/platform/runs/" + runId + "/cancel")
            .then().statusCode(409)
                .body("error", equalTo("no hub is running run " + runId + ": it is marked Failed within a minute"));

        assertThat(readStatus(runId)).isEqualTo("Running");
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Case 1 — another tenant's run: 404, row untouched. Checked first in the resource, ahead of
    // the terminal-status check, so a Running row (not merely a terminal one) proves the boundary.
    // ─────────────────────────────────────────────────────────────────────────────
    @Test
    void otherTenantRun_is404_andRowUnchanged() throws Exception {
        UUID runId = seedRun(2L, "Running");

        given()
            .headers(TestIdentity.tenantAndUser(TENANT))
            .when().post("/api/platform/runs/" + runId + "/cancel")
            .then().statusCode(404)
                .body("error", equalTo("run " + runId + " not found"));

        assertThat(readStatus(runId)).isEqualTo("Running");
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Case 5 — the lost race: the resource's own Running read (repo.find, line ~80) sees Running,
    // but by the time it calls engine.cancel(), the run has already ended for real. The 409 must
    // name the true terminal status, not "is not in flight" — mislabeling the cause is the thing
    // this repository's honesty rule forbids. Deterministic, no sleep: engine.cancel() is stubbed
    // for this one run id to flip the row to Completed (via a raw, already-committed UPDATE on the
    // admin datasource) and THEN return false, synchronously, inside the single request thread —
    // reproducing the exact interleaving byte-for-byte instead of hoping to catch it with timing.
    // ─────────────────────────────────────────────────────────────────────────────
    @Test
    void raceBetweenRunningReadAndEngineCancel_answersAlreadyEnded_notNotInFlight() throws Exception {
        UUID runId = seedRun(TENANT, "Running");

        Mockito.doAnswer(invocation -> {
            updateStatus(runId, "Completed");
            return false;
        }).when(engine).cancel(eq(runId));

        given()
            .headers(TestIdentity.tenantAndUser(TENANT))
            .when().post("/api/platform/runs/" + runId + "/cancel")
            .then().statusCode(409)
                .body("error", equalTo("run " + runId + " already ended (Completed)"));

        assertThat(readStatus(runId)).isEqualTo("Completed");
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────

    /** Seeds a connector for {@code tenantId} and one run at {@code status}, directly on the admin
     *  datasource — no chunk loop ever touches it, so the engine's {@code liveRuns} registry never
     *  hears about it, exactly what the orphan and terminal cases need. */
    private UUID seedRun(long tenantId, String status) throws Exception {
        return runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(tenantId);
            c.setName("run-cancel-door-" + tenantId + "-" + System.nanoTime());
            c.setTypeId("csv-file");
            c.setConfig(Map.of("kind", "csv-file"));
            connectors.persist(c);
            connectors.flush();

            ConnectorRun run = new ConnectorRun();
            run.setTenantId(tenantId);
            run.setConnectorId(c.getId());
            run.setStatus(status);
            run.setSyncMode("full");
            run.setTriggeredBy("Manual");
            runs.persist(run);
            runs.flush();

            return run.getId();
        });
    }

    /** A JDBC full-refresh connector over a fresh source table, sized to stay Running for a while —
     *  same fixture idiom as {@code ConnectorEngineCancelRegistryIT}. */
    private UUID createSlowJdbcConnector(String tableName, String pkCol, int rowCount, int chunkSize) throws Exception {
        execSql(adminDs, "DROP TABLE IF EXISTS public." + tableName);
        execSql(adminDs, "CREATE TABLE public." + tableName + " (" + pkCol + " bigint primary key, label text)");
        execSql(adminDs, "INSERT INTO public." + tableName + " (" + pkCol + ", label) "
                + "SELECT g, 'row-' || g FROM generate_series(1, " + rowCount + ") g");
        execSql(adminDs, "GRANT SELECT ON public." + tableName + " TO " + DB_USER);

        String jdbcUrl;
        try (Connection c = adminDs.getConnection()) { jdbcUrl = c.getMetaData().getURL(); }
        final String url = jdbcUrl;

        return runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(TENANT);
            c.setName("run-cancel-door-" + tableName + "-" + System.nanoTime());
            c.setTypeId("jdbc-generic");
            c.setSyncMode(new SyncMode.FullRefresh());
            c.setConfig(Map.of(
                "url", url, "user", DB_USER, "password", DB_PASSWORD, "dialect", "postgres",
                "table-schema", "public", "table-name", tableName,
                "mode", "full", "pk-columns", List.of(pkCol), "chunk-size", chunkSize));
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });
    }

    private List<UUID> runningRunIds(UUID connectorId) {
        List<UUID> ids = new ArrayList<>();
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT id FROM connector.connector_run WHERE connector_id = '" + connectorId
                 + "' AND status = 'Running'")) {
            while (rs.next()) ids.add(UUID.fromString(rs.getString("id")));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return ids;
    }

    private String readStatus(UUID runId) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT status FROM connector.connector_run WHERE id = '" + runId + "'")) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** Autocommitted, on the admin datasource — visible to any subsequent read the instant this
     *  returns, exactly like the engine's own finalizeRun() commit would be. */
    private void updateStatus(UUID runId, String status) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE connector.connector_run SET status = '" + status + "' WHERE id = '" + runId + "'");
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
