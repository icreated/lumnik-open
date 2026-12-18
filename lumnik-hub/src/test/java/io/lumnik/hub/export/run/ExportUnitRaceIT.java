package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2485 (review of #2505): a run claimed before an Entity's apply moved a unit reads its snapshot under the Entity's
 * shared definition lock and asks the suspension there — the apply is waited for, and the run delivers nothing. A real
 * SFTP destination: the run must reach its read, which comes after the destination opens.
 */
@QuarkusTest
class ExportUnitRaceIT {

    private static final String USER = "lumi";
    private static final String PASS = "lumipass";
    private static final String PASS_ENV = "EXPORT_UNIT_RACE_SFTP_PASS";
    private static final String CAUSE = "the unit of weight changed, from kg to t";
    private static GenericContainer<?> sftp;
    private static int port;
    private static String fingerprint;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ExportRunner runner;
    @Inject TestSecrets testSecrets;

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
    void entityAndExport() throws Exception {
        clean();
        testSecrets.put(1L, PASS_ENV, PASS, List.of("sales"));
        EntitySourceTableFixture.create(adminDs, "t_exportrace_erp", "v_exportrace2485", "code", "weight");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml").body("""
            kind: Entity
            name: ExportRace2485
            match: [code]
            scopes: [sales]
            columns:
              weight: { unit: kg }
            sources:
              - table: t_exportrace_erp
                map: { code: code, weight: weight }
            """).post("/api/entities/apply").then().statusCode(200);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml").body("""
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: eu-race
            spec:
              scope: sales
              source:
                entity: ExportRace2485
              columns: [code, weight]
              order: [code]
              format:
                kind: csv
              destination:
                kind: sftp
                host: localhost
                port: %d
                user: %s
                path: /out/race-%s.csv
                password_env: %s
                host_key_fingerprint: "%s"
              mode: snapshot
            """.formatted(port, USER, UUID.randomUUID(), PASS_ENV, fingerprint))
            .post("/api/exports/apply").then().statusCode(200);
    }

    @AfterEach
    void clean() {
        for (String sql : List.of("DELETE FROM connector.export_run WHERE export_name = 'eu-race'",
                "DELETE FROM connector.export_manifest WHERE name = 'eu-race'",
                "DELETE FROM connector.entity_manifest WHERE name = 'exportrace2485'"))
            Jdbc.update(adminDs, "ExportUnitRaceIT.clean", sql, ps -> {});
    }

    @Test
    void aRunReadingAcrossAnEntitysApplyThatMovesAUnitDeliversNothing() throws Exception {
        UUID runId = acrossAnApply(apply -> ExportManifestStore.suspendForUnit(apply, 1L, "eu-race", CAUSE));
        assertThat(awaitEnded(runId)).isEqualTo("Failed: export 'eu-race' is suspended: " + CAUSE
            + " — apply it again once its receiver expects the new unit");
    }

    /**
     * The Entity applied in t and the suspension already lifted by a re-apply of the Export, both after this run read
     * its definition: it resolved its columns against kg, and delivers nothing.
     */
    @Test
    void aRunReadingAcrossAnEntitysApplyItDidNotResolveDeliversNothing() throws Exception {
        UUID runId = acrossAnApply(apply -> Jdbc.update(apply, "ExportUnitRaceIT.rewrite", "UPDATE "
            + "connector.entity_manifest SET yaml_text = replace(yaml_text, 'unit: kg', 'unit: t') "
            + "WHERE name = 'exportrace2485'", ps -> {}));
        assertThat(awaitEnded(runId))
            .isEqualTo("Failed: entity ExportRace2485 was applied while this run started: run it again");
    }

    /**
     * #2516 review: a unit moved and the suspension already lifted by a re-apply of the Export to another destination,
     * both after this run was claimed — as a metric's apply suspends it, a joined column's figures then published in the
     * new unit. The acknowledgement is the new definition's, never this run's: it was claimed against the old one, and
     * delivers nothing, whether it asks before its snapshot or after it.
     */
    @Test
    void aRunClaimedBeforeASuspensionLiftedByAReapplyDeliversNothing() throws Exception {
        UUID runId = acrossAnApply(apply -> {
            ExportManifestStore.suspendForUnit(apply, 1L, "eu-race", CAUSE);
            Jdbc.update(apply, "ExportUnitRaceIT.reapply", "UPDATE connector.export_manifest SET yaml_text = "
                + "replace(yaml_text, '/out/race-', '/out/elsewhere-'), unit_suspended = NULL WHERE tenant_id = 1 "
                + "AND name = 'eu-race'", ps -> {});
        });
        assertThat(awaitEnded(runId)).isEqualTo("Failed: export 'eu-race' was suspended and applied again while this "
            + "run started: run it again");
    }

    /**
     * A run started while an Entity's apply holds the definition: once it waits on it before it reads, {@code apply}
     * does its work in that transaction and commits. The run's id.
     */
    private UUID acrossAnApply(Jdbc.TxBody apply) throws Exception {
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            EntityDefinitionLock.exclusive(held, "exportrace2485");   // an Entity's apply, holding its definition
            Instant now = Instant.now();
            StartResult started = runner.start(new ExportRunRequest(1L, "eu-race", new RunCause.Scheduled(now), null,
                now, 1, null));
            assertThat(started).isInstanceOf(StartResult.Started.class);
            LockWaits.awaitBlockedBy(adminDs, held);   // the run waits on it before it reads
            apply.run(held);
            held.commit();
            return ((StartResult.Started) started).runId();
        }
    }

    /** {@code status: failure_reason} of the run once it ended; 30 seconds at most. */
    private String awaitEnded(UUID runId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            Optional<String> ended = Jdbc.queryOne(adminDs, "ExportUnitRaceIT.ended", "SELECT status || ': ' || "
                + "coalesce(failure_reason, '') FROM connector.export_run WHERE id = ? AND status NOT IN ('Queued', "
                + "'Running')", ps -> ps.setObject(1, runId), rs -> rs.getString(1));
            if (ended.isPresent()) return ended.get();
            if (System.nanoTime() > deadline) throw new AssertionError("run " + runId + " never ended");
            Thread.sleep(50);
        }
    }
}
