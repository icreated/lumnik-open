package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/** #2336: the storage and the doors of kind: Vital. A vital has no scope of its own: it follows its metric's. */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class VitalDoorsIT {

    private static final String TABLE = "t_vital2336";
    private static final String ENTITY = "acmevital2336";
    private static final String SCOPE_REFUSAL = "{\"error\":\"scope not granted\"}";
    private static final String[] METRICS = {"overdue_share", "stock_level", "grouped_share", "owned_share"};

    @Inject VitalStore store;
    @Inject MetricViewCompiler compiler;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void metrics() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_" + ENTITY, "line_no", "kind", "amount numeric");
        String entity = """
            kind: Entity
            name: AcmeVital2336
            scopes: [credit, stock]
            match: [line_no]
            sources:
              - table: t_vital2336
                map: { line_no: line_no, kind: kind, amount: amount }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(entity), entity, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        applyMetric("overdue_share", "credit", "");
        applyMetric("stock_level", "stock", "");
        applyMetric("grouped_share", "credit", "  by: [kind]\n");
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.vital_manifest WHERE name LIKE 'vt-%'");
        execSql(adminDs, "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1");
        for (String m : METRICS) {
            execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.viewName(m));
            execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(m));
            execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + m + "'");
            execSql(adminDs, "DELETE FROM core.metric_definition WHERE name = '" + m + "'");
        }
        execSql(adminDs, "DROP VIEW IF EXISTS connector." + quoteIdent("v_" + ENTITY));
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY + "'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '"
            + TABLE + "'");
    }

    private void applyMetric(String name, String scope, String by) {
        applyMetric(name, scope, by, DeploymentTenancy.HUBADMIN_TENANT);
    }

    /** As applied from {@code tenant}: shared from {@code hubadmin}, else owned by it. */
    private void applyMetric(String name, String scope, String by, long tenant) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: %s
              title: Share
              source:
                entity: AcmeVital2336
            %s  materialize: true
              measures:
                share: { sum: amount, unit: EUR }
            """.formatted(name, scope, by);
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, tenant))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** {@code extraSpec} is one more line of the spec, or empty. */
    private static String vital(String name, String metric, String extraSpec) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: %s
            spec:
              metric: %s
              measure: share
              above: { watch: 0.05, critical: 0.1 }
            """.formatted(name, metric) + (extraSpec.isEmpty() ? "" : "  " + extraSpec + "\n");
    }

    private static RequestSpecification caller(String role, String scope) {
        return caller(role, scope, 1L);
    }

    private static RequestSpecification caller(String role, String scope, long tenant) {
        Set<String> roles = new HashSet<>(List.of(role, "lm_user"));
        if (scope != null) roles.add("scope:" + scope);
        return given().auth().oauth2(NoBypassOidcProfile.token(roles, null, tenant));
    }

    private static RequestSpecification integrator() {
        return caller("lm_integrator", null);
    }

    private static Response apply(RequestSpecification as, String yaml) {
        return as.config(YamlBody.CONFIG).contentType("application/yaml").body(yaml).post("/api/vitals/apply");
    }

    @Test
    void appliesAndReappliesWithANewRevision() {
        String yaml = vital("vt-one", "overdue_share", "owner: credit-controller");
        long r1 = apply(integrator(), yaml).then().statusCode(200).body("name", equalTo("vt-one"))
            .extract().jsonPath().getLong("revision");
        long r2 = apply(integrator(), yaml).then().statusCode(200).extract().jsonPath().getLong("revision");

        assertThat(r2).isGreaterThan(r1);
        integrator().get("/api/vitals/vt-one").then().statusCode(200)
            .body("name", equalTo("vt-one")).body("metric", equalTo("overdue_share"))
            .body("measure", equalTo("share")).body("direction", equalTo("above"))
            .body("watch", equalTo(0.05f)).body("critical", equalTo(0.1f))
            .body("owner", equalTo("credit-controller")).body("revision", equalTo((int) r2))
            .body("appliedAt", containsString("T"));
        assertThat(auditRows("vt-one")).isEqualTo(2);
    }

    /**
     * #2483: thresholds written in a known unit the measure does not hold are refused — the hub converts no threshold;
     * the measure's own unit applies.
     */
    @Test
    void aKnownUnitThatContradictsTheMeasuresIsRefused() {
        apply(integrator(), vital("vt-unit", "overdue_share", "unit: USD")).then().statusCode(400)
            .body("error", equalTo("spec.unit: the vital reads USD, and the measure holds EUR; the hub converts no "
                + "threshold"));
        apply(integrator(), vital("vt-unit", "overdue_share", "unit: EUR")).then().statusCode(200)
            .body("warnings", nullValue());
    }

    /**
     * #2541: a vital is judged in its owner's units, at apply and when Lux reads it. A unit its tenant has not defined
     * is a label, applied; once the tenant defines it — a sack of 25 kg — it no longer fits a measure in EUR.
     */
    @Test
    void aVitalIsJudgedInItsOwnersUnits() {
        apply(integrator(), vital("vt-sac", "overdue_share", "unit: sac")).then().statusCode(200);
        assertThat(LuxContract.rule(integrator(), "vt-sac").at("/business/reason").asText())
            .isNotEqualTo("policy.invalid");
        execSql(adminDs, "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) VALUES ('depot', "
            + "'apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: depot }\nspec:\n  units:\n"
            + "    sac: { is: 25 kg }\n', 1)");
        assertThat(LuxContract.rule(integrator(), "vt-sac").at("/business/reason").asText())
            .isEqualTo("policy.invalid");
        apply(integrator(), vital("vt-sac", "overdue_share", "unit: sac")).then().statusCode(400)
            .body("error", equalTo("spec.unit: the vital reads sac, and the measure holds EUR; the hub converts no "
                + "threshold"));
    }

    /**
     * #2483: the apply records the unit the measure holds; a vital from before V150 has none recorded, and the hub's
     * start records the unit its measure holds then — the best known of the one its thresholds were written in.
     */
    @Test
    void theUnitTheMeasureHeldIsRecordedAtApplyAndForAVitalFromBefore() {
        apply(integrator(), vital("vt-recorded", "overdue_share", "")).then().statusCode(200);
        assertThat(measureUnit("vt-recorded")).isEqualTo("EUR");

        String yaml = vital("vt-before", "overdue_share", "");
        assertThat(store.upsert(VitalManifestParser.INSTANCE.parse(yaml), yaml, 1L, null, null, null).outcome())
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
        assertThat(measureUnit("vt-before")).as("written as before V150").isEqualTo("<not recorded>");
        assertThat(store.recordMeasureUnits()).contains("vt-before");
        assertThat(measureUnit("vt-before")).isEqualTo("EUR");
        assertThat(store.recordMeasureUnits()).as("once").doesNotContain("vt-before");
    }

    private String measureUnit(String vital) {
        return Jdbc.queryOne(adminDs, "VitalDoorsIT.measureUnit", "SELECT coalesce(measure_unit, '<not recorded>') "
            + "FROM core.vital_manifest WHERE name = ?", ps -> ps.setString(1, vital), rs -> rs.getString(1)).orElseThrow();
    }

    @Test
    void ownerIsAbsentWhenNotDeclared() {
        apply(integrator(), vital("vt-noowner", "overdue_share", "")).then().statusCode(200);

        integrator().get("/api/vitals/vt-noowner").then().statusCode(200).body("$", not(hasKey("owner")));
    }

    private int auditRows(String name) {
        return Jdbc.queryOne(adminDs, "VitalDoorsIT.auditRows",
            "SELECT count(*) FROM core.audit_outbox WHERE entity_type = 'Vital' AND entity_key = ? "
                + "AND operation = 'APPLY'", ps -> ps.setString(1, name), rs -> rs.getInt(1)).orElseThrow();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "overdue_share|surprise: 1|surprise",
        "no_such_metric||spec.metric: no such metric",
        "grouped_share||groups"})
    void refusesAtApply(String metric, String extra, String expected) {
        String yaml = vital("vt-bad", metric, extra == null ? "" : extra);

        String error = apply(integrator(), yaml).then().statusCode(400).extract().jsonPath().getString("error");

        assertThat(error).contains(expected).doesNotContain("0.05");
    }

    @Test
    void aBoundCallerOutsideTheMetricsScopeIsRefusedUniformly() {
        apply(integrator(), vital("vt-credit", "overdue_share", "")).then().statusCode(200);

        apply(caller("lm_integrator", "other"), vital("vt-credit", "overdue_share", "")).then().statusCode(403)
            .body(equalTo(SCOPE_REFUSAL));
        caller("lm_integrator", "other").get("/api/vitals/vt-credit").then().statusCode(403).body(equalTo(SCOPE_REFUSAL));
        caller("lm_integrator", "other").delete("/api/vitals/vt-credit").then().statusCode(403)
            .body(equalTo(SCOPE_REFUSAL));
    }

    @Test
    void listShowsOnlyTheHeldScopes() {
        apply(integrator(), vital("vt-a", "overdue_share", "")).then().statusCode(200);
        apply(integrator(), vital("vt-b", "stock_level", "")).then().statusCode(200);

        assertThat(caller("lm_user", "credit").get("/api/vitals").then().statusCode(200).extract().jsonPath()
            .getList("name")).containsExactly("vt-a");
        assertThat(integrator().get("/api/vitals").then().statusCode(200).extract().jsonPath().getList("name"))
            .contains("vt-a", "vt-b");
    }

    @Test
    void aVitalFollowsItsMetricsCurrentScope() {
        apply(integrator(), vital("vt-follow", "overdue_share", "")).then().statusCode(200);
        caller("lm_user", "credit").get("/api/vitals/vt-follow").then().statusCode(200);

        applyMetric("overdue_share", "stock", "");

        caller("lm_user", "credit").get("/api/vitals/vt-follow").then().statusCode(403).body(equalTo(SCOPE_REFUSAL));
        caller("lm_user", "stock").get("/api/vitals/vt-follow").then().statusCode(200);
    }

    @Test
    void anInvalidVitalIsScopelessAndHiddenFromABoundCaller() {
        apply(integrator(), vital("vt-orphan", "overdue_share", "")).then().statusCode(200);
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = 'overdue_share'");

        integrator().get("/api/vitals/vt-orphan").then().statusCode(200);
        caller("lm_user", "credit").get("/api/vitals/vt-orphan").then().statusCode(404);
        assertThat(caller("lm_user", "credit").get("/api/vitals").then().extract().jsonPath().getList("name"))
            .doesNotContain("vt-orphan");
    }

    @Test
    void deletesThenForgets() {
        apply(integrator(), vital("vt-gone", "overdue_share", "")).then().statusCode(200);

        integrator().delete("/api/vitals/vt-gone").then().statusCode(204);

        integrator().get("/api/vitals/vt-gone").then().statusCode(404);
        integrator().delete("/api/vitals/vt-gone").then().statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"%20x", "X", "%20%20", "%20%20%20", "%20x%20"})
    void malformedNamesAreRefused(String name) {
        integrator().get("/api/vitals/" + name).then().statusCode(400);
        integrator().delete("/api/vitals/" + name).then().statusCode(400);
    }

    @Test
    void deleteWithoutANameIsRefused() {
        integrator().delete("/api/vitals/").then().statusCode(400);
        integrator().delete("/api/vitals").then().statusCode(400);
    }

    private static String absentBody(String name) {
        return integrator().get("/api/vitals/" + name).then().statusCode(404).extract().asString();
    }

    @Test
    void anotherTenantNeverSeesAVitalAndCannotTouchIt() {
        long r1 = apply(integrator(), vital("vt-iso", "overdue_share", "")).then().statusCode(200)
            .extract().jsonPath().getLong("revision");
        RequestSpecification two = caller("lm_integrator", null, 2L);

        String body = caller("lm_integrator", null, 2L).get("/api/vitals/vt-iso").then().statusCode(404)
            .extract().asString();
        assertThat(body.replace("vt-iso", "vt-x")).isEqualTo(absentBody("vt-x"));
        assertThat(two.get("/api/vitals").then().statusCode(200).extract().jsonPath().getList("name"))
            .doesNotContain("vt-iso");
        apply(caller("lm_integrator", null, 2L), vital("vt-iso", "overdue_share", "owner: intruder")).then()
            .statusCode(409);
        caller("lm_integrator", null, 2L).delete("/api/vitals/vt-iso").then().statusCode(404);

        integrator().get("/api/vitals/vt-iso").then().statusCode(200).body("revision", equalTo((int) r1))
            .body("$", not(hasKey("owner")));
    }

    @Test
    void aSharedVitalIsReadButNeitherDeletedNorTakenByATenant() {
        String yaml = vital("vt-shared", "overdue_share", "");
        assertThat(store.upsert(VitalManifestParser.INSTANCE.parse(yaml), yaml, DeploymentTenancy.HUBADMIN_TENANT,
            null, null, null).outcome()).isInstanceOf(ScopeGuardedUpsert.Applied.class);

        integrator().get("/api/vitals/vt-shared").then().statusCode(200);
        assertThat(integrator().get("/api/vitals").then().extract().jsonPath().getList("name")).contains("vt-shared");
        integrator().delete("/api/vitals/vt-shared").then().statusCode(404);
        apply(integrator(), yaml).then().statusCode(409);
        integrator().get("/api/vitals/vt-shared").then().statusCode(200);
    }

    @Test
    void aBoundCallerCannotReHomeAVitalOverAMetricOfItsOwnScope() {
        long r1 = apply(integrator(), vital("vt-credit", "overdue_share", "")).then().statusCode(200)
            .extract().jsonPath().getLong("revision");

        apply(caller("lm_integrator", "stock"), vital("vt-credit", "stock_level", "")).then().statusCode(403)
            .body(equalTo(SCOPE_REFUSAL));

        integrator().get("/api/vitals/vt-credit").then().statusCode(200).body("metric", equalTo("overdue_share"))
            .body("revision", equalTo((int) r1));
    }

    @Test
    void aVitalWhoseMetricIsGoneIsOverwrittenByAnUnboundCallerOnly() {
        apply(integrator(), vital("vt-orphan", "overdue_share", "")).then().statusCode(200);
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = 'overdue_share'");

        apply(caller("lm_integrator", "stock"), vital("vt-orphan", "stock_level", "")).then().statusCode(403)
            .body(equalTo(SCOPE_REFUSAL));
        apply(integrator(), vital("vt-orphan", "stock_level", "")).then().statusCode(200);
        integrator().get("/api/vitals/vt-orphan").then().statusCode(200).body("metric", equalTo("stock_level"));
    }

    /**
     * The write guard lets through a bound caller holding the metric's scope, the metric owned by its tenant (the
     * {@code m.owner_tenant_id = ?} side of the guard; the metrics above are shared): a new revision, then the delete.
     */
    @Test
    void aBoundCallerHoldingTheScopeOfItsTenantsMetricReappliesAndDeletes() {
        applyMetric("owned_share", "credit", "", 1L);
        RequestSpecification credit = caller("lm_integrator", "credit");
        long r1 = apply(credit, vital("vt-owned", "owned_share", "")).then().statusCode(200)
            .extract().jsonPath().getLong("revision");

        long r2 = apply(caller("lm_integrator", "credit"), vital("vt-owned", "owned_share", "owner: credit-controller"))
            .then().statusCode(200).extract().jsonPath().getLong("revision");

        assertThat(r2).isGreaterThan(r1);
        caller("lm_integrator", "credit").get("/api/vitals/vt-owned").then().statusCode(200)
            .body("owner", equalTo("credit-controller")).body("revision", equalTo((int) r2));
        caller("lm_integrator", "credit").delete("/api/vitals/vt-owned").then().statusCode(204);
        integrator().get("/api/vitals/vt-owned").then().statusCode(404);
    }

    /** The store itself refuses, whatever the door asked before: a re-scope between the door's read and the write. */
    @Test
    void theWriteRefusesAStoredScopeTheCallerLacksEvenWithNoDoorBefore() {
        String yaml = vital("vt-race", "overdue_share", "");
        VitalManifest vital = VitalManifestParser.INSTANCE.parse(yaml);
        long r1 = apply(integrator(), yaml).then().statusCode(200).extract().jsonPath().getLong("revision");

        assertThat(store.upsert(vital, yaml, 1L, null, Set.of("stock"), null).outcome())
            .isInstanceOf(ScopeGuardedUpsert.NameHeldOutOfScope.class);
        assertThat(store.delete(1L, "vt-race", Set.of("stock"))).isEqualTo(VitalStore.Deleted.HELD_OUT_OF_SCOPE);
        assertThat(store.find(1L, "vt-race")).hasValueSatisfying(s -> assertThat(s.revision()).isEqualTo(r1));

        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = 'overdue_share'");
        assertThat(store.delete(1L, "vt-race", Set.of("credit"))).isEqualTo(VitalStore.Deleted.HELD_OUT_OF_SCOPE);
        assertThat(store.delete(1L, "vt-race", null)).isEqualTo(VitalStore.Deleted.DELETED);
        assertThat(store.delete(1L, "vt-race", null)).isEqualTo(VitalStore.Deleted.ABSENT);
    }

    /**
     * The write asks the scope of the metric the vital would read, not only the stored vital's: the door's own check
     * bypassed, a caller lacking it neither creates a vital over that metric nor re-points one to it.
     */
    @Test
    void theWriteRefusesTheNewMetricsScopeTheCallerLacksEvenWithNoDoorBefore() {
        String fresh = vital("vt-fresh", "overdue_share", "");
        assertThat(store.upsert(VitalManifestParser.INSTANCE.parse(fresh), fresh, 1L, null, Set.of("stock"), null).outcome())
            .isInstanceOf(ScopeGuardedUpsert.NameHeldOutOfScope.class);
        assertThat(store.find(1L, "vt-fresh")).isEmpty();

        long r1 = apply(integrator(), vital("vt-moved", "stock_level", "")).then().statusCode(200)
            .extract().jsonPath().getLong("revision");
        String moved = vital("vt-moved", "overdue_share", "");
        assertThat(store.upsert(VitalManifestParser.INSTANCE.parse(moved), moved, 1L, null, Set.of("stock"), null).outcome())
            .isInstanceOf(ScopeGuardedUpsert.NameHeldOutOfScope.class);
        assertThat(store.find(1L, "vt-moved")).hasValueSatisfying(s -> {
            assertThat(s.revision()).isEqualTo(r1);
            assertThat(s.manifest().metric()).isEqualTo("stock_level");
        });

        assertThat(store.upsert(VitalManifestParser.INSTANCE.parse(moved), moved, 1L, null, Set.of("stock", "credit"),
            null).outcome()).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    /**
     * An exponent bomb (#1090) is refused at apply on its field, its value never quoted, nothing stored; one stored
     * before the bound is a vital this hub no longer reads.
     */
    @Test
    void aThresholdOutOfRangeIsRefusedAtApplyAndNoLongerValidWhenStored() {
        String error = apply(integrator(), vital("vt-bomb", "overdue_share", "").replace("watch: 0.05",
            "watch: 1e999999999")).then().statusCode(400).extract().jsonPath().getString("error");

        assertThat(error).isEqualTo("spec.above.watch is out of range: at most 64 digits on each side of the decimal point");
        assertThat(store.find(1L, "vt-bomb")).isEmpty();

        apply(integrator(), vital("vt-old", "overdue_share", "")).then().statusCode(200);
        execSql(adminDs, "UPDATE core.vital_manifest SET yaml_text = replace(yaml_text, 'watch: 0.05', "
            + "'watch: 1e-999999999') WHERE name = 'vt-old'");
        integrator().get("/api/vitals/vt-old").then().statusCode(200).body("status", equalTo("invalid"))
            .body("$", not(hasKey("watch")));
        assertThat(LuxContract.rule(integrator(), "vt-old").at("/business/reason").asText()).isEqualTo("policy.invalid");
    }

    /**
     * A stored vital this hub's parser no longer reads — written by hand here, as a hub that read it differently would
     * have stored it: listed with what is known of it, read by Lux as no longer fitting, never failing the tenant's
     * other vitals; applied again and removed as any other.
     */
    @Test
    void aStoredVitalThisHubNoLongerReadsStaysListedAndRemovable() {
        long r1 = apply(integrator(), vital("vt-broken", "overdue_share", "")).then().statusCode(200)
            .extract().jsonPath().getLong("revision");
        apply(integrator(), vital("vt-fine", "stock_level", "")).then().statusCode(200);
        String unreadable = "UPDATE core.vital_manifest SET yaml_text = replace(yaml_text, 'above:', 'beyond:') "
            + "WHERE name = 'vt-broken'";
        execSql(adminDs, unreadable);

        integrator().get("/api/vitals").then().statusCode(200)
            .body("find { it.name == 'vt-broken' }.status", equalTo("invalid"))
            .body("find { it.name == 'vt-broken' }.metric", equalTo("overdue_share"))
            .body("find { it.name == 'vt-broken' }.revision", equalTo((int) r1))
            .body("find { it.name == 'vt-broken' }", not(hasKey("watch")))
            .body("find { it.name == 'vt-fine' }", not(hasKey("status")));
        integrator().get("/api/vitals/vt-broken").then().statusCode(200).body("status", equalTo("invalid"))
            .body("metric", equalTo("overdue_share")).body("revision", equalTo((int) r1))
            .body("$", not(hasKey("measure")));
        caller("lm_user", "stock").get("/api/vitals/vt-broken").then().statusCode(403).body(equalTo(SCOPE_REFUSAL));

        JsonNode broken = LuxContract.rule(integrator(), "vt-broken");
        assertThat(broken.path("metric").asText()).isEqualTo("metric:overdue_share");
        assertThat(broken.at("/business/state").asText()).isEqualTo("unknown");
        assertThat(broken.at("/business/reason").asText()).isEqualTo("policy.invalid");
        assertThat(broken.at("/business/policy/revision").asLong()).isEqualTo(r1);
        assertThat(LuxContract.answer(integrator(), "/api/platform/lux").path("rules").findValuesAsText("id"))
            .contains("vital:vt-broken", "vital:vt-fine");

        long r2 = apply(integrator(), vital("vt-broken", "overdue_share", "")).then().statusCode(200)
            .extract().jsonPath().getLong("revision");
        assertThat(r2).isGreaterThan(r1);
        integrator().get("/api/vitals/vt-broken").then().statusCode(200).body("$", not(hasKey("status")));

        execSql(adminDs, unreadable);
        integrator().delete("/api/vitals/vt-broken").then().statusCode(204);
        integrator().get("/api/vitals/vt-broken").then().statusCode(404);
    }
}
