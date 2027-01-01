package io.lumnik.hub.connector.runtime;

import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.testsupport.EventItSupport;
import io.quarkus.arc.Arc;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@QuarkusTest
class EndpointResolverIT {

    @Inject EndpointResolver resolver;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ConnectorRunRepository runs;
    @InjectSpy FlatConnectorEndpointMigration migration;
    @Inject UserTransaction utx;

    @Test
    void connector_with_two_endpoints_returns_both() {
        UUID connectorId = EventItSupport.runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("two-ep-" + System.nanoTime());
            c.setTypeId("jdbc-generic");
            c.setConfig(Map.of("url", "jdbc:x", "user", "u", "dialect", "postgres"));
            connectors.persist(c);
            connectors.flush();
            persistEndpoint(c.getId(), "t_a");
            persistEndpoint(c.getId(), "t_b");
            return c.getId();
        });

        List<UUID> ids = TenantContext.callAsSystem(() -> resolver.resolveEnabled(connectorId));
        assertThat(ids).hasSize(2);
    }

    @Test
    void flat_jdbc_connector_without_endpoints_lazily_creates_one_synthetic() {
        UUID connectorId = EventItSupport.runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("flat-jdbc-" + System.nanoTime());
            c.setTypeId("jdbc-generic");
            c.setConfig(Map.of(
                "url", "jdbc:postgresql://x/y", "user", "u", "dialect", "postgres",
                "table-schema", "public", "table-name", "src_demo",
                "mode", "full", "pk-columns", List.of("src_demo_id"), "chunk-size", 500));
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });

        List<UUID> ids = TenantContext.callAsSystem(() -> resolver.resolveEnabled(connectorId));
        assertThat(ids).hasSize(1);

        ConnectorEndpoint ep = TenantContext.callAsSystem(() -> endpoints.findById(ids.get(0)));
        assertThat(ep.getName()).isEqualTo("src_demo");
        assertThat(ep.getConfig()).containsEntry("schema", "public");
        assertThat(ep.getConfig()).containsEntry("name", "src_demo");
        assertThat(ep.getConfig()).containsEntry("pk_columns", List.of("src_demo_id"));
        assertThat(ep.getConfig()).containsEntry("mode", "full");
    }

    /**
     * #2107: the first runs of a flat connector, submitted together, each found no endpoint and each created one; the
     * second insert met the unique name and its whole run failed. Every caller gets the one endpoint.
     */
    @Test
    void concurrent_first_resolutions_share_one_synthetic_endpoint() throws Exception {
        final int callers = 8;
        for (int round = 0; round < 5; round++) {
            UUID connectorId = EventItSupport.runInTxAsSystem(utx, () -> {
                Connector c = new Connector();
                c.setTenantId(1L);
                c.setName("flat-race-" + System.nanoTime());
                c.setTypeId("hello-world");
                c.setConfig(Map.of("count", 1));
                connectors.persist(c);
                connectors.flush();
                return c.getId();
            });
            CyclicBarrier start = new CyclicBarrier(callers);
            ExecutorService pool = Executors.newFixedThreadPool(callers);
            try {
                List<Future<List<UUID>>> resolved = new ArrayList<>();
                for (int i = 0; i < callers; i++) {
                    resolved.add(pool.submit(() -> {
                        var requestContext = Arc.container().requestContext();
                        requestContext.activate();
                        try {
                            start.await(10, TimeUnit.SECONDS);
                            return TenantContext.callAsSystem(() -> resolver.resolveEnabled(connectorId));
                        } finally {
                            requestContext.deactivate();
                        }
                    }));
                }
                Set<UUID> ids = new HashSet<>();
                for (Future<List<UUID>> f : resolved) {
                    List<UUID> one = f.get(30, TimeUnit.SECONDS);   // a lost insert used to throw here
                    assertThat(one).hasSize(1);
                    ids.addAll(one);
                }
                assertThat(ids).as("round %d: one endpoint for every caller", round).hasSize(1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void flat_hello_world_without_endpoints_creates_synthetic_carrying_count() {
        UUID connectorId = EventItSupport.runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("flat-hello-" + System.nanoTime());
            c.setTypeId("hello-world");
            c.setConfig(Map.of("count", 1));
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });

        List<UUID> ids = TenantContext.callAsSystem(() -> resolver.resolveEnabled(connectorId));
        assertThat(ids).hasSize(1);

        ConnectorEndpoint ep = TenantContext.callAsSystem(() -> endpoints.findById(ids.get(0)));
        assertThat(ep.getConfig()).containsEntry("count", 1);
    }

    /** #2874: what left the manifest, or was turned off, is not read by a run asked by hand either. */
    @Test
    void a_connector_whose_endpoints_are_all_off_runs_none() {
        UUID connectorId = EventItSupport.runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("all-off-" + System.nanoTime());
            c.setTypeId("jdbc-generic");
            c.setConfig(Map.of("url", "jdbc:postgresql://x/y", "user", "u", "dialect", "postgres"));
            connectors.persist(c);
            connectors.flush();
            persistEndpoint(c.getId(), "t_left");
            persistEndpoint(c.getId(), "t_off");
            endpoints.update("enabled = false where connectorId = ?1", c.getId());
            return c.getId();
        });

        assertThat(TenantContext.callAsSystem(() -> resolver.resolveEnabled(connectorId))).isEmpty();
        given().headers(TestIdentity.tenantAndUser(1)).post("/api/platform/connectors/" + connectorId + "/run")
            .then().statusCode(422).body("error", containsString("no runnable endpoint"));
        assertThat(TenantContext.callAsSystem(() -> runs.count("connectorId", connectorId))).as("no run was made").isZero();
    }

    /** #2874: an apply writes the first endpoint, and turns it off, between this run's count and its own insert. */
    @Test
    void an_endpoint_that_arrives_off_while_the_run_resolves_is_not_run() {
        UUID connectorId = EventItSupport.runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("off-meanwhile-" + System.nanoTime());
            c.setTypeId("hello-world");
            c.setConfig(Map.of("count", 1));
            connectors.persist(c);
            connectors.flush();
            return c.getId();
        });
        doAnswer(ensure -> {
            QuarkusTransaction.requiringNew().run(() -> {
                persistEndpoint(connectorId, "t_meanwhile");
                endpoints.update("enabled = false where connectorId = ?1", connectorId);
            });
            return ensure.callRealMethod();
        }).when(migration).ensureSyntheticEndpoint(any());

        assertThat(TenantContext.callAsSystem(() -> resolver.resolveEnabled(connectorId))).isEmpty();
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private void persistEndpoint(UUID connectorId, String name) {
        ConnectorEndpoint ep = new ConnectorEndpoint();
        ep.setTenantId(1L);
        ep.setConnectorId(connectorId);
        ep.setName(name);
        ep.setMethod("GET");
        ep.setPath("/" + name);
        ep.setEnabled(true);
        ep.setConfig(Map.of("schema", "public", "name", name, "mode", "full",
            "pk_columns", List.of(name + "_id")));
        endpoints.persist(ep);
        endpoints.flush();
    }
}
