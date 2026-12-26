package io.lumnik.hub.connector.runtime;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import io.lumnik.hub.testsupport.TestServers;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.configureFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * #2164 end to end: a real REST run whose endpoint writes a hybrid {@code connector.*} table reaches every observer of
 * a run's ending, as a {@code t_*} write does. Each test runs the connector once (the table is made), declares what
 * observes it, then runs it again with one more item and watches the observer act on that second run.
 */
@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
class HybridRunObserversIT {

    private static final String SCOPE = "hyrun2164";
    private static final String PATH = "/v1/orders";

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject SchemaRefreshSpy spy;
    @Inject SchemaCardStore cards;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    static WireMockServer wm;

    @BeforeAll static void up()   { wm = new WireMockServer(TestServers.onLoopback()); wm.start(); configureFor("localhost", wm.port()); }
    @AfterAll  static void down() { if (wm != null) wm.stop(); }

    private String bare;
    private UUID connector;

    @BeforeEach
    void connector() {
        bare = "hyrun_" + Math.abs(System.nanoTime());
        serve("{\"id\":\"a\",\"name\":\"Ada\",\"status\":\"SAISIE\"}");
        connector = restConnector("connector." + bare);
        run();   // the table is made: what observes it can now be declared
    }

    @Test
    void the_run_names_its_rest_table() {
        UUID second = secondRun();

        await().atMost(Duration.ofSeconds(30)).until(() -> spy.tablesWritten(second) != null);
        assertThat(spy.tablesWritten(second)).contains("connector." + bare);
    }

    @Test
    void incremental_resolution_resolves_the_rows_a_rest_run_changed() {
        apply("/api/entities/apply", """
            kind: Entity
            name: HyRes%s
            scopes: [%s]
            sources:
              - table: %s
                map: { external_id: ref, name: name }
            resolution:
              identity:
                %s: ref
              cascade:
                - id: by-name
                  exact: { fields: [name] }
            """.formatted(suffix(), SCOPE, bare, bare));

        secondRun();

        await().atMost(Duration.ofSeconds(30)).until(() -> resolved().contains("b"));
        assertThat(resolved()).as("a, left unchanged by the second run, is not read again").containsExactly("b");
    }

    /** A workflow reads a REST table through the Entity that fuses it: the run names the table, never the view. */
    @Test
    void the_workflow_ingestion_check_runs_after_a_rest_run() {
        String workflow = "wf-hyrun-" + suffix();
        String entity = "HyWf" + suffix();
        apply("/api/entities/apply", """
            kind: Entity
            name: %s
            match: [ref]
            scopes: [%s]
            sources:
              - table: %s
                map: { external_id: ref, status: status }
            """.formatted(entity, SCOPE, bare));
        applyWatchingWorkflow(workflow, "connector.v_" + entity.toLowerCase());

        secondRun();

        await().atMost(Duration.ofSeconds(30)).until(() -> undeclaredEvents(workflow) == 1);
    }

    /** A REST table under ext is watched directly: the run names it (#2164, which lifted #1820's refusal). */
    @Test
    void the_workflow_ingestion_check_on_an_ext_rest_table_runs_after_its_run() {
        String workflow = "wf-hyext-" + suffix();
        String table = "ext." + bare;
        connector = restConnector(table);   // the stub @BeforeEach serves stays
        run();
        applyWatchingWorkflow(workflow, table);

        secondRun();

        await().atMost(Duration.ofSeconds(30)).until(() -> undeclaredEvents(workflow) == 1);
    }

    @Test
    void a_materialised_metric_over_a_rest_source_is_owed_by_the_run() {
        String entity = "HyMet" + suffix();
        String metric = "hymet" + suffix();
        apply("/api/entities/apply", """
            kind: Entity
            name: %s
            match: [ref]
            scopes: [%s]
            sources:
              - table: %s
                map: { external_id: ref, status: status }
            """.formatted(entity, SCOPE, bare));
        apply("/api/metrics/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: %s
              title: Orders
              materialize: true
              source:
                entity: %s
              by: [status]
              measures:
                n: { count: rows }
            """.formatted(metric, SCOPE, entity));
        Jdbc.update(adminDs, "start from none", "DELETE FROM core.metric_refresh WHERE metric = ?",
            ps -> ps.setString(1, metric));

        UUID second = secondRun();

        await().atMost(Duration.ofSeconds(30)).until(() -> ("run " + second).equals(obligation(metric)));
    }

    private UUID secondRun() {
        serve("{\"id\":\"a\",\"name\":\"Ada\",\"status\":\"SAISIE\"}",
            "{\"id\":\"b\",\"name\":\"Bob\",\"status\":\"Bizarre\"}");
        return run();
    }

    private void serve(String... items) {
        stubFor(get(urlPathEqualTo(PATH)).withQueryParam("offset", equalTo("0"))
            .willReturn(okJson("{\"total\":" + items.length + ",\"data\":[" + String.join(",", items) + "]}")));
        stubFor(get(urlPathEqualTo(PATH)).withQueryParam("offset", equalTo(String.valueOf(items.length)))
            .willReturn(okJson("{\"total\":" + items.length + ",\"data\":[]}")));
    }

    /** Runs the connector to its end and returns the run's id. */
    private UUID run() {
        RunStatus s = TenantContext.callAsSystem(() -> engine.runSync(connector, new RunTrigger.Manual(1L)));
        assertThat(s).isInstanceOf(RunStatus.Completed.class);
        return Jdbc.queryOne(adminDs, "run", "SELECT id FROM connector.connector_run WHERE connector_id = ? "
            + "ORDER BY started_at DESC LIMIT 1", ps -> ps.setObject(1, connector), rs -> (UUID) rs.getObject(1))
            .orElseThrow();
    }

    private UUID restConnector(String table) {
        return TenantContext.callAsSystem(() -> {
            try {
                utx.begin();
                var c = new Connector();
                c.setTenantId(1L);
                c.setName("hyrun-" + System.nanoTime());
                c.setTypeId("rest-generic");
                c.setTags(List.of(SCOPE));
                c.setConfig(Map.of("kind", "rest-generic", "base_url", "http://localhost:" + wm.port()));
                connectors.persist(c);
                connectors.flush();
                var ep = new ConnectorEndpoint();
                ep.setConnectorId(c.getId());
                ep.setTenantId(1L);
                ep.setName("orders");
                ep.setMethod("GET");
                ep.setPath(PATH);
                ep.setEnabled(true);
                ep.setConfig(Map.of(
                    "pagination", Map.of("kind", "offset", "offset_param", "offset", "limit_param", "limit",
                        "limit", 10, "total_path", "$.total", "response_path", "$.data"),
                    "incremental", Map.of("mode", "full"),
                    "target", Map.of("kind", "hybrid", "table", table, "unique_key", "$.id", "promote", List.of(
                        Map.of("name", "name", "path", "$.name", "type", "text"),
                        Map.of("name", "status", "path", "$.status", "type", "text")))));
                endpoints.persist(ep);
                utx.commit();
                return c.getId();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** A workflow over {@code table}'s status that checks after each import. */
    private void applyWatchingWorkflow(String workflow, String table) {
        TenantContext.runAsSystem(() -> cards.save(1L, "registry", new SchemaCard(SCOPE, List.of())));
        apply("/api/workflows/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: %s }
            spec:
              scope: %s
              provenance: declared
              on: { table: %s, column: status }
              check: { trigger: ingestion }
              states:
                - { code: SAISIE, initial: true }
                - { code: LIVREE, terminal: true }
              transitions:
                - { from: [SAISIE], to: LIVREE }
            """.formatted(workflow, SCOPE, table));
    }

    private static void apply(String door, String yaml) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(yaml).post(door).then().log().ifValidationFails().statusCode(200);
    }

    private String suffix() {
        return bare.substring("hyrun_".length());
    }

    private List<String> resolved() {
        return Jdbc.query(adminDs, "resolved", "SELECT source_id FROM core.entity_identity WHERE tenant_id = 1 "
            + "AND source = ? ORDER BY source_id", ps -> ps.setString(1, bare), rs -> rs.getString(1));
    }

    private long undeclaredEvents(String workflow) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = 1 "
            + "AND event_type = 'workflow.undeclared." + workflow + "'");
    }

    private String obligation(String metric) {
        return Jdbc.queryOne(adminDs, "obligation", "SELECT reason || ' ' || coalesce(triggering_run_id::text, 'null') "
            + "FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, metric),
            rs -> rs.getString(1)).orElse(null);
    }
}
