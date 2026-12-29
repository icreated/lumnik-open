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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    private static final String SILENT_QUERY = "state = 'active' AND query LIKE '%src\\_never%' AND pid <> pg_backend_pid()";

    @Inject ConnectorEngine engine;
    @Inject ConnectorScheduler scheduler;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Each case counts the places: a run another class left behind gives its own back first. */
    @BeforeEach
    void every_place_is_free() {
        await().atMost(Duration.ofSeconds(60)).until(() -> places().freePlaces() == places().total());
    }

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
            int places = places().freePlaces();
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
                int places = places().freePlaces();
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

    /**
     * #2762: a database that is reachable and never answers cannot be told from a slow query, so its runs keep their places
     * until someone cancels them. One tenant's never hold them all: another tenant's connector, due with them, runs.
     */
    @Test
    void one_tenant_s_silent_sources_leave_a_place_to_the_others() throws Exception {
        execSql(adminDs, "CREATE OR REPLACE VIEW public.src_never AS SELECT 1::bigint AS src_id, pg_sleep(600)::text AS t");
        execSql(adminDs, "GRANT SELECT ON public.src_never TO lumnik_app");
        execSql(adminDs, "DROP TABLE IF EXISTS public.src_well");
        execSql(adminDs, "CREATE TABLE public.src_well AS SELECT 1::bigint AS src_id");
        execSql(adminDs, "GRANT SELECT ON public.src_well TO lumnik_app");
        int places = places().freePlaces();
        List<UUID> silent = new ArrayList<>();
        UUID well = scheduled(2, "src_well", "well");
        try {
            for (int i = 0; i < places; i++) silent.add(due(scheduled(1, "src_never", "never_" + i)));
            scheduler.tick();
            await().atMost(Duration.ofSeconds(30)).until(() -> running(silent) >= places - 1);

            due(well);
            scheduler.tick();

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(statuses(well)).containsExactly("Completed"));
            assertThat(running(silent)).as("the silent ones are still there").isEqualTo(places - 1);
        } finally {
            for (UUID c : silent) execSql(adminDs, "UPDATE connector.connector SET enabled = false WHERE id = '" + c + "'");
            execSql(adminDs, "UPDATE connector.connector SET enabled = false WHERE id = '" + well + "'");
            await().atMost(Duration.ofSeconds(60)).until(() -> {
                Jdbc.query(adminDs, "running", "SELECT id FROM connector.connector_run WHERE status = 'Running' AND connector_id = ANY (?)",
                    ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", silent.toArray())),
                    rs -> rs.getObject(1, UUID.class)).forEach(engine::cancel);
                return running(silent) == 0 && silent.stream().noneMatch(engine::hasPendingFanOut);
            });
            await().atMost(Duration.ofSeconds(30)).until(() -> places().freePlaces() == places);
            endSilentQueries();
        }
    }

    /**
     * The hub closed its side; PostgreSQL sleeps on to the end of the query, and the snapshot it holds keeps every
     * {@code CREATE INDEX CONCURRENTLY} of the classes that follow waiting (EntityMetricJoinApplyIT failed on it).
     */
    private void endSilentQueries() {
        Jdbc.query(adminDs, "end the silent", "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE " + SILENT_QUERY,
            ps -> {}, rs -> rs.getBoolean(1));
        await().atMost(Duration.ofSeconds(30)).until(() -> silentQueries() == 0);
    }

    private long silentQueries() {
        return Jdbc.queryOne(adminDs, "sleeping", "SELECT count(*) FROM pg_stat_activity WHERE " + SILENT_QUERY, ps -> {},
            rs -> rs.getLong(1)).orElseThrow();
    }

    private UUID scheduled(long tenant, String table, String target) {
        String url;
        try (Connection c = adminDs.getConnection()) {
            url = c.getMetaData().getURL();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        UUID id = connector("jdbc-generic", "{\"url\":\"" + url.replaceFirst("\\?.*", "") + "\",\"user\":\"lumnik_app\","
            + "\"password\":\"lumnik_app_dev_password\",\"dialect\":\"postgres\",\"schema\":\"public\",\"name\":\"" + table
            + "\",\"target\":\"" + target + "_" + System.nanoTime() + "\",\"mode\":\"full\",\"pk_columns\":[\"src_id\"]}", null);
        execSql(adminDs, "UPDATE connector.connector_endpoint SET tenant_id = " + tenant + " WHERE connector_id = '" + id + "'");
        // once a year, and made just now: scheduled, not due yet
        execSql(adminDs, "UPDATE connector.connector SET tenant_id = " + tenant + ", schedule = '0 0 1 1 *', enabled = true "
            + "WHERE id = '" + id + "'");
        return id;
    }

    private UUID due(UUID connector) {
        execSql(adminDs, "UPDATE connector.connector SET schedule = '* * * * *', created_at = now() - interval '5 minutes' "
            + "WHERE id = '" + connector + "'");
        return connector;
    }

    private int running(List<UUID> connectors) {
        return (int) connectors.stream().filter(c -> statuses(c).contains("Running")).count();
    }

    private List<String> statuses(UUID connector) {
        return Jdbc.query(adminDs, "statuses", "SELECT status FROM connector.connector_run WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getString(1));
    }

    /** The cancel is asked: the run ends within seconds, its row says so, and its place among the scheduled is free. */
    private void cancelled(UUID connector, Future<RunStatus> run, int places) throws Exception {
        UUID id = Jdbc.queryOne(adminDs, "run", "SELECT id FROM connector.connector_run WHERE connector_id = ? "
            + "AND status = 'Running'", ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        assertThat(engine.cancel(id)).isTrue();

        run.get(15, TimeUnit.SECONDS);

        assertThat(Jdbc.query(adminDs, "row", "SELECT status || ': ' || error_message FROM connector.connector_run WHERE id = ?",
            ps -> ps.setObject(1, id), rs -> rs.getString(1))).isEqualTo(List.of("Cancelled: cancelled by user"));
        assertThat(places().freePlaces()).isEqualTo(places);
    }

    private RunPlaces places() {
        return engine.scheduledRunPlaces();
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
