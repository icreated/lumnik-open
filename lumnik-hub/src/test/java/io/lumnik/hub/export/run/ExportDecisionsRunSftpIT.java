package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.event.DecisionOutbox;
import io.lumnik.hub.export.ExportManifestParser;
import io.lumnik.hub.process.ProcessManifestParser;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.lumnik.hub.export.run.ExportMetricSchemaIT.run;
import static io.lumnik.hub.export.run.ExportMetricSchemaIT.with;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2294, against a real SFTP server: an Export of a scope's open decisions runs by hand or on its schedule. Its file is
 * compared with the last one delivered at the same address: the same bytes end {@code Unchanged}, write nothing and
 * connect to nothing. An ack removes its line at the next run. The ledger records a decisions run (V134).
 */
@QuarkusTest
class ExportDecisionsRunSftpIT {

    static final long TENANT = 1L;
    static final String EXPORT = "exp2294-portfolio";
    static final String SCOPE = "purchasing";
    static final String VIP = "dec2294run-vip";
    static final String ENTITY = "dec2294run";
    static final String USER = "lumi";
    static final String PASS = "lumipass";
    static final String PASS_ENV = "EXPORT_DECISIONS_IT_SFTP_PASS";
    static final String HEADER =
        "\"decision_id\",\"occurred_at\",\"process\",\"band\",\"subject\",\"message\",\"evidence\"\r\n";
    static final String CRON = "0 4 1 1 *";
    static final Instant SLOT = Instant.parse("2099-01-01T04:00:00Z");

    static GenericContainer<?> sftp;
    static int port;
    static String fingerprint;

    @Inject ProcessManifestStore processes;
    @Inject ExportRunner runner;
    @Inject ExportScheduler scheduler;
    @Inject ExportRunLedger ledger;
    @Inject TestSecrets testSecrets;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** This test's file-name prefix, so a file of another test never answers. */
    String tag;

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

    @BeforeEach
    void seed() {
        clean();
        tag = "t" + UUID.randomUUID().toString().substring(0, 8);
        testSecrets.put(TENANT, PASS_ENV, PASS, List.of(SCOPE));
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: %s
              on: { event: data.row.changed, table: connector.t_dec2294run }
              when: [ code=A ]
              emit: { type: decision.%s, message: "A" }
            """.formatted(VIP, SCOPE, VIP);
        processes.upsert(TENANT, new ProcessManifestParser().parse(yaml), yaml, null);
    }

    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean decisions", "DELETE FROM core.event_outbox WHERE tenant_id = ? AND entity = ?", ps -> {
            ps.setLong(1, TENANT);
            ps.setString(2, ENTITY);
        });
        Jdbc.update(adminDs, "clean runs", "DELETE FROM connector.export_run WHERE tenant_id = ? AND "
            + "(export_name = ? OR export_name LIKE 'schema-dec%')", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            });
        Jdbc.update(adminDs, "clean export", "DELETE FROM connector.export_manifest WHERE tenant_id = ? AND name = ?",
            ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            });
        processes.delete(TENANT, VIP);
    }

    /** This test's path for {@code file} on the server. */
    String path(String file) {
        return "/out/" + tag + "-" + file;
    }

    String export(String path, int sftpPort, String schedule) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: %s
            spec:
              scope: %s
              source:
                decisions:
                  processes: [%s]
              format:
                kind: csv
              destination:
                kind: sftp
                host: localhost
                port: %d
                user: %s
                path: %s
                password_env: %s
                host_key_fingerprint: "%s"
              mode: snapshot
            %s""".formatted(EXPORT, SCOPE, VIP, sftpPort, USER, path, PASS_ENV, fingerprint,
                schedule == null ? "" : "  schedule: \"" + schedule + "\"\n");
    }

    static ValidatableResponse apply(String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml").body(yaml).post("/api/exports/apply").then();
    }

    /** One open decision of {@link #VIP} in the Export's scope; its id. */
    long decision(String subject, String occurredAt) {
        return Jdbc.queryOne(adminDs, "decision", "INSERT INTO core.event_outbox "
                + "(tenant_id, event_type, source, entity, entity_key, payload, visible_scopes, occurred_at, created_at) "
                + "VALUES (?, 'decision.dec2294run', ?, ?, ?, ?::jsonb, ?::text[], ?::timestamptz, NOW()) RETURNING id",
            ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, "process:" + VIP);
                ps.setString(3, ENTITY);
                ps.setString(4, subject);
                ps.setString(5, "{\"message\": \"" + subject + " is low\"}");
                ps.setString(6, "{" + SCOPE + "}");
                ps.setString(7, occurredAt);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    void ack(long id) {
        DecisionOutbox.ack(adminDs, TENANT, id, "7", ENTITY, "x");
    }

    static String line(long id, String occurredAt, String subject) {
        return "\"" + id + "\",\"" + occurredAt + "\",\"" + VIP + "\",,\"" + subject + "\",\"" + subject + " is low\",\r\n";
    }

    /** A hand run at {@code at}, awaited: its ledger row. */
    ExportRunView byHand(Instant at) throws Exception {
        return await(runner.launch(new ExportRunRequest(TENANT, EXPORT, new RunCause.Manual(), null, at, 1, null)));
    }

    /** The run of the cron slot {@code slot}, as the scheduler starts it, awaited. */
    ExportRunView scheduled(Instant slot) throws Exception {
        return await(runner.launch(new ExportRunRequest(TENANT, EXPORT, new RunCause.Scheduled(slot), null, slot, 1,
            null)));
    }

    ExportRunView await(ExportRunner.Launch launch) throws Exception {
        assertThat(launch.result()).isInstanceOf(StartResult.Started.class);
        launch.worker().get(60, TimeUnit.SECONDS);
        return view(((StartResult.Started) launch.result()).runId());
    }

    ExportRunView view(UUID runId) {
        return TenantScope.get(TENANT, () -> QuarkusTransaction.requiringNew()
            .call(() -> ledger.find(StoredExports.row(adminDs, TENANT, EXPORT), runId))).orElseThrow();
    }

    /** The run {@code runId}, once it has left {@code Queued} and {@code Running}. */
    ExportRunView settled(UUID runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (true) {
            ExportRunView v = view(runId);
            if (v.status() != ExportRunStatus.QUEUED && v.status() != ExportRunStatus.RUNNING) return v;
            if (System.nanoTime() > deadline) throw new AssertionError("run still in flight: " + runId);
            Thread.sleep(100);
        }
    }

    /** {@code POST} on a run door, answered {@code 202}: the run it started. */
    UUID door(String path) {
        return UUID.fromString(given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + path)
            .then().statusCode(202).extract().path("runId"));
    }

    static String remote(String path) throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            return h.exists(path) ? h.get(path) : null;
        }
    }

    List<String> files() throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            return h.list("/out").stream().filter(n -> n.startsWith(tag)).sorted().toList();
        }
    }

    @Test
    void aHandRunWritesThePortfolio() throws Exception {
        long a = decision("A-1", "2026-12-01T08:00:00Z");
        long b = decision("A-2", "2026-12-01T09:00:00Z");
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);

        ExportRunView run = settled(door("/runs"));

        assertThat(run.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(run.decisions()).isTrue();
        assertThat(run.entity()).isNull();
        assertThat(run.metric()).isNull();
        assertThat(run.generation()).isNull();
        assertThat(run.rowCount()).isEqualTo(2);
        String name = ArtifactName.resolve(path("decisions-${timestamp}.csv"), artifactTime(run.id()));
        assertThat(run.location()).isEqualTo(name);
        assertThat(remote(name)).isEqualTo(HEADER + line(a, "2026-12-01T08:00:00Z", "A-1")
            + line(b, "2026-12-01T09:00:00Z", "A-2"));
    }

    /** Review Focus 1: an ack between two runs; the second file lacks that line. */
    @Test
    void anAckRemovesItsLineAtTheNextRun() throws Exception {
        long a = decision("A-1", "2026-12-01T08:00:00Z");
        long b = decision("A-2", "2026-12-01T09:00:00Z");
        apply(export(path("decisions-${timestamp}.csv"), port, CRON)).statusCode(200);

        ExportRunView first = scheduled(SLOT);
        ack(a);
        ExportRunView second = scheduled(SLOT.plus(Duration.ofDays(365)));

        assertThat(first.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(second.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(remote(second.location())).isEqualTo(HEADER + line(b, "2026-12-01T09:00:00Z", "A-2"));
        assertThat(files()).hasSize(2);
    }

    /**
     * Review Focus 1, its end: after the ack, a run with nothing new ends {@code Unchanged}. The destination is down for
     * it: a connection would have failed the run.
     */
    @Test
    void theNextRunWithNothingNewIsUnchanged() throws Exception {
        long a = decision("A-1", "2026-12-01T08:00:00Z");
        decision("A-2", "2026-12-01T09:00:00Z");
        try (TogglePort toggle = TogglePort.to(port)) {
            apply(export(path("decisions-${timestamp}.csv"), toggle.port(), CRON)).statusCode(200);
            toggle.up();
            scheduled(SLOT);
            ack(a);
            ExportRunView second = scheduled(SLOT.plus(Duration.ofDays(365)));
            toggle.down();

            ExportRunView third = scheduled(SLOT.plus(Duration.ofDays(730)));

            assertThat(third.status()).isEqualTo(ExportRunStatus.UNCHANGED);
            assertThat(third.sameAsRun()).isEqualTo(second.id());
            assertThat(third.sameAsLocation()).isEqualTo(second.location());
            assertThat(third.location()).isNull();
            assertThat(third.sha256()).isEqualTo(second.sha256());
            assertThat(third.rowCount()).isEqualTo(1);
            assertThat(third.generation()).isNull();
            assertThat(third.failureCode()).isNull();
            assertThat(files()).hasSize(2);
        }
    }

    /** An empty portfolio: the first run writes the header alone, the next one, with nothing open still, is Unchanged. */
    @Test
    void aHeaderOnlyFileAfterAHeaderOnlyFileIsUnchanged() throws Exception {
        apply(export(path("decisions-${timestamp}.csv"), port, CRON)).statusCode(200);

        ExportRunView first = scheduled(SLOT);
        ExportRunView second = scheduled(SLOT.plus(Duration.ofDays(365)));

        assertThat(first.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(first.rowCount()).isZero();
        assertThat(remote(first.location())).isEqualTo(HEADER);
        assertThat(second.status()).isEqualTo(ExportRunStatus.UNCHANGED);
        assertThat(second.sameAsRun()).isEqualTo(first.id());
        assertThat(second.rowCount()).isZero();
        assertThat(files()).hasSize(1);
    }

    @Test
    void aScheduledRunDelivers() throws Exception {
        long a = decision("A-1", "2026-12-01T08:00:00Z");
        apply(export(path("decisions-${timestamp}.csv"), port, CRON)).statusCode(200);

        scheduler.tick(SLOT.plusSeconds(90));

        UUID id = Jdbc.queryOne(adminDs, "scheduled run", "SELECT id FROM connector.export_run WHERE tenant_id = ? "
            + "AND export_name = ? AND occurrence = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
                ps.setObject(3, SLOT.atOffset(ZoneOffset.UTC));
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        ExportRunView run = settled(id);
        assertThat(run.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(run.trigger()).isEqualTo(ExportTrigger.SCHEDULE);
        assertThat(run.location()).isEqualTo(path("decisions-20990101T040000Z.csv"));
        assertThat(remote(run.location())).isEqualTo(HEADER + line(a, "2026-12-01T08:00:00Z", "A-1"));
    }

    @Test
    void aSecondHandRunOfTheSameBytesIsUnchangedNot409() throws Exception {
        decision("A-1", "2026-12-01T08:00:00Z");
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);
        ExportRunView first = settled(door("/runs"));

        ExportRunView again = settled(door("/runs"));

        assertThat(first.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(again.status()).isEqualTo(ExportRunStatus.UNCHANGED);
        assertThat(again.sameAsRun()).isEqualTo(first.id());
        assertThat(files()).hasSize(1);
    }

    /** Rulings 6: a retry keeps its original's artifact time, so it keeps its name. */
    @Test
    void aRetryKeepsItsName() throws Exception {
        decision("A-1", "2026-12-01T08:00:00Z");
        try (TogglePort toggle = TogglePort.to(port)) {
            apply(export(path("decisions-${timestamp}.csv"), toggle.port(), null)).statusCode(200);
            Instant at = Instant.parse("2026-12-09T10:11:12Z");
            ExportRunView failed = byHand(at);
            assertThat(failed.status()).isEqualTo(ExportRunStatus.FAILED);
            assertThat(failed.failureCode()).isEqualTo(ExportFailureCode.PUBLICATION);
            toggle.up();

            ExportRunView retry = settled(door("/runs/" + failed.id() + "/retry"));

            assertThat(retry.status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(retry.retryOf()).isEqualTo(failed.id());
            assertThat(retry.location()).isEqualTo(path("decisions-20261209T101112Z.csv"));
            assertThat(artifactTime(retry.id())).isEqualTo(at);
        }
    }

    /** A Failed run of {@link #EXPORT}, as an older definition left it: {@code source} is its source's columns. */
    /** A failed run of the Export as stored (#2394: the runs door reads only the stored Export's). */
    UUID failedRun(String sourceColumn, String sourceValue) {
        return Jdbc.queryOne(adminDs, "failed run", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, destination_kind, manifest_sha256, trigger, " + sourceColumn + ", artifact_time, "
            + "attempt, status, started_at, ended_at, failure_code, failure_reason) SELECT tenant_id, id, name, "
            + "'purchasing', 'sftp', 'x', 'manual', " + sourceValue + ", now(), 1, 'Failed', now(), now(), "
            + "'publication', 'down' FROM connector.export_manifest WHERE tenant_id = ? AND name = ? "
            + "RETURNING id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    ValidatableResponse retry(UUID run) {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/runs/" + run
            + "/retry").then();
    }

    @Test
    void aRunOfAnEntityIsNotRedoneAsDecisions() {
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);

        retry(failedRun("entity_name", "'Customer'")).statusCode(409).body("error",
            equalTo("export '" + EXPORT + "' now sends decisions: a run of an entity cannot be "
                + "redone"));
    }

    @Test
    void aRunOfDecisionsIsNotRedoneOnceTheExportReadsAnEntity() {
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);
        UUID run = failedRun("decisions, destination_sha256", "true, 'cd'");
        // the Export as an entity's apply leaves it; its yaml is not read before the refusal
        Jdbc.update(adminDs, "now an entity", "UPDATE connector.export_manifest SET entity_name = 'Customer', "
            + "source_decisions = NULL WHERE tenant_id = ? AND name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            });

        retry(run).statusCode(409).body("error", equalTo("export '" + EXPORT
            + "' no longer sends decisions: this run cannot be redone"));
    }

    @Test
    void aDifferentAddressIsNotUnchanged() throws Exception {
        decision("A-1", "2026-12-01T08:00:00Z");
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);
        ExportRunView first = byHand(Instant.parse("2026-12-09T10:00:00Z"));
        apply(export(path("other-${timestamp}.csv"), port, null)).statusCode(200);

        ExportRunView second = byHand(Instant.parse("2026-12-09T11:00:00Z"));

        assertThat(second.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(second.sha256()).isEqualTo(first.sha256());
        assertThat(second.location()).isEqualTo(path("other-20261209T110000Z.csv"));
        assertThat(remote(second.location())).isEqualTo(remote(first.location()));
    }

    /** One decision's long evidence never blocks the portfolio: it is in the file, and the same file is not sent again. */
    @Test
    void aLongNumberInTheEvidenceIsInTheFile() throws Exception {
        long id = decision("A-1", "2026-12-01T08:00:00Z");
        Jdbc.update(adminDs, "long number", "UPDATE core.event_outbox SET payload = jsonb_set(payload, '{evidence}', "
            + "jsonb_build_object('n', repeat('9', 2000)::numeric)) WHERE id = ?", ps -> ps.setLong(1, id));
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);

        ExportRunView first = byHand(Instant.parse("2026-12-09T10:00:00Z"));
        ExportRunView second = byHand(Instant.parse("2026-12-09T11:00:00Z"));

        assertThat(first.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(remote(first.location())).isEqualTo(HEADER + "\"" + id + "\",\"2026-12-01T08:00:00Z\",\"" + VIP
            + "\",,\"A-1\",\"A-1 is low\",\"{\"\"n\"\":" + "9".repeat(2000) + "}\"\r\n");
        assertThat(second.status()).isEqualTo(ExportRunStatus.UNCHANGED);
        assertThat(second.sameAsRun()).isEqualTo(first.id());
    }

    /** A stored definition that no longer reads fails its run, recorded as the entity and metric runs are: never a 500. */
    @ParameterizedTest
    @MethodSource("brokenDefinitions")
    void aDefinitionThatNoLongerReadsFailsTheRun(String from, String to) throws Exception {
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);
        String broken = Jdbc.queryOne(adminDs, "break", "UPDATE connector.export_manifest SET yaml_text = "
            + "CASE WHEN ? = '' THEN ? ELSE replace(yaml_text, ?, ?) END WHERE tenant_id = ? AND name = ? "
            + "RETURNING yaml_text", ps -> {
                ps.setString(1, from);
                ps.setString(2, to);
                ps.setString(3, from);
                ps.setString(4, to);
                ps.setLong(5, TENANT);
                ps.setString(6, EXPORT);
            }, rs -> rs.getString(1)).orElseThrow();
        String sentence = catchThrowable(() -> new ExportManifestParser().parse(broken)).getMessage();

        ExportRunView run = settled(door("/runs"));

        assertThat(run.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
        assertThat(run.failureReason()).isEqualTo(sentence).isNotBlank();
        assertThat(run.decisions()).isTrue();
    }

    /** The whole definition replaced by one that does not read; the file name without its {@code ${timestamp}}. */
    static Stream<Arguments> brokenDefinitions() {
        return Stream.of(
            Arguments.of("", "kind: Export"),
            Arguments.of("decisions-${timestamp}.csv", "decisions.csv"));
    }

    @Test
    void theExportListShowsItsProcesses() {
        apply(export(path("decisions-${timestamp}.csv"), port, null)).statusCode(200);
        List<Map<String, Object>> listed = given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports")
            .then().statusCode(200).extract().path("findAll { it.name == '" + EXPORT + "' }");
        assertThat(listed).hasSize(1);
        assertThat(listed.getFirst()).containsEntry("processes", List.of(VIP)).doesNotContainKey("metric");
        assertThat(listed.getFirst().get("entityName")).isNull();
    }

    Instant artifactTime(UUID runId) {
        return Jdbc.queryOne(adminDs, "artifact time", "SELECT artifact_time FROM connector.export_run WHERE id = ?",
            ps -> ps.setObject(1, runId), rs -> Jdbc.instant(rs, 1)).orElseThrow();
    }

    static final String ANCHOR = "(SELECT id FROM connector.export_run WHERE export_name = 'schema-dec-anchor' LIMIT 1)";

    /** A well-formed decisions run row, as SQL literals by column; a case overrides some (null removes the column). */
    static Map<String, String> decisionsRun(String export, String status) {
        Map<String, String> r = with(run(export, status), "trigger", "'manual'", "metric", null, "generation", null,
            "decisions", "true");
        if (status.equals("Unchanged")) r.put("same_as_run_id", ANCHOR);
        return r;
    }

    static Stream<Map<String, String>> malformedDecisionsRuns() {
        return Stream.of(
            with(decisionsRun("schema-dec-a", "Running"), "metric", "'coverage'"),
            with(decisionsRun("schema-dec-b", "Running"), "entity_name", "'Customer'"),
            with(decisionsRun("schema-dec-c", "Completed"), "generation", "741"),
            with(decisionsRun("schema-dec-d", "Completed"), "destination_sha256", null),
            with(decisionsRun("schema-dec-f", "Unchanged"), "same_as_run_id", null),
            with(decisionsRun("schema-dec-g", "Unchanged"), "location", "'/out/x.csv'"),
            with(decisionsRun("schema-dec-h", "Unchanged"), "destination_sha256", null),
            with(decisionsRun("schema-dec-i", "Unchanged"), "sha256", null),
            with(decisionsRun("schema-dec-j", "Unchanged"), "generation", "748"),
            with(decisionsRun("schema-dec-k", "Running"), "trigger", "'metric'"),
            with(decisionsRun("schema-dec-l", "Running"), "trigger", "'entry'"),
            with(decisionsRun("schema-dec-m", "Running"), "decisions", "false"));
    }

    void insert(Map<String, String> row) {
        Map<String, String> present = new LinkedHashMap<>();
        row.forEach((k, v) -> { if (v != null) present.put(k, v); });
        Jdbc.update(adminDs, "insert run", "INSERT INTO connector.export_run (" + String.join(", ", present.keySet())
            + ") VALUES (" + String.join(", ", present.values()) + ")", ps -> {});
    }

    void decisionsAnchor() {
        if (!Jdbc.exists(adminDs, "anchor?", "SELECT 1 FROM connector.export_run WHERE export_name = 'schema-dec-anchor'",
                ps -> {}))
            insert(decisionsRun("schema-dec-anchor", "Completed"));
    }

    @ParameterizedTest
    @MethodSource("malformedDecisionsRuns")
    void theLedgerRefusesAMalformedDecisionsRow(Map<String, String> row) {
        decisionsAnchor();
        assertThatThrownBy(() -> insert(row)).rootCause().hasMessageContaining("violates check constraint");
    }

    @Test
    void wellFormedDecisionsRowsInsert() {
        decisionsAnchor();
        insert(decisionsRun("schema-dec-ok-running", "Running"));
        // a run learns its address when it reads its definition: Running, it has none yet
        insert(with(decisionsRun("schema-dec-ok-unaddressed", "Running"), "destination_sha256", null));
        insert(decisionsRun("schema-dec-ok-completed", "Completed"));
        insert(decisionsRun("schema-dec-ok-unchanged", "Unchanged"));
        insert(with(decisionsRun("schema-dec-ok-scheduled", "Running"), "trigger", "'schedule'", "occurrence", "now()"));
        // a run failed before any address is still a decisions run
        insert(with(decisionsRun("schema-dec-ok-failed", "Running"), "status", "'Failed'", "ended_at", "now()",
            "failure_code", "'definition'", "failure_reason", "'gone'", "destination_sha256", null));
    }
}
