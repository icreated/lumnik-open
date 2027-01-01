package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.destination.FileDestination;
import io.lumnik.hub.export.destination.FileDestinationRegistry;
import io.lumnik.hub.metric.MetricDefinitionLock;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2516: an Export delivering a column its Entity joins from a metric delivers the measure's figure, in the measure's
 * unit. The metric's apply moving that unit suspends it, as an Entity's apply moving a unit does (#2485), until it is
 * applied again once its receiver expects the new unit.
 */
@QuarkusTest
class ExportJoinedUnitIT {

    private static final String INVOICES = """
        kind: Entity
        name: EujFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_euj_factures
            map: { facture: facture, client: client, solde: solde }
        """;

    private static final String METRIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: euj_echu
        spec:
          scope: credit
          title: Echu
          source:
            entity: EujFacture
          materialize: true
          by: [client]
          measures:
            echu: { sum: solde, unit: EUR }
            echu_usd: { sum: solde, unit: USD }
        """;

    private static final String ORDERS = """
        kind: Entity
        name: EujCommande
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_euj_commandes
            map: { commande: commande, client: client }
        joins:
          - metric: euj_echu
            on: { client: client }
            map: { echu: echu }
        """;

    private static final String SUSPENDED = "export 'euj-out' is suspended: the unit of echu changed, from EUR to USD — "
        + "apply it again once its receiver expects the new unit";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @InjectSpy MetricStore metrics;
    @InjectSpy FileDestinationRegistry destinations;

    /** The invoices, the metric over them and the orders joining it, all applied as {@code tenant}; read by tenant 1. */
    private void joined(long tenant) throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, tenant, "t_euj_factures", "v_eujfacture", "facture", "client",
            "solde numeric");
        EntitySourceTableFixture.create(adminDs, tenant, "t_euj_commandes", "v_eujcommande", "commande", "client");
        for (long reader : List.of(1L, tenant)) {
            RegisteredTables.register(adminDs, reader, "t_euj_factures");
            RegisteredTables.register(adminDs, reader, "t_euj_commandes");
        }
        apply(tenant, "/api/entities/apply", INVOICES).statusCode(200);
        apply(tenant, "/api/metrics/apply", METRIC).statusCode(200);
        apply(tenant, "/api/entities/apply", ORDERS).statusCode(200);
    }

    @AfterEach
    void clean() {
        for (String sql : List.of("DELETE FROM connector.export_run WHERE export_name LIKE 'euj-%'",
                "DELETE FROM connector.export_manifest WHERE name LIKE 'euj-%'",
                "DROP VIEW IF EXISTS connector.v_eujcommande",
                "DELETE FROM connector.entity_manifest WHERE name = 'eujcommande'"))
            execSql(adminDs, sql);
        MetricBuilds.drop(adminDs, "euj_echu");
        for (String sql : List.of("DROP VIEW IF EXISTS connector.v_eujfacture",
                "DELETE FROM connector.entity_manifest WHERE name = 'eujfacture'",
                "DROP TABLE IF EXISTS connector.t_euj_factures, connector.t_euj_commandes",
                "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_euj_factures', 't_euj_commandes')"))
            execSql(adminDs, sql);
    }

    private static String export(String columns) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: euj-out
            spec:
              scope: credit
              source:
                entity: EujCommande
              columns: [%s]
              order: [commande]
              format:
                kind: csv
              destination:
                kind: sftp
                host: exchange.example.com
                user: lumnik
                path: /out/export.csv
                key_env: TEST_SFTP_KEY
                host_key_fingerprint: "SHA256:AAAA"
              mode: snapshot
            """.formatted(columns);
    }

    private static ValidatableResponse apply(long tenant, String door, String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(tenant))
            .contentType("application/yaml; charset=UTF-8").body(yaml).post(door).then().log().ifValidationFails();
    }

    private static ValidatableResponse listed() {
        return given().headers(TestIdentity.tenantAndUser(1)).get("/api/exports").then().statusCode(200);
    }

    private Timestamp now() {
        return Jdbc.queryOne(adminDs, "ExportJoinedUnitIT.now", "SELECT clock_timestamp()", ps -> {},
            rs -> rs.getTimestamp(1)).orElseThrow();
    }

    /** What tenant 1's trail records of {@code euj-out} suspended since {@code since}: suspended, scope, reason. */
    private List<String> suspensionsAudited(Timestamp since) {
        return Jdbc.query(adminDs, "ExportJoinedUnitIT.audit", "SELECT changes->>'suspended' || ' ' || "
            + "(changes->>'scope') || ' ' || (changes->>'reason') FROM core.audit_outbox WHERE tenant_id = 1 "
            + "AND entity_type = 'Export' AND entity_key = 'euj-out' AND operation = 'UPDATE' AND created_at >= ?",
            ps -> ps.setTimestamp(1, since), rs -> rs.getString(1));
    }

    /** The metric moving the unit of a joined column an Export delivers suspends it: said, audited, its runs refused. */
    @Test
    void aMetricMovingAJoinedUnitSuspendsAnExportDeliveringIt() throws Exception {
        joined(1L);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        Timestamp since = now();
        apply(1L, "/api/metrics/apply", METRIC.replace("echu: { sum: solde, unit: EUR }",
            "echu: { sum: solde, unit: USD }")).statusCode(200).body("warnings", hasItem(SUSPENDED));
        listed().body("find { it.name == 'euj-out' }.unitSuspended", is("the unit of echu changed, from EUR to USD"));
        assertThat(suspensionsAudited(since)).containsExactly("true credit " + SUSPENDED.substring(
            "export 'euj-out' is suspended: ".length()));
        given().headers(TestIdentity.tenantAndUser(1)).post("/api/exports/euj-out/runs").then().statusCode(409)
            .body("error", is(SUSPENDED));
    }

    /**
     * #2870: the run of an export whose joined metric has no result says why, on the connection its lock already holds: with
     * every one of the admin pool held by an export, a second one is never had, and the reason was lost with it.
     */
    @Test
    void aRunOverAMetricWithNoResultSaysWhyWithoutASecondConnection() throws Exception {
        joined(1L);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        execSql(adminDs, "UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'EujFacture has no column solde' "
            + "WHERE name = 'euj_echu'");
        FileDestination nowhere = mock(FileDestination.class);
        when(nowhere.open()).thenReturn(OutputStream.nullOutputStream());
        doReturn(nowhere).when(destinations).build(any());
        clearInvocations(metrics);

        given().headers(TestIdentity.tenantAndUser(1)).post("/api/exports/euj-out/runs").then().statusCode(202);

        await().atMost(Duration.ofSeconds(30)).until(() -> failure() != null);
        assertThat(failure()).startsWith("metric euj_echu is invalid: EujFacture has no column solde");
        verify(metrics, never()).find(anyLong(), eq("euj_echu"));
    }

    private String failure() {
        return Jdbc.queryOne(adminDs, "ExportJoinedUnitIT.failure", "SELECT failure_reason FROM connector.export_run "
            + "WHERE tenant_id = 1 AND export_name = 'euj-out' AND failure_reason IS NOT NULL", ps -> {},
            rs -> rs.getString(1)).orElse(null);
    }

    /** Applied again, its receiver expecting the new unit: the suspension is lifted. */
    @Test
    void theExportAppliedAgainIsNoLongerSuspended() throws Exception {
        joined(1L);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        apply(1L, "/api/metrics/apply", METRIC.replace("echu: { sum: solde, unit: EUR }",
            "echu: { sum: solde, unit: USD }")).statusCode(200);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        listed().body("find { it.name == 'euj-out' }.unitSuspended", nullValue());
    }

    /** An Export delivering no joined column moved, or another name of the same unit: nothing is suspended. */
    @Test
    void anExportNotReadingAMovedUnitIsNotSuspended() throws Exception {
        joined(1L);
        apply(1L, "/api/exports/apply", export("commande, client")).statusCode(200);
        apply(1L, "/api/metrics/apply", METRIC.replace("echu: { sum: solde, unit: EUR }",
            "echu: { sum: solde, unit: USD }")).statusCode(200).body("warnings", nullValue());
        listed().body("find { it.name == 'euj-out' }.unitSuspended", nullValue());

        apply(1L, "/api/metrics/apply", METRIC.replace("unit: EUR", "unit: lb")).statusCode(200);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        apply(1L, "/api/metrics/apply", METRIC.replace("unit: EUR", "unit: lbs")).statusCode(200)
            .body("warnings", nullValue());
        listed().body("find { it.name == 'euj-out' }.unitSuspended", nullValue());
    }

    /** The Entity joining the column from a measure in another unit moves it too: its apply suspends the Export. */
    @Test
    void anEntityJoiningTheColumnFromAMeasureInAnotherUnitSuspendsTheExport() throws Exception {
        joined(1L);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        apply(1L, "/api/entities/apply", ORDERS.replace("map: { echu: echu }", "map: { echu_usd: echu }"))
            .statusCode(200).body("warnings", hasItem(SUSPENDED));
    }

    /** On a shared metric, another tenant's Export is suspended, in its own trail; the hub's answer says nothing of it. */
    @Test
    void aSharedMetricSuspendsAnotherTenantsExportSayingNothingOfIt() throws Exception {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        joined(hub);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        Timestamp since = now();
        apply(hub, "/api/metrics/apply", METRIC.replace("echu: { sum: solde, unit: EUR }",
            "echu: { sum: solde, unit: USD }")).statusCode(200)
            .body("warnings", anyOf(nullValue(), not(hasItem(SUSPENDED))));
        listed().body("find { it.name == 'euj-out' }.unitSuspended", is("the unit of echu changed, from EUR to USD"));
        assertThat(suspensionsAudited(since)).hasSize(1);
    }

    /**
     * The Export's apply holds the definition of each metric its Entity joins, shared: a metric's apply moving a unit
     * waits for it, then suspends what it acknowledged — never the other way round.
     */
    @Test
    void anExportApplyHoldsTheMetricsItsEntityJoins() throws Exception {
        joined(1L);
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            MetricDefinitionLock.exclusive(holder, "euj_echu");
            CompletableFuture<ValidatableResponse> applying =
                CompletableFuture.supplyAsync(() -> apply(1L, "/api/exports/apply", export("commande, echu")),
                    TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, holder);
            holder.rollback();
            applying.get(30, TimeUnit.SECONDS).statusCode(200);
        }
    }

    /**
     * A metric's apply suspending the Export while the Export is applied again: the apply waits for it, then lifts the
     * suspension and says so — never lifts one it did not read.
     */
    @Test
    void aSuspensionCommittedWhileAnExportIsAppliedIsSaidLifted() throws Exception {
        joined(1L);
        apply(1L, "/api/exports/apply", export("commande, echu")).statusCode(200);
        CompletableFuture<ValidatableResponse> applying;
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            MetricDefinitionLock.exclusive(holder, "euj_echu");
            try (Statement st = holder.createStatement()) {   // as the metric's apply suspends it
                st.executeUpdate("UPDATE connector.export_manifest SET unit_suspended = 'the unit of echu changed, from "
                    + "EUR to USD' WHERE tenant_id = 1 AND name = 'euj-out'");
            }
            applying = CompletableFuture.supplyAsync(() -> apply(1L, "/api/exports/apply", export("commande, echu")),
                TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, holder);
            holder.commit();
        }
        applying.get(30, TimeUnit.SECONDS).statusCode(200)
            .body("unitSuspension", is("the unit of echu changed, from EUR to USD"));
        listed().body("find { it.name == 'euj-out' }.unitSuspended", nullValue());
    }
}
