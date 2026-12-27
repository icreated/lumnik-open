package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2728: an Entity read by another is applied again and deleted like any other. The same definition leaves whoever reads
 * it untouched; another one carries them along; one that would break a reader, and a delete, are a 409 naming it.
 * Three levels: {@code RbeBase} is read by {@code RbeMid}, read by {@code RbeTop}, over which a metric and a row Process
 * stand.
 */
@QuarkusTest
class EntityReadByEntityIT {

    private static final long T = 1L;

    private static final String BASE = """
        kind: Entity
        name: RbeBase
        scopes: [rbe]
        match: [code]
        sources:
          - table: t_rbe_src
            map: { code: code, name: name, amount: amount }
        """;
    private static final String MID = """
        kind: Entity
        name: RbeMid
        scopes: [rbe]
        match: [ref]
        sources:
          - table: v_rbebase
            map: { code: ref, name: label, amount: total }
        """;
    private static final String TOP = """
        kind: Entity
        name: RbeTop
        scopes: [rbe]
        match: [ref]
        sources:
          - table: v_rbemid
            map: { ref: ref, total: total }
        """;
    private static final String METRIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata: { name: rbe_total }
        spec:
          scope: rbe
          title: Total
          source: { entity: RbeTop }
          measures: { total: { sum: total, unit: EUR } }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler compiler;

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, "t_rbe_src", "v_rbebase", "code", "name", "other", "amount numeric", "words", "day date");
        execSql(adminDs, "INSERT INTO connector.t_rbe_src VALUES (1, 'A', 'Alice', 'Autre', 10, 'ten', '2026-12-27')");
        for (String yaml : List.of(BASE, MID, TOP)) apply(yaml).statusCode(200);
        post("/api/metrics/apply", METRIC).statusCode(200);
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
            + "'rbe-big', 'apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: rbe-big }\nspec:\n  scope: rbe\n"
            + "  on: { event: data.row.changed, table: connector.v_rbetop }\n  when: [ \"total>5\" ]\n"
            + "  emit: { type: decision.rbe-big, message: \"{ref}\", key: ref }\n', 'rbe', 'connector.v_rbetop', 'decision.rbe-big')");
        RowWatchFixture.observeAll(adminDs);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE tenant_id = 1 AND name = 'rbe-big'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.rbe_stranger");
        MetricBuilds.drop(adminDs, "rbe_total");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_rbetop, connector.v_rbemid");
        MetricBuilds.drop(adminDs, "rbe_by_code");
        for (String e : List.of("rbetop", "rbemid", "rbebase")) {
            execSql(adminDs, "DROP VIEW IF EXISTS connector.v_" + e);
            execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        execSql(adminDs, "DELETE FROM connector.schema_card WHERE scope = 'rbe'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_rbe_src");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_rbe_src'");
    }

    @Test
    void theSameDefinitionIsAppliedAndNothingAboveMoves() {
        String before = above();
        apply(BASE).statusCode(200);
        apply(MID).statusCode(200);
        assertThat(above()).isEqualTo(before);
        assertThat(one("SELECT total::text FROM connector.v_rbetop")).isEqualTo("10");
    }

    /** The columns are the same, their values another column's: no view above is dropped, and what reads it reads it again. */
    @Test
    void aValueReadElsewhereReachesEveryReaderWithoutForgetting() {
        String top = one("SELECT 'connector.v_rbetop'::regclass::oid::text");
        int version = Integer.parseInt(metric("definition_version"));
        apply(BASE.replace("name: name", "other: name")).statusCode(200);
        assertThat(one("SELECT label FROM connector.v_rbemid")).isEqualTo("Autre");
        assertThat(one("SELECT 'connector.v_rbetop'::regclass::oid::text")).as("replaced in place").isEqualTo(top);
        assertThat(metric("status")).isEqualTo("valid");
        assertThat(Integer.parseInt(metric("definition_version"))).as("its figure may be another").isEqualTo(version + 1);
        assertThat(cause()).isEqualTo("an Entity it reads was applied again");
    }

    @Test
    void aColumnAddedOrRemovedThatNoReaderReadsRebuildsThem() {
        apply(BASE.replace("name: name,", "name: name, other: other,")).statusCode(200);
        assertThat(one("SELECT ref || label || total FROM connector.v_rbemid")).isEqualTo("AAlice10");
        assertThat(one("SELECT total::text FROM connector.v_rbetop")).isEqualTo("10");
        assertThat(metric("status")).isEqualTo("valid");
        apply(BASE).statusCode(200);   // other is gone again
        assertThat(one("SELECT total::text FROM connector.metric_rbe_total")).isEqualTo("10");
    }

    @Test
    void aColumnAReaderReadsIsNotTakenAway() {
        String before = above();
        apply(BASE.replace("name: name, ", "")).statusCode(409).body("error", equalTo("entity RbeBase is read by RbeMid, "
            + "which this definition would break: it reads name there. Apply RbeMid without it first"));
        assertThat(above()).isEqualTo(before);
        assertThat(one("SELECT name FROM connector.v_rbebase")).isEqualTo("Alice");

        apply(MID.replace("name: label, ", "")).statusCode(200);
        apply(BASE.replace("name: name, ", "")).statusCode(200);
    }

    /** A column of another type: the readers follow it, and a metric it breaks is invalid, named, as over the Entity itself. */
    @Test
    void aColumnOfAnotherTypeCarriesTheReadersAlong() {
        apply(BASE.replace("amount: amount", "words: amount")).statusCode(200)
            .body("metricsInvalidated.name", equalTo(List.of("rbe_total")));
        assertThat(one("SELECT total FROM connector.v_rbetop")).isEqualTo("ten");
        assertThat(metric("status")).isEqualTo("invalid");
        apply(BASE).statusCode(200);
        assertThat(metric("status")).isEqualTo("valid");
    }

    /** #2042 from the other side: a reader's scopes stay among this one's, or its readers would see rows they may not. */
    @Test
    void anEntityDoesNotLeaveAScopeItIsReadIn() {
        apply(MID.replace("scopes: [rbe]", "scopes: []")).statusCode(409).body("error", equalTo("entity RbeMid is "
            + "read by RbeTop in scope rbe, which this definition leaves. Apply RbeTop without it first"));
        apply(BASE.replace("scopes: [rbe]", "scopes: [other]")).statusCode(409).body("error", equalTo("entity RbeBase is "
            + "read by RbeMid in scope rbe, which this definition leaves. Apply RbeMid without it first"));
        assertThat(one("SELECT scopes::text FROM connector.entity_manifest WHERE name = 'rbemid'")).isEqualTo("{rbe}");
        apply(BASE.replace("scopes: [rbe]", "scopes: [rbe, other]")).statusCode(200);
        apply(MID.replace("scopes: [rbe]", "scopes: [rbe, other]")).statusCode(200);
    }

    /** A scopeless reader is a tenant-wide caller's to see: a bound one learns that there is one, not which. */
    @Test
    void aReaderTheCallerDoesNotSeeIsNotNamed() {
        apply(TOP.replace("scopes: [rbe]", "scopes: []")).statusCode(200);
        String without = MID.replace(", amount: total", "");
        assertThatThrownBy(() -> compiler.applyReporting(new EntityManifestParser().parse(without), without, Set.of("rbe"), T))
            .isInstanceOf(EntityReadException.class)
            .hasMessage("an Entity you do not see reads RbeMid, and this definition would break it: an integrator holding"
                + " every scope must apply it");
        assertThatThrownBy(() -> compiler.deleteReporting(T, "RbeMid", Set.of("rbe"), null))
            .isInstanceOf(EntityReadException.class)
            .hasMessage("entity RbeMid is read by an Entity you do not see: an integrator holding every scope must delete it");
        assertThat(one("SELECT total::text FROM connector.v_rbetop")).isEqualTo("10");
    }

    @Test
    void anEntityOthersReadIsDeletedAfterThem() {
        delete("RbeBase").statusCode(409).body("error", equalTo("entity RbeBase is read by RbeMid: delete it first, or apply it"
            + " without it"));
        delete("RbeMid").statusCode(409).body("error", containsString("is read by RbeTop: delete it first"));
        assertThat(one("SELECT total::text FROM connector.v_rbetop")).isEqualTo("10");
        for (String e : List.of("RbeTop", "RbeMid", "RbeBase")) delete(e).statusCode(204);
    }

    /** What compiles over a text and what does not: a reader's formula or conversion is refused by name, never at each read. */
    @Test
    void aReaderThatWouldNoLongerReadIsNamed() {
        String text = BASE.replace("amount: amount", "words: amount");
        apply(MID + "formulas:\n  twice: { formula: \"total * 2\", unit: EUR }\n").statusCode(200);
        apply(text).statusCode(409).body("error", containsString("entity RbeBase is read by RbeMid, which this definition would break: "));
        apply(MID.replace("total }\n", "total }\n    units: { total: lb }\n") + "columns:\n  total: { unit: kg }\n").statusCode(200);
        apply(text).statusCode(409).body("error", containsString("entity RbeBase is read by RbeMid, which this definition would break: "));
        assertThat(one("SELECT amount::text FROM connector.v_rbebase")).isEqualTo("10");
    }

    /** #2300: an Entity reads no formula of another, also when the column becomes one under it. */
    @Test
    void aColumnAReaderReadsDoesNotBecomeAFormula() {
        apply(BASE.replace("amount: amount", "amount: raw") + "formulas:\n  amount: { formula: \"raw * 2\", unit: EUR }\n")
            .statusCode(409).body("error", containsString("RbeMid, which this definition would break"))
            .body("error", containsString("a formula of RbeBase"));
    }

    /** A subject is the text of its match columns: of another type each row would be a new one, and decided again. */
    @Test
    void aReadersMatchKeyOfAnotherTypeStartsItsProcessesAgainSilently() {
        apply(BASE.replace("code: code", "amount: code").replace(", amount: amount", ", words: amount")).statusCode(200);
        assertThat(cause()).isEqualTo("the type of the Entity's match key changed");
    }

    /**
     * An evaluation holds the row of the Entity it reads, then reads its view on another connection. An apply beneath
     * waits for that row before it takes any view: taken first, the two would wait for each other with no deadlock seen.
     */
    @Test
    @Timeout(60)
    void anApplyWaitsForAnEvaluationBeforeItTakesAView() throws Exception {
        try (Connection evaluation = adminDs.getConnection(); Statement st = evaluation.createStatement()) {
            evaluation.setAutoCommit(false);
            st.execute("SELECT 1 FROM connector.entity_manifest WHERE name = 'rbetop' FOR SHARE");
            CompletableFuture<Integer> applied = CompletableFuture.supplyAsync(() -> given().config(YamlBody.CONFIG)
                .headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml").body(BASE.replace("name: name", "other: name"))
                .post("/api/entities/apply").statusCode(), TestThreads.OWN);
            while (one("SELECT count(*)::text FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                + "AND query LIKE '%connector.entity_manifest%FOR UPDATE%'").equals("0")) Thread.sleep(20);
            assertThat(one("SELECT total::text FROM connector.v_rbetop")).as("the evaluation's read, elsewhere").isEqualTo("10");
            assertThat(applied).isNotDone();
            evaluation.commit();
            evaluation.setAutoCommit(true);
            assertThat(applied.get(30, TimeUnit.SECONDS)).isEqualTo(200);
        }
    }

    /** The same of a sweep of a Process's subjects, which holds the watch alone, then reads the view elsewhere. */
    @Test
    @Timeout(60)
    void anApplyWaitsForAWatchBeforeItTakesAView() throws Exception {
        try (Connection sweep = adminDs.getConnection(); Statement st = sweep.createStatement()) {
            sweep.setAutoCommit(false);
            st.execute("SELECT 1 FROM core.process_row_watch FOR KEY SHARE");
            CompletableFuture<Integer> applied = CompletableFuture.supplyAsync(() -> given().config(YamlBody.CONFIG)
                .headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml").body(BASE.replace("name: name", "other: name"))
                .post("/api/entities/apply").statusCode(), TestThreads.OWN);
            while (one("SELECT count(*)::text FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                + "AND query LIKE '%process_row_watch%FOR UPDATE%'").equals("0")) Thread.sleep(20);
            assertThat(one("SELECT total::text FROM connector.v_rbetop")).as("the sweep's read, elsewhere").isEqualTo("10");
            sweep.commit();
            sweep.setAutoCommit(true);
            assertThat(applied.get(30, TimeUnit.SECONDS)).isEqualTo(200);
        }
    }

    /**
     * RbeMid joins a metric over RbeBase, and computes with it: RbeBase is applied all the same, the metric's own view
     * being away meanwhile; and a key of another kind than the metric's is refused, not silently unmatched.
     */
    @Test
    void aReaderThatJoinsAMetricOverThisEntityIsCarriedAlong() {
        post("/api/metrics/apply", METRIC.replace("rbe_total", "rbe_by_code").replace("RbeTop", "RbeBase")
            .replace("  measures: { total: { sum: total", "  materialize: true\n  by: [code]\n  measures: { spent: { sum: amount")).statusCode(200);
        apply(MID + "joins:\n  - metric: rbe_by_code\n    on: { code: ref }\n    map: { spent: spent }\n"
            + "formulas:\n  twice: { formula: \"spent * 2\", unit: EUR }\n").statusCode(200);
        apply(BASE.replace("name: name", "other: name")).statusCode(200);
        apply(BASE.replace("name: name,", "name: name, other: other,")).statusCode(200);
        assertThat(one("SELECT count(*)::text FROM connector.v_rbemid")).isEqualTo("1");
        apply(BASE.replace("code: code", "day: code")).statusCode(409)
            .body("error", containsString("RbeMid, which this definition would break"))
            .body("error", containsString("a key meets a column of the same kind"));
    }

    /** A reader an older hub wrote, which this one cannot read, is named as stored. */
    @Test
    void aReaderThisHubCannotReadIsNamedToWhoHoldsEveryScope() {
        execSql(adminDs, "UPDATE connector.entity_manifest SET yaml_text = 'kind: Entity' WHERE name = 'rbemid'");
        delete("RbeBase").statusCode(409).body("error", containsString("is read by rbemid: delete it first"));
    }

    /** A shared Entity a tenant's reads: the operator holds every scope, so the refusal says whose turn it is, not a scope. */
    @Test
    void theOperatorIsToldATenantReadsASharedEntity() {
        execSql(adminDs, "UPDATE connector.entity_manifest SET owner_tenant_id = NULL WHERE name = 'rbebase'");
        String without = BASE.replace("name: name, ", "");
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        assertThatThrownBy(() -> compiler.applyReporting(new EntityManifestParser().parse(without), without, null, hub))
            .isInstanceOf(EntityReadException.class).hasMessageStartingWith("an Entity of a tenant reads RbeBase, and this definition "
                + "would break it. That tenant is to apply or delete it first").hasMessageNotContaining("RbeMid");
        assertThatThrownBy(() -> compiler.deleteReporting(hub, "RbeBase", null, null))
            .isInstanceOf(EntityReadException.class).hasMessageStartingWith("an Entity of a tenant reads RbeBase");
    }

    /** A view the hub did not make is no obstacle to the same columns, and is named when they change. */
    @Test
    void aViewMadeByHandIsNamedOnlyWhenTheColumnsChange() {
        execSql(adminDs, "CREATE VIEW connector.rbe_stranger AS SELECT label FROM connector.v_rbemid");
        apply(BASE.replace("name: name", "other: name")).statusCode(200);
        apply(BASE.replace("name: name,", "name: name, other: other,")).statusCode(409).body("error", equalTo(
            "view connector.rbe_stranger reads entity RbeBase and the hub did not make it: drop it, then apply the entity again"));
    }

    /** What stands above RbeBase: the views as they are, the metric's version and the watch's baseline. */
    private String above() {
        return one("SELECT 'connector.v_rbemid'::regclass::oid || ' ' || 'connector.v_rbetop'::regclass::oid")
            + one("SELECT baseline_token::text || w.baseline_cause FROM core.process_row_watch w JOIN core.process_manifest m "
                + "ON m.id = w.process_id WHERE m.name = 'rbe-big'");
    }

    private String cause() {
        return one("SELECT baseline_cause FROM core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id "
            + "WHERE m.name = 'rbe-big'");
    }

    private String metric(String column) {
        return one("SELECT " + column + "::text FROM core.metric_manifest WHERE name = 'rbe_total'");
    }

    private String one(String sql) {
        return Jdbc.transaction(adminDs, "EntityReadByEntityIT", c -> {
            Jdbc.query(c, "EntityReadByEntityIT.tenant", "SELECT set_config('app.current_tenant', '1', true)", ps -> {}, rs -> 1);
            return Jdbc.query(c, "EntityReadByEntityIT.one", sql, ps -> {}, rs -> rs.getString(1)).getFirst();
        });
    }

    private static ValidatableResponse apply(String yaml) {
        return post("/api/entities/apply", yaml);
    }

    private static ValidatableResponse post(String door, String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml").body(yaml)
            .post(door).then().log().ifValidationFails();
    }

    private static ValidatableResponse delete(String entity) {
        return given().headers(TestIdentity.tenantAndUser(1)).delete("/api/entities/" + entity).then();
    }
}
