package io.lumnik.hub.connector.runtime;

import com.sun.net.httpserver.HttpServer;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.testsupport.GatedRelay;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * #2741: a source that goes silent mid-answer. Its run waited for ever, a cancel changed nothing, and it kept its place
 * among the hub's scheduled runs: four of them stopped every schedule, for all tenants.
 */
@QuarkusTest
@Timeout(120)
class SilentSourceIT {

    private static final RunTrigger SCHEDULE = new RunTrigger.Schedule("* * * * *");

    @Inject ConnectorEngine engine;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void a_cancel_ends_a_run_whose_database_went_silent_and_gives_its_place_back() throws Exception {
        execSql(adminDs, "DROP TABLE IF EXISTS public.src_silent, connector.t_src_silent");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_src_silent'");
        execSql(adminDs, "CREATE TABLE public.src_silent AS SELECT g::bigint AS src_id FROM generate_series(1, 100000) g");
        execSql(adminDs, "ALTER TABLE public.src_silent ADD PRIMARY KEY (src_id)");
        execSql(adminDs, "GRANT SELECT ON public.src_silent TO lumnik_app");
        URI db;
        try (Connection c = adminDs.getConnection()) {
            db = URI.create(c.getMetaData().getURL().substring("jdbc:".length()));
        }
        try (GatedRelay network = new GatedRelay(db.getHost(), db.getPort())) {
            UUID connector = connector("jdbc-generic", "{\"url\":\"jdbc:postgresql://127.0.0.1:" + network.port() + db.getPath()
                + "\",\"user\":\"lumnik_app\",\"password\":\"lumnik_app_dev_password\",\"dialect\":\"postgres\","
                + "\"schema\":\"public\",\"name\":\"src_silent\",\"mode\":\"full\",\"pk_columns\":[\"src_id\"]}", null);
            int places = places().availablePermits();
            Future<RunStatus> run = engine.submitAsync(connector, SCHEDULE);
            await().atMost(Duration.ofSeconds(30)).until(() -> chunks(connector) >= 2);

            network.holdAfter(1);
            assertThat(network.awaitHeld(Duration.ofSeconds(30))).as("a query left and nothing answers").isTrue();
            cancelled(connector, run, places);
        }
    }

    @Test
    void a_cancel_ends_a_run_whose_answer_stopped_half_way() throws Exception {
        CountDownLatch answering = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            HttpServer api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            api.setExecutor(threads);
            api.createContext("/items", x -> {
                x.sendResponseHeaders(200, 1000);
                x.getResponseBody().write("[{\"id\":1}".getBytes());
                x.getResponseBody().flush();
                answering.countDown();
                try {
                    end.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            api.start();
            try {
                UUID connector = connector("rest-generic", "{\"kind\":\"rest-generic\",\"base_url\":\"http://127.0.0.1:"
                    + api.getAddress().getPort() + "\"}", "{\"pagination\":{\"kind\":\"link-header\",\"response_path\":\"$\"},\"target\":{\"kind\":\"hybrid\",\"table\":\"ext.silent_items\","
                    + "\"unique_key\":\"$.id\"}}");
                int places = places().availablePermits();
                Future<RunStatus> run = engine.submitAsync(connector, SCHEDULE);
                assertThat(answering.await(30, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(300);   // the hub has the first bytes, and waits for the rest

                cancelled(connector, run, places);
            } finally {
                end.countDown();
                api.stop(0);
            }
        }
    }

    /** The cancel is asked: the run ends within seconds, its row says so, and its place among the scheduled is free. */
    private void cancelled(UUID connector, Future<RunStatus> run, int places) throws Exception {
        UUID id = Jdbc.queryOne(adminDs, "run", "SELECT id FROM connector.connector_run WHERE connector_id = ? "
            + "AND status = 'Running'", ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        assertThat(engine.cancel(id)).isTrue();

        run.get(15, TimeUnit.SECONDS);

        assertThat(Jdbc.query(adminDs, "row", "SELECT status || ': ' || error_message FROM connector.connector_run WHERE id = ?",
            ps -> ps.setObject(1, id), rs -> rs.getString(1))).isEqualTo(List.of("Cancelled: cancelled by user"));
        assertThat(places().availablePermits()).isEqualTo(places);
    }

    private Semaphore places() {
        return engine.scheduledRunPermits();
    }

    private long chunks(UUID connector) {
        return Jdbc.queryOne(adminDs, "chunks", "SELECT coalesce(max(chunk_count), 0) FROM connector.connector_run "
            + "WHERE connector_id = ?", ps -> ps.setObject(1, connector), rs -> rs.getLong(1)).orElse(0L);
    }

    private UUID connector(String type, String config, String endpointConfig) {
        UUID id = UUID.randomUUID();
        TenantContext.runAsSystem(() -> {
            Jdbc.update(adminDs, "connector", "INSERT INTO connector.connector(id, tenant_id, org_id, name, type_id, config) "
                + "VALUES (?, 1, 0, ?, ?, ?::jsonb)", ps -> {
                    ps.setObject(1, id);
                    ps.setString(2, "silent-" + id);
                    ps.setString(3, type);
                    ps.setString(4, config);
                });
            Jdbc.update(adminDs, "endpoint", "INSERT INTO connector.connector_endpoint(id, connector_id, tenant_id, org_id, "
                + "name, path, config) VALUES (?, ?, 1, 0, 'default', '/items', ?::jsonb)", ps -> {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, id);
                    ps.setString(3, endpointConfig == null ? "{}" : endpointConfig);
                });
        });
        return id;
    }
}
