package io.lumnik.hub.entity;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * #2316: a Workflow over an Entity's view keeps watching columns the Entity's rows hold. An Entity re-apply that would
 * make its status, key, order or due date a column joined from a metric or a formula is refused, {@code 409}, naming
 * the Workflow and the column, as the Workflow's own apply refuses one (#2288, #2300). A disabled Workflow is not
 * judged: its enable is. On a shared Entity, another tenant's Workflow never refuses the hub's apply: it is disabled,
 * with the reason its tenant reads in its workflow list (the precedent #2304 set for a row Process).
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityReapplyWorkflowIT {

    private static final long HUB = DeploymentTenancy.HUBADMIN_TENANT;
    private static final long T2 = 2L;
    private static final String WORKFLOW = "ef-suivi";
    /** A second Workflow, on the rank: a column has one lifecycle. */
    private static final String RANKED = "ef-rang";
    private static final UUID VENTES_WRITER = UUID.fromString("23160000-0000-0000-0000-000000000001");

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject EntityRegistry registry;
    @Inject MetricViewCompiler metrics;
    @Inject SchemaCardStore cards;

    private EntityFormulaFixture fixture;

    @BeforeEach
    void seed() throws Exception {
        fixture = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        clean();
        fixture.seed(List.of(T2));
        execSql(adminDs, "ALTER TABLE connector.t_ef_commerciaux ADD COLUMN statut text, ADD COLUMN dossier text, "
            + "ADD COLUMN rang integer, ADD COLUMN echeance date");
        applyEntity(entity(Map.of(), "")).statusCode(200);
        for (long tenant : new long[] {HUB, T2})
            cards.save(tenant, "registry", new SchemaCard("ventes", List.of(new SchemaCard.Table(
                "connector.v_efcommercial", "EfCommercial", List.of(new SchemaCard.Column("statut", "text", "Statut"))))));
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE name IN ('" + WORKFLOW + "', '" + RANKED + "')");
        fixture.drop();
    }

    /**
     * The commercial, its own columns mapped from its source but those in {@code moved}: each joined from
     * {@code ef_encaisse} ({@code joined}) or declared as a formula ({@code formula}). {@code more} adds lines to its
     * joins.
     */
    private static String entity(Map<String, String> moved, String more) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String column : List.of("matricule", "commercial", "statut", "dossier", "rang", "echeance"))
            if (!moved.containsKey(column)) map.put(column, column);
        StringBuilder yaml = new StringBuilder("""
            kind: Entity
            name: EfCommercial
            scopes: [ventes]
            match: [matricule]
            sources:
              - table: t_ef_commerciaux
                map: { %s }
            joins:
              - metric: ef_ventes
                on: { commercial: commercial }
                map: { ca: ca, avoirs: avoirs }
            """.formatted(String.join(", ", map.keySet().stream().map(c -> c + ": " + c).toList())));
        yaml.append(more);
        moved.forEach((column, how) -> {
            if (how.equals("joined"))
                yaml.append("""
                      - metric: ef_encaisse
                        on: { commercial: commercial }
                        map: { encaissements: %s }
                    """.formatted(column));
        });
        if (moved.containsValue("formula")) {
            yaml.append("formulas:\n");
            moved.forEach((column, how) -> {
                if (how.equals("formula")) yaml.append("  ").append(column).append(": { formula: \"ca - avoirs\", unit: EUR }\n");
            });
        }
        return yaml.toString();
    }

    private ValidatableResponse applyEntity(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(HUB))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then();
    }

    private void applyWorkflow(long tenant) {
        applyWorkflow(tenant, "statut", "ventes", "").statusCode(200);
    }

    /** The Workflow watching {@code status}, keyed by dossier, ordered by rang, due on echeance; {@code more} ends spec. */
    private ValidatableResponse applyWorkflow(long tenant, String status, String scope, String more) {
        return applyWorkflow(tenant, status, "rang", scope, more);
    }

    /** {@link #applyWorkflow(long, String, String, String)} ordered by {@code order}. */
    private ValidatableResponse applyWorkflow(long tenant, String status, String order, String scope, String more) {
        return applyWorkflow(tenant, workflow(status, order, scope, more));
    }

    private ValidatableResponse applyWorkflow(long tenant, String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(tenant))
            .contentType("application/yaml").body(yaml).post("/api/workflows/apply").then();
    }

    private static String workflow(String status, String order, String scope, String more) {
        return """
                apiVersion: apps.lumnik.io/v1
                kind: Workflow
                metadata: { name: %s }
                spec:
                  scope: %s
                  provenance: declared
                  on: { table: connector.v_efcommercial, column: %s, key: dossier, order: %s }
                  due: { column: echeance, states: ["A"] }
                  states:
                    - { code: "A", initial: true }
                    - { code: "B", terminal: true }
                  transitions:
                    - { from: ["A"], to: "B" }
                """.formatted(WORKFLOW, scope, status, order) + more;
    }

    private ValidatableResponse setEnabled(long tenant, boolean enabled) {
        return given().header("X-Tenant-Id", String.valueOf(tenant)).contentType(ContentType.JSON)
            .body("{\"enabled\": " + enabled + "}").put("/api/workflows/" + WORKFLOW + "/enabled").then();
    }

    private String storedEntity() {
        return Jdbc.queryOne(adminDs, "EntityReapplyWorkflowIT.stored", "SELECT yaml_text FROM connector.entity_manifest "
            + "WHERE name = 'efcommercial'", ps -> {}, rs -> rs.getString(1)).orElseThrow();
    }

    /** Each column the Workflow watches, made a joined metric column or a formula: refused, the Entity as it was. */
    @ParameterizedTest
    @CsvSource({
        "statut, joined", "dossier, joined", "rang, joined", "echeance, joined",
        "statut, formula", "dossier, formula", "rang, formula", "echeance, formula"})
    void aWatchedColumnMadeAFigureComputedElsewhereRefusesTheApply(String column, String how) {
        applyWorkflow(HUB);
        String before = storedEntity();
        applyEntity(entity(Map.of(column, how), "")).statusCode(409)
            .body("error", Matchers.containsString("workflow " + WORKFLOW))
            .body("error", Matchers.containsString("'" + column + "'"))
            .body("error", Matchers.containsString(how.equals("joined") ? "metric ef_encaisse" : "a formula"));
        assertThat(storedEntity()).isEqualTo(before);
    }

    /** The refusal docs/entities-metric-joins.md quotes, whole. */
    @Test
    void theRefusalReadsAsTheDocsQuoteIt() {
        applyWorkflow(HUB);
        applyEntity(entity(Map.of("statut", "joined"), "")).statusCode(409).body("error", Matchers.equalTo(
            "entity EfCommercial would make a column a workflow watches a figure computed elsewhere: workflow ef-suivi "
                + "watches 'statut', which it would join from metric ef_encaisse — a workflow does not watch a metric's "
                + "columns or a formula yet: keep the column as the entity's rows hold it, or disable or delete the "
                + "workflow first"));
    }

    /**
     * #2412: each column the Workflow watches, dropped from the Entity: refused, naming the Workflow and the column, the
     * Entity as it was. Its sweeps would read a column its view no longer holds, while the Workflow says it is enabled.
     */
    @ParameterizedTest
    @CsvSource({"statut", "dossier", "rang", "echeance"})
    void aWatchedColumnDroppedRefusesTheApply(String column) {
        applyWorkflow(HUB);
        String before = storedEntity();
        applyEntity(entity(Map.of(column, "dropped"), "")).statusCode(409).body("error", Matchers.equalTo(
            "entity EfCommercial would not hold a column a workflow watches: workflow " + WORKFLOW + " watches '" + column
                + "' — keep the column in the entity, or disable or delete the workflow first"));
        assertThat(storedEntity()).isEqualTo(before);
    }

    /** What a Workflow watching {@code statut} is told once the Entity no longer holds it: the gesture follows. */
    private static final String STATUT_GONE = "spec: 'statut' is not a column of connector.v_efcommercial — apply it "
        + "again on a column the entity's rows hold, or enable it once the entity holds it again";

    /** #2412: a disabled Workflow is not judged by the Entity's apply; its enable is, until the column is back. */
    @Test
    void aDisabledWorkflowWatchingADroppedColumnIsJudgedAtItsEnable() {
        applyWorkflow(HUB);
        setEnabled(HUB, false).statusCode(200);
        applyEntity(entity(Map.of("statut", "dropped"), "")).statusCode(200);
        setEnabled(HUB, true).statusCode(409)
            .body("error", Matchers.equalTo("workflow " + WORKFLOW + " cannot be enabled: " + STATUT_GONE));
        applyEntity(entity(Map.of(), "")).statusCode(200);
        setEnabled(HUB, true).statusCode(200);
    }

    /**
     * #2412: on a shared Entity, another tenant's Workflow watching a column the hub's apply drops does not refuse it: it
     * is disabled, and says why; its enable waits for the column.
     */
    @Test
    void anotherTenantsWorkflowWatchingADroppedColumnIsDisabled() {
        applyWorkflow(T2);
        applyEntity(entity(Map.of("statut", "dropped"), "")).statusCode(200);
        listed(T2).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(false))
            .body("find { it.name == '" + WORKFLOW + "' }.reason", Matchers.equalTo(
                "an apply of entity EfCommercial disabled it: " + STATUT_GONE));
        setEnabled(T2, true).statusCode(409);
        applyEntity(entity(Map.of(), "")).statusCode(200);
        setEnabled(T2, true).statusCode(200);
    }

    /**
     * #2746: the Entity deleted, its view goes: every enabled Workflow on it, of any tenant for a shared one, is disabled
     * with the delete and says why. Its enable waits for the Entity, which enables none when it is applied again.
     */
    @Test
    void anEntitysDeleteDisablesTheWorkflowsOnItsView() {
        applyWorkflow(HUB);
        applyWorkflow(T2);
        given().header("X-Tenant-Id", String.valueOf(HUB)).delete("/api/entities/EfCommercial").then().statusCode(204);
        for (long tenant : new long[] {HUB, T2}) {
            listed(tenant).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(false))
                .body("find { it.name == '" + WORKFLOW + "' }.reason", Matchers.equalTo(
                    "entity EfCommercial was deleted — apply the entity again, then enable it"));
        }
        for (long tenant : new long[] {HUB, T2}) {
            setEnabled(tenant, true).statusCode(409).body("error", Matchers.equalTo(NO_ENTITY));
            listed(tenant).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(false))
                .body("find { it.name == '" + WORKFLOW + "' }.reason", Matchers.startsWith("entity EfCommercial was deleted"));
        }
        applyEntity(entity(Map.of(), "")).statusCode(200);
        for (long tenant : new long[] {HUB, T2}) {
            listed(tenant).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(false));
            setEnabled(tenant, true).statusCode(200);
            listed(tenant).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(true))
                .body("find { it.name == '" + WORKFLOW + "' }.reason", Matchers.nullValue());
        }
    }

    private static final String NO_ENTITY = "workflow " + WORKFLOW + " cannot be enabled: no Entity is stored under "
        + "connector.v_efcommercial — apply the entity, then enable it";

    /** A lifecycle may be declared before its Entity: its apply asks for none. Turned off, it waits for it. */
    @Test
    void aWorkflowIsDeclaredBeforeItsEntityAndEnabledOnceItIsThere() {
        given().header("X-Tenant-Id", String.valueOf(HUB)).delete("/api/entities/EfCommercial").then().statusCode(204);
        applyWorkflow(HUB);
        listed(HUB).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(true));

        setEnabled(HUB, true).statusCode(200);   // on already: nothing changes, nothing is refused
        listed(HUB).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(true));

        setEnabled(HUB, false).statusCode(200);
        setEnabled(HUB, true).statusCode(409).body("error", Matchers.equalTo(NO_ENTITY));

        applyEntity(entity(Map.of(), "")).statusCode(200);
        setEnabled(HUB, true).statusCode(200);
    }

    /** A table an endpoint wrote under a {@code v_} name before the prefix was reserved is no Entity's view: it is there. */
    @Test
    void aWorkflowOnAnOldTableNamedLikeAViewIsEnabledWithNoEntity() {
        given().header("X-Tenant-Id", String.valueOf(HUB)).delete("/api/entities/EfCommercial").then().statusCode(204);
        applyWorkflow(HUB);
        setEnabled(HUB, false).statusCode(200);
        execSql(adminDs, "CREATE TABLE connector.v_efcommercial (statut text, dossier text, rang int, echeance date)");
        execSql(adminDs, "INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('connector', 'v_efcommercial')");
        try {
            setEnabled(HUB, true).statusCode(200);
        } finally {
            execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_name = 'v_efcommercial'");
            execSql(adminDs, "DROP TABLE connector.v_efcommercial");
        }
    }

    /**
     * Applied on another view while its enable waits for the Entity it read first: the enable judges the Workflow as it is
     * then, and that view has no Entity. The one it read first is there, and would have let it through.
     */
    @Test
    void aWorkflowMovedWhileItsEnableWaitsIsJudgedOnItsNewView() throws Exception {
        applyWorkflow(HUB);
        setEnabled(HUB, false).statusCode(200);
        CompletableFuture<ValidatableResponse> enable;
        try (Connection entity = adminDs.getConnection()) {
            entity.setAutoCommit(false);
            EntityDefinitionLock.exclusive(entity, "EfCommercial");
            enable = CompletableFuture.supplyAsync(() -> setEnabled(HUB, true), TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("efcommercial"), 1);

            applyWorkflow(HUB, workflow("statut", "rang", "ventes", "").replace("v_efcommercial", "v_efabsent")).statusCode(200);
            entity.rollback();
        }

        enable.get(30, TimeUnit.SECONDS).statusCode(409)
            .body("error", Matchers.equalTo(NO_ENTITY.replace("v_efcommercial", "v_efabsent")));
        listed(HUB).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(false));
    }

    /** Removed meanwhile: the enable says so, and brings nothing back. */
    @Test
    void aWorkflowRemovedWhileItsEnableWaitsIsUnknown() throws Exception {
        applyWorkflow(HUB);
        setEnabled(HUB, false).statusCode(200);
        CompletableFuture<ValidatableResponse> enable;
        try (Connection entity = adminDs.getConnection()) {
            entity.setAutoCommit(false);
            EntityDefinitionLock.exclusive(entity, "EfCommercial");
            enable = CompletableFuture.supplyAsync(() -> setEnabled(HUB, true), TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("efcommercial"), 1);

            given().header("X-Tenant-Id", String.valueOf(HUB)).delete("/api/workflows/" + WORKFLOW).then().statusCode(204);
            entity.rollback();
        }

        enable.get(30, TimeUnit.SECONDS).statusCode(404);
    }

    /** #2746: a Workflow this hub cannot read loses its view like the others, and waits for the Entity like them. */
    @Test
    void anEntitysDeleteDisablesAWorkflowThisHubCannotRead() {
        applyWorkflow(HUB);
        execSql(adminDs, "UPDATE core.workflow_manifest SET yaml_text = 'kind: [' WHERE name = '" + WORKFLOW + "'");
        given().header("X-Tenant-Id", String.valueOf(HUB)).delete("/api/entities/EfCommercial").then().statusCode(204);
        assertThat(Jdbc.queryOne(adminDs, "it", "SELECT enabled || ' ' || disabled_reason FROM core.workflow_manifest "
            + "WHERE tenant_id = " + HUB + " AND name = '" + WORKFLOW + "'", ps -> {}, rs -> rs.getString(1)))
            .contains("false entity EfCommercial was deleted — apply the entity again, then enable it");
        setEnabled(HUB, true).statusCode(409).body("error", Matchers.equalTo(NO_ENTITY));
    }

    /** #2412: the Workflow's own apply refuses a column the Entity does not hold, as its enable does. */
    @Test
    void aWorkflowOnAColumnTheEntityDoesNotHoldIsRefused() {
        applyWorkflow(HUB, "nowhere", "ventes", "").statusCode(400).body("error", Matchers.equalTo(
            "spec: 'nowhere' is not a column of connector.v_efcommercial — name a column the entity's rows hold"));
    }

    /**
     * #2412 round 1: a metric join's hidden columns beside its values are the view's: a Workflow ordered by one keeps
     * being applied, and an apply dropping another column goes through.
     */
    @Test
    void aWorkflowOrderedByAJoinsHiddenColumnStaysValid() {
        applyWorkflow(HUB, "statut", "_ef_ventes_computed_at", "ventes", "").statusCode(200);
        applyEntity(entity(Map.of("rang", "dropped"), "")).statusCode(200);
    }

    /**
     * #2412 round 1: a Workflow already watching a column its view lacks — left so before this judgment existed —
     * refuses every apply of its Entity while it is enabled, one that changes nothing included.
     */
    @Test
    void aWorkflowBlindBeforeTheApplyRefusesAnUnchangedReapply() {
        applyWorkflow(HUB);
        setEnabled(HUB, false).statusCode(200);
        String dropped = entity(Map.of("statut", "dropped"), "");
        applyEntity(dropped).statusCode(200);
        execSql(adminDs, "UPDATE core.workflow_manifest SET enabled = true WHERE name = '" + WORKFLOW + "'");
        applyEntity(dropped).statusCode(409).body("error", Matchers.equalTo("entity EfCommercial would not hold a column "
            + "a workflow watches: workflow " + WORKFLOW + " watches 'statut' — keep the column in the entity, or disable "
            + "or delete the workflow first"));
    }

    /** #2412 round 1: one refusal names every unfit Workflow the caller sees, of either kind. */
    @Test
    void oneRefusalNamesAWorkflowLeftWithoutItsColumnAndOneOverAFormula() {
        applyWorkflow(HUB);
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(HUB))
            .contentType("application/yaml").body("""
                apiVersion: apps.lumnik.io/v1
                kind: Workflow
                metadata: { name: %s }
                spec:
                  scope: ventes
                  provenance: declared
                  on: { table: connector.v_efcommercial, column: rang }
                  states:
                    - { code: "1", initial: true }
                    - { code: "2", terminal: true }
                  transitions:
                    - { from: ["1"], to: "2" }
                """.formatted(RANKED)).post("/api/workflows/apply").then().statusCode(200);
        applyEntity(entity(Map.of("statut", "dropped", "rang", "formula"), "")).statusCode(409)
            .body("error", Matchers.equalTo("entity EfCommercial would not hold a column a workflow watches: workflow "
                + WORKFLOW + " watches 'statut' — keep the column in the entity, or disable or delete the workflow first; "
                + "entity EfCommercial would make a column a workflow watches a figure computed elsewhere: workflow "
                + RANKED + " watches 'rang', which it would compute as a formula — a workflow does not watch a metric's "
                + "columns or a formula yet: keep the column as the entity's rows hold it, or disable or delete the "
                + "workflow first"));
    }

    /** A re-apply that changes the joins and formulas but leaves every watched column mapped: applied. */
    @Test
    void aReapplyKeepingTheWatchedColumnsIsUnaffected() {
        applyWorkflow(HUB);
        applyEntity(entity(Map.of(), """
              - metric: ef_encaisse
                on: { commercial: commercial }
                map: { encaisse: encaisse }
            formulas:
              taux_encaisse: { formula: "round(encaisse / (ca - avoirs) * 100, 1)", unit: "%" }
            """)).statusCode(200);
        given().header("X-Tenant-Id", String.valueOf(HUB)).get("/api/workflows").then().statusCode(200)
            .body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(true));
    }

    /** A disabled Workflow is not judged by the Entity's apply; its enable is, and refuses. */
    @Test
    void aDisabledWorkflowIsJudgedAtItsEnable() {
        applyWorkflow(HUB);
        setEnabled(HUB, false).statusCode(200);
        applyEntity(entity(Map.of("statut", "joined"), "")).statusCode(200);
        setEnabled(HUB, true).statusCode(409)
            .body("error", Matchers.containsString("workflow " + WORKFLOW + " cannot be enabled"))
            .body("error", Matchers.containsString("'statut' of connector.v_efcommercial is joined from"));
    }

    /** On a shared Entity, another tenant's Workflow does not refuse the hub's apply: it is disabled, and says why. */
    @Test
    void anotherTenantsWorkflowOnASharedEntityIsDisabled() {
        applyWorkflow(T2);
        applyEntity(entity(Map.of("statut", "joined"), "")).statusCode(200);
        given().header("X-Tenant-Id", String.valueOf(T2)).get("/api/workflows").then().statusCode(200)
            .body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(false))
            .body("find { it.name == '" + WORKFLOW + "' }.reason", Matchers.allOf(
                Matchers.containsString("an apply of entity EfCommercial disabled it"),
                Matchers.containsString("'statut' of connector.v_efcommercial is joined from a metric")));
        setEnabled(T2, true).statusCode(409);
    }

    /** The Workflow as {@code tenant} lists it. */
    private ValidatableResponse listed(long tenant) {
        return given().header("X-Tenant-Id", String.valueOf(tenant)).get("/api/workflows").then().statusCode(200);
    }

    /** A Workflow of the caller's tenant in a scope it does not hold refuses the apply, neither named nor counted. */
    @Test
    void aWorkflowInAScopeTheCallerDoesNotHoldRefusesWithoutItsName() {
        cards.save(HUB, "registry", new SchemaCard("compta", List.of(new SchemaCard.Table(
            "connector.v_efcommercial", "EfCommercial", List.of(new SchemaCard.Column("statut", "text", "Statut"))))));
        // #2048: a bound caller publishes only a table whose writers carry its scopes
        RegisteredTables.register(adminDs, HUB, "t_ef_commerciaux");
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + VENTES_WRITER + "', " + HUB + ", 'ef-writer', 'jdbc-generic', '{}'::jsonb, true, "
            + "ARRAY['ventes'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":100}'::jsonb)");
        execSql(adminDs, "UPDATE connector.dynamic_table SET connector_id = '" + VENTES_WRITER + "' WHERE tenant_id = "
            + HUB + " AND table_name = 't_ef_commerciaux'");
        try {
            applyWorkflow(HUB, "statut", "compta", "").statusCode(200);
            String yaml = entity(Map.of("statut", "joined"), "");
            WorkflowWatchUnfitException refused = Assertions.assertThrows(WorkflowWatchUnfitException.class,
                () -> entities.applyReporting(new EntityManifestParser().parse(yaml), yaml, Set.of("ventes"), HUB));
            assertThat(refused.getMessage()).isEqualTo("entity EfCommercial would make a column a workflow watches a "
                + "figure computed elsewhere; it must be applied by an integrator who holds every scope of its workflows");
        } finally {
            cards.delete(HUB, "compta");
            execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id = " + HUB
                + " AND table_name = 't_ef_commerciaux'");
            execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + VENTES_WRITER + "'");
        }
    }

    /** It is recorded in the Workflow's tenant's trail, as a disable by hand is: enabled false, and why. */
    @Test
    void theCrossTenantDisableIsAudited() {
        Timestamp since = Jdbc.queryOne(adminDs, "EntityReapplyWorkflowIT.now", "SELECT clock_timestamp()", ps -> {},
            rs -> rs.getTimestamp(1)).orElseThrow();
        applyWorkflow(T2);
        applyEntity(entity(Map.of("statut", "joined"), "")).statusCode(200);
        assertThat(Jdbc.query(adminDs, "EntityReapplyWorkflowIT.audit", "SELECT changes->>'enabled' || ' ' || "
            + "(changes->>'scope') || ' ' || (changes->>'reason') FROM core.audit_outbox WHERE tenant_id = ? "
            + "AND entity_type = 'WorkflowManifest' AND entity_key = ? AND operation = 'UPDATE' "
            + "AND created_at >= ?", ps -> {
                ps.setLong(1, T2);
                ps.setString(2, WORKFLOW);
                ps.setTimestamp(3, since);
            }, rs -> rs.getString(1))).singleElement().asString()
            .startsWith("false ventes an apply of entity EfCommercial disabled it");
    }

    /** Applied again, on a column the rows hold, the Workflow no longer carries the hub's reason; it stays off. */
    @Test
    void aWorkflowReapplyClearsTheReason() {
        applyWorkflow(T2);
        applyEntity(entity(Map.of("statut", "joined"), "")).statusCode(200);
        applyWorkflow(T2, "commercial", "ventes", "").statusCode(200);
        listed(T2).body("find { it.name == '" + WORKFLOW + "' }.enabled", Matchers.is(false))
            .body("find { it.name == '" + WORKFLOW + "' }", Matchers.not(Matchers.hasKey("reason")));
        setEnabled(T2, true).statusCode(200);
    }

    /** An Entity whose stored definition no longer reads refuses the enable: nothing is enabled unjudged. */
    @Test
    void anUnreadableEntityRefusesTheEnable() {
        applyWorkflow(HUB);
        setEnabled(HUB, false).statusCode(200);
        execSql(adminDs, "UPDATE connector.entity_manifest SET yaml_text = 'kind: [' WHERE name = 'efcommercial'");
        setEnabled(HUB, true).statusCode(409)
            .body("error", Matchers.containsString("workflow " + WORKFLOW + " cannot be enabled"))
            .body("error", Matchers.containsString("stored definition of its Entity cannot be read"));
    }

    /**
     * The Workflow apply judges under the Entity's definition lock: an Entity apply holding it makes the Workflow apply
     * wait, and the Workflow is judged against what that apply commits — here, its status joined from a metric.
     */
    @Test
    void aWorkflowApplyWaitsForAnEntityApplyAndJudgesWhatItWrote() throws Exception {
        String joined = entity(Map.of("statut", "joined"), "");
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            EntityDefinitionLock.exclusive(holder, "efcommercial");
            Jdbc.update(holder, "EntityReapplyWorkflowIT.rewrite", "UPDATE connector.entity_manifest SET yaml_text = ? "
                + "WHERE name = 'efcommercial'", ps -> ps.setString(1, joined));
            CompletableFuture<ValidatableResponse> apply =
                CompletableFuture.supplyAsync(() -> applyWorkflow(HUB, "statut", "ventes", ""), TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("efcommercial"), 1);
            holder.commit();
            apply.get(30, TimeUnit.SECONDS).statusCode(400)
                .body("error", Matchers.containsString("'statut' of connector.v_efcommercial is joined from"));
        }
    }
}
