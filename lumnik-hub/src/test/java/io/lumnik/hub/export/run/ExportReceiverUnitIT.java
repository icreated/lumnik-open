package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;

/**
 * #2508: a column of an Export may say its receiver's unit, and the hub delivers it converted, to a real destination.
 * An Entity's move the Export still converts leaves it running, in its receiver's unit; one it cannot convert
 * suspends it (#2485); an Export over a column it cannot convert is refused at its apply.
 */
@QuarkusTest
class ExportReceiverUnitIT {

    private static final String USER = "lumi";
    private static final String PASS = "lumipass";
    private static final String PASS_ENV = "EXPORT_RECEIVER_UNIT_SFTP_PASS";
    private static final String POUNDS = "\"code\",\"POIDS_LB\"\r\n\"A\",\"2.20\"\r\n\"B\",\"5.51\"\r\n";
    private static GenericContainer<?> sftp;
    private static int port;
    private static String fingerprint;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ExportRunner runner;
    @Inject TestSecrets testSecrets;

    private String target;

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

    private static String entity(String weightUnit, String sourceUnits) {
        return """
            kind: Entity
            name: ExportRecv2508
            match: [code]
            scopes: [sales]
            columns:
              weight: { unit: %s }
              chlore: { unit: "{chlore_unite}" }
              note: { unit: kg }
            sources:
              - table: t_exportrecv_erp
                map: { code: code, weight: weight, chlore: chlore, chlore_unite: chlore_unite, note: note }
            %s""".formatted(weightUnit, sourceUnits);
    }

    private String export(String name, String columns, String filter) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: %s
            spec:
              scope: sales
              source:
                entity: ExportRecv2508
              columns:
            %s
            %s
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
            """.formatted(name, columns.indent(4).stripTrailing(), filter.isEmpty() ? "" : "  filter: " + filter,
            port, USER, target, PASS_ENV, fingerprint);
    }

    private String pounds() {
        return export("er-lb", """
            - code
            - name: weight
              as: POIDS_LB
              unit: lb
              format:
                - format-number: { scale: 2 }
            """, "");
    }

    @BeforeEach
    void entityAndExport() throws Exception {
        clean();
        target = "recv-" + UUID.randomUUID() + ".csv";
        testSecrets.put(1L, PASS_ENV, PASS, List.of("sales"));
        EntitySourceTableFixture.create(adminDs, "t_exportrecv_erp", "v_exportrecv2508", "code", "weight numeric",
            "chlore numeric", "chlore_unite", "note");
        execSql(adminDs, "INSERT INTO connector.t_exportrecv_erp VALUES (1, 'A', 1, 2, 'g/L', '4'), "
            + "(1, 'B', 2.5, 3, 'mg/L', 'n/a')");
        apply("/api/entities/apply", entity("kg", "")).statusCode(200);
    }

    @AfterEach
    void clean() {
        for (String sql : List.of("DELETE FROM connector.export_run WHERE export_name LIKE 'er-%'",
                "DELETE FROM connector.export_manifest WHERE name LIKE 'er-%'",
                "DELETE FROM connector.entity_manifest WHERE name = 'exportrecv2508'",
                "DROP VIEW IF EXISTS connector.v_exportrecv2508", "DROP TABLE IF EXISTS connector.t_exportrecv_erp",
                "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1"))
            execSql(adminDs, sql);
    }

    @Test
    void aColumnIsDeliveredInItsReceiversUnit() throws Exception {
        apply("/api/exports/apply", pounds()).statusCode(200);
        assertThat(run("er-lb")).isEqualTo("Completed: ");
        assertThat(remote()).isEqualTo(POUNDS);   // 1 kg is 2.2046… lb, 2.5 kg 5.5115… lb
    }

    /** #2541: a column in the tenant's own unit, a half-kilo: 1 kg is 2 of them, 2.5 kg 5 — in its owner's units. */
    @Test
    void aColumnIsDeliveredInTheTenantsOwnUnit() throws Exception {
        execSql(adminDs, "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) VALUES ('halves', "
            + "'apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: halves }\nspec:\n  units:\n"
            + "    demi: { is: 0.5 kg }\n', 1)");
        apply("/api/exports/apply", export("er-demi", "- code\n- { name: weight, unit: demi }\n", "")).statusCode(200);
        assertThat(run("er-demi")).isEqualTo("Completed: ");
        assertThat(remote()).isEqualTo("\"code\",\"weight\"\r\n\"A\",\"2\"\r\n\"B\",\"5\"\r\n");
    }

    /** A unit read from each row, held to one by a filter: that unit, converted. */
    @Test
    void aUnitReadPerRowAndHeldByAFilterIsConverted() throws Exception {
        apply("/api/exports/apply", export("er-chlore", "- code\n- { name: chlore, unit: mg/L }\n",
            "[{ column: chlore_unite, equals: g/L }]")).statusCode(200);
        assertThat(run("er-chlore")).isEqualTo("Completed: ");
        assertThat(remote()).isEqualTo("\"code\",\"chlore\"\r\n\"A\",\"2000\"\r\n");   // 2 g/L
    }

    /** kg to t, its source still writing kg: the Export still converts — not suspended, the next file still in lb. */
    @Test
    void anEntityMovingToAUnitTheExportStillConvertsLeavesItRunning() throws Exception {
        apply("/api/exports/apply", pounds()).statusCode(200);
        apply("/api/entities/apply", entity("t", "    units: { weight: kg }\n")).statusCode(200)
            .body("warnings", nullValue());
        given().header("X-Tenant-Id", "1").get("/api/exports").then().statusCode(200)
            .body("find { it.name == 'er-lb' }.unitSuspended", nullValue());
        assertThat(run("er-lb")).isEqualTo("Completed: ");
        assertThat(remote()).isEqualTo(POUNDS);
    }

    /** kg to m: no conversion into lb — suspended, as any Export a unit moved under (#2485). */
    @Test
    void anEntityMovingToAUnitTheExportCannotConvertSuspendsIt() {
        apply("/api/exports/apply", pounds()).statusCode(200);
        apply("/api/entities/apply", entity("m", "")).statusCode(200).body("warnings", hasItem(
            "export 'er-lb' is suspended: the unit of weight changed, from kg to m — apply it again once its receiver "
                + "expects the new unit"));
    }

    /** A filter's values are written in the column's unit: a column filtered on is judged as any, converted or not. */
    @Test
    void anEntityMovingAColumnTheExportFiltersOnSuspendsItEvenConverted() {
        apply("/api/exports/apply", export("er-heavy", "- code\n- { name: weight, unit: lb }\n",
            "[{ column: weight, equals: \"1\" }]")).statusCode(200);
        apply("/api/entities/apply", entity("t", "    units: { weight: kg }\n")).statusCode(200).body("warnings",
            hasItem("export 'er-heavy' is suspended: the unit of weight changed, from kg to t — apply it again once its "
                + "receiver expects the new unit"));
    }

    @Test
    void anExportOverAColumnItCannotConvertIsRefusedAtItsApply() {
        apply("/api/exports/apply", pounds().replace("unit: lb", "unit: m")).statusCode(400).body("error", equalTo(
            "spec.columns[1].unit: weight holds kg — kg is a mass and m a length: one cannot become the other"));
    }

    /** A column read as text would be cast to a number cell by cell: refused before any run, in words. */
    @Test
    void anExportConvertingAColumnThatIsNoNumberIsRefusedAtItsApply() {
        apply("/api/exports/apply", export("er-note", "- code\n- { name: note, unit: lb }\n", "")).statusCode(400)
            .body("error", equalTo("spec.columns[1].unit: note is not a number in the view of entity ExportRecv2508: "
                + "type it in its connector, or let a source convert it (units)"));
    }

    /** {@code status: failure_reason} of a run by hand once it ended; 60 seconds at most. */
    private String run(String export) throws InterruptedException {
        StartResult started = runner.start(ExportRunRequest.manual(1L, export, 7L));
        assertThat(started).isInstanceOf(StartResult.Started.class);
        UUID runId = ((StartResult.Started) started).runId();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (true) {
            Optional<String> ended = Jdbc.queryOne(adminDs, "ExportReceiverUnitIT.ended", "SELECT status || ': ' || "
                + "coalesce(failure_reason, '') FROM connector.export_run WHERE id = ? AND status NOT IN ('Queued', "
                + "'Running')", ps -> ps.setObject(1, runId), rs -> rs.getString(1));
            if (ended.isPresent()) return ended.get();
            if (System.nanoTime() > deadline) throw new AssertionError("run " + runId + " never ended");
            Thread.sleep(50);
        }
    }

    private String remote() throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            String path = "/out/" + target;
            return h.exists(path) ? h.get(path) : null;
        }
    }

    private static ValidatableResponse apply(String door, String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml; charset=UTF-8").body(yaml).post(door).then().log().ifValidationFails();
    }
}
