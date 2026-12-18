package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.ExportManifestFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * #2485: an Export never delivers values whose unit changed under its receiver. An Entity's apply that moves the unit
 * of a column an Export delivers (or filters on) suspends it — the caller's tenant's named in the answer, another's in
 * its own trail. The suspension is the Export's own: every run's claim reads it, and only a re-apply clears it.
 */
@QuarkusTest
class ExportUnitSuspensionIT {

    private static final String ENTITY = "ExportUnit2485";
    private static final String CAUSE = "the unit of weight changed, from kg to t";
    private static final String GESTURE = " — apply it again once its receiver expects the new unit";
    private static final String UNKNOWN = "entity ExportUnit2485 was applied with no stored definition to compare its "
        + "units with (deleted before, or one this hub cannot read)";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ExportScheduler scheduler;
    @Inject ExportRunner runner;

    private static String entity(String unit) {
        return """
            kind: Entity
            name: ExportUnit2485
            match: [code]
            scopes: [sales]
            %ssources:
              - table: t_exportunit_erp
                map: { code: code, weight: weight, grade: grade }
            """.formatted(unit == null ? "" : "columns:\n  weight: { unit: " + unit + " }\n");
    }

    private static String export(String name, String columns) {
        return ExportManifestFixture.sftpManifest(name, "sales", ENTITY, columns);
    }

    @BeforeEach
    void entityAndExports() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, "t_exportunit_erp", "v_exportunit2485", "code", "weight", "grade");
        applyEntity(1L, entity("kg")).statusCode(200);
        applyExport(export("eu-weights", "code, weight")).statusCode(200);
        applyExport(export("eu-grades", "code, grade")).statusCode(200);
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM connector.export_queue_hold WHERE export_name LIKE 'eu-%'");
        exec("DELETE FROM connector.export_run WHERE export_name LIKE 'eu-%'");
        exec("DELETE FROM connector.export_manifest WHERE name LIKE 'eu-%'");
        exec("DELETE FROM connector.entity_manifest WHERE name = 'exportunit2485'");
    }

    @Test
    void aUnitMovedUnderAnExportSuspendsItAndTheApplySaysSo() {
        applyEntity(1L, entity("t")).statusCode(200)
            .body("warnings", hasItem("export 'eu-weights' is suspended: " + CAUSE + GESTURE));
        assertThat(suspended(1L, "eu-weights")).contains(CAUSE);
        assertThat(suspended(1L, "eu-grades")).as("it delivers no column whose unit moved").isEmpty();
        given().header("X-Tenant-Id", "1").get("/api/exports").then().statusCode(200)
            .body("find { it.name == 'eu-weights' }.unitSuspended", is(CAUSE))
            .body("find { it.name == 'eu-grades' }.unitSuspended", nullValue());
    }

    /** An Entity's name is one whatever its case: re-applied as EXPORTUNIT2485, its Exports are still judged. */
    @Test
    void anEntityAppliedAgainInAnotherCaseStillSuspendsItsExports() {
        applyEntity(1L, entity("t").replace("name: ExportUnit2485", "name: EXPORTUNIT2485")).statusCode(200);
        assertThat(suspended(1L, "eu-weights")).contains(CAUSE);
    }

    /**
     * An Export outlives its Entity's delete. Applied again, the Entity has no stored definition to compare its units
     * with: every Export left over it is suspended, whatever it reads — the units it delivers are not known unchanged.
     */
    @Test
    void anEntityDeletedThenAppliedAgainSuspendsTheExportsLeftOverIt() {
        given().headers(TestIdentity.tenantAndUser(1)).delete("/api/entities/" + ENTITY).then().statusCode(204);
        applyEntity(1L, entity("t")).statusCode(200)
            .body("warnings", hasItem("export 'eu-weights' is suspended: " + UNKNOWN + GESTURE));
        assertThat(suspended(1L, "eu-weights")).contains(UNKNOWN);
        assertThat(suspended(1L, "eu-grades")).contains(UNKNOWN);
    }

    /** The same when the stored definition is one this hub cannot read. */
    @Test
    void anEntityAppliedOverADefinitionThisHubCannotReadSuspendsItsExports() {
        exec("UPDATE connector.entity_manifest SET yaml_text = 'kind: [' WHERE name = 'exportunit2485'");
        applyEntity(1L, entity("kg")).statusCode(200);
        assertThat(suspended(1L, "eu-weights")).contains(UNKNOWN);
    }

    /** resume does not acknowledge a new contract, nor does a run: a re-apply of the Export does. */
    @Test
    void aUnitSuspensionIsReleasedByAReApplyOnly() {
        applyEntity(1L, entity("t")).statusCode(200);
        given().header("X-Tenant-Id", "1").post("/api/exports/eu-weights/resume").then().statusCode(409)
            .body("error", is("export 'eu-weights' is suspended: " + CAUSE + GESTURE));
        given().headers(TestIdentity.tenantAndUser(1)).post("/api/exports/eu-weights/runs").then().statusCode(409)
            .body("error", is("export 'eu-weights' is suspended: " + CAUSE + GESTURE));
        assertThat(suspended(1L, "eu-weights")).isPresent();
        applyExport(export("eu-weights", "code, weight")).statusCode(200).body("unitSuspension", is(CAUSE));
        assertThat(suspended(1L, "eu-weights")).isEmpty();
    }

    /**
     * An Export's re-apply is checked against the Entity as stored, under its shared definition lock: one read before an
     * Entity's apply moved a unit is refused, never acknowledging a unit it was not checked against.
     */
    @Test
    void anExportAppliedOverAnEntityWrittenMeanwhileIsRefused() {
        // the definition stored, moved past what the hub read: as an Entity's apply committing between the two
        exec("UPDATE connector.entity_manifest SET yaml_text = replace(yaml_text, 'unit: kg', 'unit: t') "
            + "WHERE name = 'exportunit2485'");
        applyExport(export("eu-weights", "code, weight")).statusCode(409)
            .body("error", is("Entity ExportUnit2485 was applied while this export was: apply the export again"));
    }

    /** Every start claims its run, and the claim reads the suspension: scheduled, by hand, a retry — none runs. */
    @Test
    void theClaimRefusesASuspendedExport() {
        applyEntity(1L, entity("t")).statusCode(200);
        Instant now = Instant.now();
        assertThat(runner.start(new ExportRunRequest(1L, "eu-weights", new RunCause.Scheduled(now), null, now, 1, null)))
            .isEqualTo(new StartResult.Suspended(CAUSE));
    }

    /** The same unit, and a unit given where there was none, move no number: nothing is judged. */
    @Test
    void noUnitMovedSuspendsNothing() {
        applyEntity(1L, entity("kg")).statusCode(200).body("warnings", not(hasItem(startsWith("export "))));
        applyEntity(1L, entity(null)).statusCode(200);   // kg dropped: a move
        applyExport(export("eu-weights", "code, weight")).statusCode(200);   // the receiver reads no unit now
        applyEntity(1L, entity("kg")).statusCode(200);   // a unit given where there was none
        assertThat(suspended(1L, "eu-weights")).isEmpty();
    }

    /** One hold for every Export: a scheduled one suspended is no longer due. */
    @Test
    void aSuspendedScheduledExportIsNotScheduled() {
        applyExport(export("eu-weights", "code, weight").replace("mode: snapshot",
            "mode: snapshot\n  schedule: \"0 3 * * *\"")).statusCode(200);
        assertThat(scheduled("eu-weights")).isTrue();
        applyEntity(1L, entity("t")).statusCode(200);
        assertThat(scheduled("eu-weights")).isFalse();
    }

    /** A destination's hold is its own: a delivery's reaction — a failure, a success — leaves a unit suspension. */
    @Test
    void aDeliveryReactionLeavesAUnitSuspension() throws Exception {
        applyEntity(1L, entity("t")).statusCode(200);
        try (Connection c = adminDs.getConnection()) {
            ExportQueueHold.hold(c, 1L, "eu-weights", UUID.randomUUID(), QueueReaction.PAUSE);
            ExportQueueHold.release(c, 1L, "eu-weights");
        }
        assertThat(suspended(1L, "eu-weights")).contains(CAUSE);
    }

    /** On a shared Entity, the hub's apply suspends another tenant's Export: never named, audited in its trail. */
    @Test
    void aSharedEntitysUnitMoveSuspendsAnotherTenantsExport() throws Exception {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        clean();
        EntitySourceTableFixture.create(adminDs, hub, "t_exportunit_erp", "v_exportunit2485", "code", "weight", "grade");
        RegisteredTables.register(adminDs, 1L, "t_exportunit_erp");
        applyEntity(hub, entity("kg")).statusCode(200);
        applyExport(export("eu-weights", "code, weight")).statusCode(200);
        Timestamp since = Jdbc.queryOne(adminDs, "ExportUnitSuspensionIT.now", "SELECT clock_timestamp()",
            ps -> {}, rs -> rs.getTimestamp(1)).orElseThrow();
        applyEntity(hub, entity("t")).statusCode(200)
            .body("warnings", not(hasItem(containsString("eu-weights"))));
        assertThat(suspended(1L, "eu-weights")).contains(CAUSE);
        assertThat(Jdbc.query(adminDs, "ExportUnitSuspensionIT.audit", "SELECT changes->>'reason' FROM core.audit_outbox "
            + "WHERE tenant_id = 1 AND entity_type = 'Export' AND entity_key = 'eu-weights' AND operation = 'UPDATE' "
            + "AND created_at >= ?", ps -> ps.setTimestamp(1, since), rs -> rs.getString(1)))
            .containsExactly(CAUSE + GESTURE);
    }

    private ValidatableResponse applyEntity(long tenant, String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(tenant))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then();
    }

    private ValidatableResponse applyExport(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(yaml)
            .post("/api/exports/apply").then();
    }

    /** Why the Export is suspended, a unit having moved under it; empty while it is not. */
    private Optional<String> suspended(long tenant, String export) {
        try (Connection c = adminDs.getConnection()) {
            return ExportManifestStore.unitSuspended(c, tenant, export);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean scheduled(String export) {
        return scheduler.scheduled().stream().anyMatch(e -> e.tenantId() == 1L && e.name().equals(export));
    }

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
