package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.export.run.ArtifactName;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * The four {@code /api/exports/{name}/runs} doors over a real SFTP destination, under real bearer
 * JWTs (dev-bypass off) so the integrator gate and the scope refusal are actually exercised.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class ExportRunResourceIT {

    @Inject TestSecrets testSecrets;

    private static final String ENTITY = "ExportRunResourceEntity680";
    private static final String TABLE = "t_exportrunresource680_erp";
    private static final String USER = "lumi";
    private static final String PASS = "lumipass";
    private static final String PASS_ENV = "EXPORT_RUN_RESOURCE_IT_SFTP_PASS";

    static GenericContainer<?> sftp;
    static int port;
    static String fingerprint;

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeAll
    static void startSftp() throws Exception {
        sftp = new GenericContainer<>(SftpTestImage.PINNED)
            .withCommand(USER + ":" + PASS + ":1001::out")
            .withExposedPorts(22)
            .waitingFor(Wait.forLogMessage(".*Server listening on 0\\.0\\.0\\.0.*", 1));
        sftp.start();
        port = sftp.getMappedPort(22);
        fingerprint = SftpTestHelper.readHostKeyFingerprint("localhost", port, USER, PASS);
    }

    @AfterAll
    static void stopSftp() {
        if (sftp != null) sftp.stop();
    }

    /**
     * The export's secret, in tenant 1's lm secret registry: the only place a `*_env` reference resolves (#2000) — and
     * in the export's scope, which a secret must carry to serve it (#2015).
     */
    @BeforeEach
    void holdTheSecrets() {
        testSecrets.put(1L, PASS_ENV, PASS, List.of("sales"));
    }

    private static String integratorSales() {
        return NoBypassOidcProfile.token(Set.of("lm_integrator", "scope:sales"), null);
    }

    /** Tenant-wide: a bound one publishes only tables a connector of its scope writes (#2048). */
    private static String admin() {
        return NoBypassOidcProfile.token(Set.of("lm_admin"), null);
    }

    private static String integratorMagasin() {
        return NoBypassOidcProfile.token(Set.of("lm_integrator", "scope:magasin"), null);
    }

    private static String userOnly() {
        return NoBypassOidcProfile.token(Set.of("lm_user"), null);
    }

    @BeforeEach
    void seedEntity() throws Exception {
        EntitySourceTableFixture.create(adminDs, TABLE, "v_exportrunresourceentity680", "cust_id", "cust_name");
        given().config(YamlBody.CONFIG).header("Authorization", "Bearer " + admin())
            .contentType("application/yaml").body("""
                kind: Entity
                name: %s
                match: [code]
                scopes: [sales, magasin]
                sources:
                  - table: %s
                    map:
                      cust_id: code
                      cust_name: name
                """.formatted(ENTITY, TABLE))
            .post("/api/entities/apply")
            .then().statusCode(200);
        Jdbc.update(adminDs, "seed " + TABLE,
            "INSERT INTO connector." + TABLE + " (tenant_id, cust_id, cust_name) "
                + "VALUES (1, '1', 'Ann'), (1, '2', 'Bob'), (1, '3', 'Cid')",
            ps -> {});
    }

    /** Applies an export writing to {@code /out/<target>}; returns its name. */
    private String applyExport(String target) {
        String name = "export-runs-" + UUID.randomUUID().toString().substring(0, 8);
        applyExportAs(name, target, "sales", integratorSales());
        return name;
    }

    /** Applies the export {@code name} of {@code scope}, writing to {@code /out/<target>}, as the holder of {@code token}. */
    private void applyExportAs(String name, String target, String scope, String token) {
        given().config(YamlBody.CONFIG).header("Authorization", "Bearer " + token)
            .contentType("application/yaml").body("""
                apiVersion: apps.lumnik.io/v1
                kind: Export
                metadata:
                  name: %s
                spec:
                  scope: %s
                  source:
                    entity: %s
                  columns: [code, name]
                  order: [code]
                  format:
                    kind: csv
                  destination:
                    kind: sftp
                    host: localhost
                    port: %d
                    user: %s
                    path: /out/%s
                    password_env: %s
                    host_key_fingerprint: "%s"
                  mode: snapshot
                """.formatted(name, scope, ENTITY, port, USER, target, PASS_ENV, fingerprint))
            .post("/api/exports/apply")
            .then().statusCode(200);
    }

    private static Response post(String token, String path) {
        return given().header("Authorization", "Bearer " + token).post(path);
    }

    private static String start(String name) {
        return post(integratorSales(), "/api/exports/" + name + "/runs")
            .then().statusCode(202).body("runId", notNullValue())
            .extract().path("runId");
    }

    /** Polls the GET until the run leaves Running (bounded: 60 s); returns the final body. */
    private static Response awaitTerminal(String name, String runId) throws InterruptedException {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (true) {
            Response r = given().header("Authorization", "Bearer " + integratorSales())
                .get("/api/exports/" + name + "/runs/" + runId);
            r.then().statusCode(200);
            if (!"Running".equals(r.path("status"))) return r;
            assertThat(System.nanoTime()).as("run %s still Running after 60 s", runId).isLessThan(deadline);
            Thread.sleep(100);
        }
    }

    @Test
    void aStartedRunIsAcceptedThenCompletesAndIsListed() throws Exception {
        String name = applyExport("resource-ok.csv");
        String runId = start(name);

        Response done = awaitTerminal(name, runId);
        assertThat((String) done.path("status")).isEqualTo("Completed");
        assertThat((String) done.path("location")).isEqualTo("/out/resource-ok.csv");
        assertThat((Integer) done.path("rowCount")).isEqualTo(3);
        assertThat((Integer) done.path("triggeredBy")).isEqualTo(1);

        given().header("Authorization", "Bearer " + integratorSales())
            .get("/api/exports/" + name + "/runs?limit=0")
            .then().statusCode(200)
            .body("size()", equalTo(1))
            .body("[0].id", equalTo(runId));
    }

    /**
     * #2015: a sales integrator writes an export naming a secret of the tenant's that serves no scope. The run fails
     * before the destination is built, so the password never reaches the host the manifest names.
     */
    @Test
    void aSecretOutsideTheExportsScopeFailsTheRunByName() throws Exception {
        testSecrets.put(1L, PASS_ENV, PASS);
        String name = applyExport("resource-unscoped-secret.csv");

        Response failed = awaitTerminal(name, start(name));

        assertThat((String) failed.path("status")).isEqualTo("Failed");
        assertThat((String) failed.path("failureCode")).as("a definition to fix, not a transport that failed")
            .isEqualTo("definition");
        assertThat((String) failed.path("failureReason"))
            .contains(PASS_ENV).contains("does not serve scope sales").contains("lm secret scope");
    }

    @Test
    void twoConcurrentStartsGiveOneAcceptedAndOneConflict() throws Exception {
        String name = applyExport("resource-concurrent-${timestamp}.csv");
        CyclicBarrier barrier = new CyclicBarrier(2);
        Callable<Response> call = () -> {
            barrier.await();
            return post(integratorSales(), "/api/exports/" + name + "/runs");
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Response> answers = new ArrayList<>();
        try {
            Future<Response> a = pool.submit(call);
            Future<Response> b = pool.submit(call);
            answers.add(a.get());
            answers.add(b.get());
        } finally {
            pool.shutdownNow();
        }
        assertThat(answers).extracting(Response::statusCode).containsExactlyInAnyOrder(202, 409);
        Response conflict = answers.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow();
        assertThat((String) conflict.path("error"))
            .isEqualTo("export '" + name + "' already has a run in flight");
        String runId = answers.stream().filter(r -> r.statusCode() == 202).findFirst().orElseThrow()
            .path("runId");
        awaitTerminal(name, runId);
    }

    @Test
    void startAndRetryAcceptTheExportNameInAnyCase() throws Exception {
        // The store resolves names case-insensitively, so every door does: a start and a retry
        // addressed as EXPORT-RUNS-… must run the stored export, never refuse or 500.
        String dir = "cased-" + UUID.randomUUID().toString().substring(0, 8);
        String name = applyExport(dir + "/resource-cased.csv");
        String cased = name.toUpperCase(Locale.ROOT);

        String first = post(integratorSales(), "/api/exports/" + cased + "/runs")
            .then().statusCode(202).extract().path("runId");
        assertThat((String) awaitTerminal(cased, first).path("status")).isEqualTo("Failed");

        sftp.execInContainer("mkdir", "-p", "/home/" + USER + "/out/" + dir);
        sftp.execInContainer("chown", "1001", "/home/" + USER + "/out/" + dir);
        String retried = post(integratorSales(), "/api/exports/" + cased + "/runs/" + first + "/retry")
            .then().statusCode(202).extract().path("runId");
        Response done = awaitTerminal(cased, retried);
        assertThat((String) done.path("status")).isEqualTo("Completed");
        assertThat((String) done.path("export")).isEqualTo(name);
    }

    @Test
    void retryingACompletedRunIsAConflict() throws Exception {
        String name = applyExport("resource-completed.csv");
        String runId = start(name);
        assertThat((String) awaitTerminal(name, runId).path("status")).isEqualTo("Completed");

        post(integratorSales(), "/api/exports/" + name + "/runs/" + runId + "/retry")
            .then().statusCode(409);
    }

    @Test
    void aRetriedFailedRunPublishesUnderTheOriginalArtifactName() throws Exception {
        // The first attempt fails (its directory does not exist yet); the retry must resolve
        // ${timestamp} against the ORIGINAL artifact time, not the moment it was retried.
        String dir = "later-" + UUID.randomUUID().toString().substring(0, 8);
        String template = dir + "/resource-${timestamp}.csv";
        String name = applyExport(template);
        String first = start(name);
        Response failed = awaitTerminal(name, first);
        assertThat((String) failed.path("status")).isEqualTo("Failed");
        Instant artifactTime = artifactTime(first);

        sftp.execInContainer("mkdir", "-p", "/home/" + USER + "/out/" + dir);
        sftp.execInContainer("chown", "1001", "/home/" + USER + "/out/" + dir);
        Thread.sleep(1_100); // a fresh "now" would now resolve to a different second

        String retried = post(integratorSales(), "/api/exports/" + name + "/runs/" + first + "/retry")
            .then().statusCode(202).extract().path("runId");
        Response done = awaitTerminal(name, retried);
        assertThat((String) done.path("status")).isEqualTo("Completed");
        assertThat((Integer) done.path("attempt")).isEqualTo(2);
        assertThat((String) done.path("retryOf")).isEqualTo(first);
        assertThat(artifactTime(retried)).isEqualTo(artifactTime);
        String location = done.path("location");
        assertThat(location).isEqualTo("/out/" + ArtifactName.resolve(template, artifactTime));
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            byte[] bytes = h.get(location).getBytes(StandardCharsets.UTF_8);
            assertThat((String) done.path("sha256")).isEqualTo(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        }

        // The retried run is Completed now: it cannot be retried again.
        post(integratorSales(), "/api/exports/" + name + "/runs/" + retried + "/retry")
            .then().statusCode(409);
    }

    private Instant artifactTime(String runId) {
        return Jdbc.queryOne(adminDs, "artifactTime " + runId,
                "SELECT artifact_time FROM connector.export_run WHERE id = ?::uuid",
                ps -> ps.setString(1, runId),
                rs -> rs.getTimestamp(1).toInstant())
            .orElseThrow(() -> new AssertionError("no export_run row " + runId));
    }

    @Test
    void anUngrantedScopeIsRefusedOnAllFourDoors() throws Exception {
        String name = applyExport("resource-scope.csv");
        String base = "/api/exports/" + name + "/runs";
        String someId = UUID.randomUUID().toString();
        String token = integratorMagasin();
        post(token, base).then().statusCode(403).body("error", equalTo("scope not granted"));
        given().header("Authorization", "Bearer " + token).get(base)
            .then().statusCode(403).body("error", equalTo("scope not granted"));
        given().header("Authorization", "Bearer " + token).get(base + "/" + someId)
            .then().statusCode(403).body("error", equalTo("scope not granted"));
        post(token, base + "/" + someId + "/retry")
            .then().statusCode(403).body("error", equalTo("scope not granted"));

        // A refusal is not a run that failed later: nothing was claimed, read or published.
        assertThat(Jdbc.queryOne(adminDs, "runs " + name,
            "SELECT count(*) FROM connector.export_run WHERE export_name = ?",
            ps -> ps.setString(1, name), rs -> rs.getLong(1))).contains(0L);
        assertThat(Jdbc.queryOne(adminDs, "egress " + name,
            "SELECT count(*) FROM core.audit_outbox WHERE entity_key = ? AND operation = 'EGRESS'",
            ps -> ps.setString(1, name), rs -> rs.getLong(1))).contains(0L);
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            assertThat(h.exists("/out/resource-scope.csv")).isFalse();
        }
    }

    @Test
    void aNonIntegratorIsRefused() {
        String name = applyExport("resource-role.csv");
        String base = "/api/exports/" + name + "/runs";
        post(userOnly(), base).then().statusCode(403);
        given().header("Authorization", "Bearer " + userOnly()).get(base).then().statusCode(403);
    }

    /** {@code lm export rm} (#2394) is judged as every Export door: the role, the export (404), then its scope (403). */
    @Test
    void aRemovalIsJudgedByTheRoleTheExportAndItsScope() {
        String name = applyExport("resource-rm.csv");
        String path = "/api/exports/" + name;
        given().header("Authorization", "Bearer " + userOnly()).delete(path).then().statusCode(403);
        given().header("Authorization", "Bearer " + integratorMagasin()).delete(path)
            .then().statusCode(403).body("error", equalTo("scope not granted"));
        given().header("Authorization", "Bearer " + integratorSales()).delete("/api/exports/no-such-export-2394")
            .then().statusCode(404);
        given().header("Authorization", "Bearer " + integratorSales()).get(path).then().statusCode(200);

        given().header("Authorization", "Bearer " + integratorSales()).delete(path).then().statusCode(204);
        given().header("Authorization", "Bearer " + integratorSales()).get(path).then().statusCode(404);
    }

    /**
     * #2394: the history an Export leaves when it is removed is kept, but never served to the Export applied again under
     * its name — here in another scope, whose holders must read none of the old scope's runs, receipts or deliveries.
     */
    @Test
    void anExportAppliedAgainUnderAnotherScopeReadsNoneOfTheOldHistory() throws Exception {
        String name = applyExport("resource-rescoped.csv");
        String oldRun = start(name);
        awaitTerminal(name, oldRun).then().body("status", equalTo("Completed"));
        UUID oldExport = Jdbc.queryOne(adminDs, "id", "SELECT id FROM connector.export_manifest WHERE tenant_id = 1 "
            + "AND name = ?", ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        UUID oldDelivery = Jdbc.queryOne(adminDs, "delivery", "INSERT INTO connector.export_obligation (tenant_id, "
            + "export_name, export_id, metric, scope, status, run_id, event_xact) VALUES (1, ?, ?, 'coverage', 'sales', "
            + "'Taken', ?::uuid, 1) RETURNING id", ps -> {
                ps.setString(1, name);
                ps.setObject(2, oldExport);
                ps.setString(3, oldRun);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        given().header("Authorization", "Bearer " + integratorSales()).delete("/api/exports/" + name)
            .then().statusCode(204);

        applyExportAs(name, "resource-rescoped-2.csv", "magasin", integratorMagasin());

        String base = "/api/exports/" + name;
        given().header("Authorization", "Bearer " + integratorMagasin()).get(base + "/runs")
            .then().statusCode(200).body("size()", equalTo(0));
        given().header("Authorization", "Bearer " + integratorMagasin()).get(base + "/runs/" + oldRun)
            .then().statusCode(404);
        given().header("Authorization", "Bearer " + integratorMagasin()).get(base + "/deliveries/" + oldDelivery)
            .then().statusCode(404);
        post(integratorMagasin(), base + "/runs/" + oldRun + "/retry").then().statusCode(404);
        assertThat(Jdbc.queryOne(adminDs, "kept", "SELECT count(*) FROM connector.export_run WHERE id = ?::uuid",
            ps -> ps.setString(1, oldRun), rs -> rs.getLong(1))).as("kept in the table").contains(1L);
    }

    /** #2394: the removal judges the scope before it locks: a caller without it never waits on the Export's row. */
    @Test
    void aRemovalOutsideTheCallersScopeNeverWaitsOnTheExportsRow() throws Exception {
        String name = applyExport("resource-rm-lock.csv");
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            try {
                Jdbc.queryOne(holder, "hold", "SELECT id FROM connector.export_manifest WHERE tenant_id = 1 AND name = ? "
                    + "FOR UPDATE", ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();
                CompletableFuture<Integer> refused = CompletableFuture.supplyAsync(() -> given()
                    .header("Authorization", "Bearer " + integratorMagasin()).delete("/api/exports/" + name)
                    .then().extract().statusCode());
                assertThat(refused.get(10, TimeUnit.SECONDS)).as("refused at once, not after the holder").isEqualTo(403);
            } finally {
                holder.rollback();
                holder.setAutoCommit(true);
            }
        }
    }

    /**
     * #2394: a re-apply keeps the Export's id and may change its scope. One landing between the removal's first read and
     * its lock is judged on the row locked: the caller does not hold the new scope, so nothing is removed.
     */
    @Test
    void aRemovalJudgesTheScopeAgainOnTheRowItLocks() throws Exception {
        String name = applyExport("resource-rm-rescope.csv");
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            boolean committed = false;
            try {
                // a re-apply in another scope, held open: same row, same id
                Jdbc.update(holder, "rescope", "UPDATE connector.export_manifest SET scope = 'magasin' "
                    + "WHERE tenant_id = 1 AND name = ?", ps -> ps.setString(1, name));
                CompletableFuture<ExtractableResponse<Response>> removal = CompletableFuture.supplyAsync(() -> given()
                    .header("Authorization", "Bearer " + integratorSales()).delete("/api/exports/" + name)
                    .then().extract());
                LockWaits.awaitBlockedBy(adminDs, holder);
                holder.commit();
                committed = true;
                ExtractableResponse<Response> answer = removal.get(30, TimeUnit.SECONDS);
                assertThat(answer.statusCode()).isEqualTo(403);
                assertThat(answer.<String>path("error")).isEqualTo("scope not granted");
            } finally {
                if (!committed) holder.rollback();
                holder.setAutoCommit(true);
            }
        }
        given().header("Authorization", "Bearer " + integratorMagasin()).get("/api/exports/" + name)
            .then().statusCode(200);
    }

    /**
     * #2394: removed and applied again under another scope while the removal waited on its row: the new Export is judged
     * first, so a caller without its scope learns only the uniform 403, never that the name changed.
     */
    @Test
    void aRemovalWaitingOnARemovalAndAReApplyInAnotherScopeIsRefusedTheScope() throws Exception {
        String name = applyExport("resource-rm-reapplied.csv");
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            boolean committed = false;
            try {
                Jdbc.update(holder, "remove", "DELETE FROM connector.export_manifest WHERE tenant_id = 1 AND name = ?",
                    ps -> ps.setString(1, name));
                Jdbc.update(holder, "again", "INSERT INTO connector.export_manifest (tenant_id, name, scope, entity_name, "
                    + "destination_kind, yaml_text) VALUES (1, ?, 'magasin', ?, 'sftp', 'kind: Export')", ps -> {
                        ps.setString(1, name);
                        ps.setString(2, ENTITY);
                    });
                CompletableFuture<ExtractableResponse<Response>> removal = CompletableFuture.supplyAsync(() -> given()
                    .header("Authorization", "Bearer " + integratorSales()).delete("/api/exports/" + name)
                    .then().extract());
                LockWaits.awaitBlockedBy(adminDs, holder);
                holder.commit();
                committed = true;
                ExtractableResponse<Response> answer = removal.get(30, TimeUnit.SECONDS);
                assertThat(answer.statusCode()).isEqualTo(403);
                assertThat(answer.<String>path("error")).isEqualTo("scope not granted");
            } finally {
                if (!committed) holder.rollback();
                holder.setAutoCommit(true);
            }
        }
        given().header("Authorization", "Bearer " + integratorMagasin()).get("/api/exports/" + name)
            .then().statusCode(200);
    }

    @Test
    void unknownExportAndForeignRunAreNotFound() {
        String name = applyExport("resource-404.csv");
        post(integratorSales(), "/api/exports/no-such-export-680/runs").then().statusCode(404);
        given().header("Authorization", "Bearer " + integratorSales())
            .get("/api/exports/" + name + "/runs/" + UUID.randomUUID())
            .then().statusCode(404);
        given().header("Authorization", "Bearer " + integratorSales())
            .get("/api/exports/" + name + "/runs/not-a-uuid")
            .then().statusCode(400);
    }

    /** Both run doors judge the export (404, then 403) before the run id, as the class says every door does (#1294). */
    @Test
    void aMalformedRunIdIsJudgedAfterTheExportOnBothRunDoors() {
        String name = applyExport("resource-order.csv");
        String bad = "/api/exports/" + name + "/runs/not-a-uuid";
        given().header("Authorization", "Bearer " + integratorMagasin()).get(bad)
            .then().statusCode(403).body("error", equalTo("scope not granted"));
        post(integratorMagasin(), bad + "/retry")
            .then().statusCode(403).body("error", equalTo("scope not granted"));
        post(integratorSales(), "/api/exports/no-such-export-1294/runs/not-a-uuid/retry").then().statusCode(404);
        post(integratorSales(), bad + "/retry").then().statusCode(400);
    }
}
