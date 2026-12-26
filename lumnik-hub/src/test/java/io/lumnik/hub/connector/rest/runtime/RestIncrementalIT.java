package io.lumnik.hub.connector.rest.runtime;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.testsupport.TestServers;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Incremental + cross-run IT for the {@code rest-generic} engine bridge.
 *
 * <p>Proves two things the {@link RestEndpointReader} cursor change fixes:
 * <ol>
 *   <li><b>FULL re-run idempotency</b> — re-running the SAME connector/endpoint re-reads everything
 *       (runId-discriminated cursor), not the latent {@code {"phase":"done"}} short-circuit that
 *       would ingest 0 on the second run.</li>
 *   <li><b>WATERMARK incremental</b> — the stored watermark is sent as the configured query param on
 *       the next run's first request, so only the delta is fetched; the new watermark is persisted.</li>
 * </ol>
 */
@QuarkusTest
class RestIncrementalIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRunRepository runs;
    @Inject EntityManager em;
    @Inject UserTransaction utx;

    static WireMockServer wm;

    @BeforeAll
    static void start() {
        wm = new WireMockServer(TestServers.onLoopback());
        wm.start();
        configureFor("localhost", wm.port());
    }

    @AfterAll
    static void stop() {
        if (wm != null) wm.stop();
    }

    @BeforeEach
    void reset() {
        wm.resetAll();
    }

    /** Seeds a connector + one endpoint via native SQL (tenant 1 / org 0) and returns the connector + endpoint ids. */
    private UUID[] seed(String connJson, String path, String epJson) {
        UUID connId = UUID.randomUUID();
        UUID epId = UUID.randomUUID();
        TenantContext.runAsSystem(() -> {
            try {
                utx.begin();
                em.createNativeQuery(
                        "INSERT INTO connector.connector"
                        + "(id, tenant_id, org_id, name, type_id, config)"
                        + " VALUES (:id, 1, 0, :name, 'rest-generic', CAST(:cfg AS jsonb))")
                    .setParameter("id", connId)
                    .setParameter("name", "inc-rt-" + connId)
                    .setParameter("cfg", connJson)
                    .executeUpdate();
                em.createNativeQuery(
                        "INSERT INTO connector.connector_endpoint"
                        + "(id, connector_id, tenant_id, org_id, name, path, config)"
                        + " VALUES (:id, :connId, 1, 0, :name, :path, CAST(:cfg AS jsonb))")
                    .setParameter("id", epId)
                    .setParameter("connId", connId)
                    .setParameter("name", "items-" + epId)
                    .setParameter("path", path)
                    .setParameter("cfg", epJson)
                    .executeUpdate();
                utx.commit();
            } catch (Exception e) {
                try { utx.rollback(); } catch (Exception _) { /* rollback best-effort: original exception propagates */ }
                throw new RuntimeException(e);
            }
        });
        return new UUID[]{connId, epId};
    }

    private long count(String table) {
        return TenantContext.callAsSystem(() -> {
            utx.begin();
            try {
                Number n = (Number) em.createNativeQuery("SELECT count(*) FROM " + table).getSingleResult();
                return n.longValue();
            } finally {
                utx.commit();
            }
        });
    }

    /** The tuple version (xmin) of every row, in external_id order. */
    private List<String> xmins(String table) {
        return runInTxAsSystem(utx, () -> {
            @SuppressWarnings("unchecked")
            List<String> rows = em.createNativeQuery(
                "SELECT xmin::text FROM " + table + " ORDER BY external_id").getResultList();
            return rows;
        });
    }

    private ConnectorRun latestRun(UUID connectorId) {
        return TenantContext.callAsSystem(() ->
            runs.findLatestActiveByConnector(connectorId)
                .orElseThrow(() -> new AssertionError("expected a run for connector " + connectorId)));
    }

    private String persistedWatermark(UUID endpointId) {
        return TenantContext.callAsSystem(() -> {
            utx.begin();
            try {
                Object v = em.createNativeQuery(
                        "SELECT cursor_value ->> 'watermark' FROM connector.connector_cursor WHERE endpoint_id = :ep")
                    .setParameter("ep", endpointId)
                    .getSingleResult();
                return v == null ? null : v.toString();
            } finally {
                utx.commit();
            }
        });
    }

    /** A) FULL re-run idempotency — the second runSync must re-read + upsert (count stays 3, not 0). */
    @Test
    void full_rerun_is_idempotent() {
        String path = "/v1/full";
        String table = "ext.c2_full_" + Math.abs(System.nanoTime());
        stubFor(get(urlPathEqualTo(path)).withQueryParam("offset", equalTo("0")).withQueryParam("limit", equalTo("100"))
            .willReturn(okJson("{\"total\":3,\"data\":[{\"id\":\"a\",\"name\":\"X\"},{\"id\":\"b\",\"name\":\"Y\"},{\"id\":\"c\",\"name\":\"Z\"}]}")));

        UUID[] ids = seed(
            "{\"kind\":\"rest-generic\",\"base_url\":\"http://localhost:" + wm.port()
                + "\",\"default_rate_limit\":\"100/s\"}",
            path,
            "{\"pagination\":{\"kind\":\"offset\",\"offset_param\":\"offset\",\"limit_param\":\"limit\",\"limit\":100,"
                + "\"total_path\":\"$.total\",\"response_path\":\"$.data\"},"
                + "\"incremental\":{\"mode\":\"full\"},"
                + "\"target\":{\"kind\":\"hybrid\",\"table\":\"" + table + "\",\"unique_key\":\"$.id\","
                + "\"promote\":[{\"name\":\"name\",\"path\":\"$.name\",\"type\":\"text\"}]}}");
        UUID connId = ids[0];

        RunStatus s1 = TenantContext.callAsSystem(() -> engine.runSync(connId, new RunTrigger.Manual(1L)));
        assertInstanceOf(RunStatus.Completed.class, s1);
        assertEquals(3L, count(table), "first run should ingest 3");
        List<String> firstXmins = xmins(table);

        // Re-run the SAME connector/endpoint. The latent {"phase":"done"} cursor would make this 0.
        RunStatus s2 = TenantContext.callAsSystem(() -> engine.runSync(connId, new RunTrigger.Manual(1L)));
        assertInstanceOf(RunStatus.Completed.class, s2);
        assertEquals(3L, count(table), "FULL re-run must re-read + upsert — count stays 3, not 0");

        // #903: the payload came back identical, so no row is rewritten — yet the run still
        // accounts every row it read as written: in = out + skipped, nothing dropped.
        assertEquals(firstXmins, xmins(table), "an unchanged re-read must leave every tuple as it was");
        ConnectorRun rerun = latestRun(connId);
        assertEquals(3L, rerun.getRecordsIn(), "records_in");
        assertEquals(3L, rerun.getRecordsOut(), "records_out: an unchanged row still counts as written");
        assertEquals(0L, rerun.getRecordsSkipped(), "records_skipped");
    }

    /** B + C) WATERMARK incremental delta, then idempotent re-run with no new data. */
    @Test
    void watermark_incremental_delta_then_idempotent() {
        String path = "/v1/wm";
        String table = "ext.c2_wm_" + Math.abs(System.nanoTime());

        // Run 1: no updated_since param → a,b (max updated_at = 2026-01-02).
        stubFor(get(urlPathEqualTo(path)).withQueryParam("updated_since", absent())
            .willReturn(okJson("{\"data\":[{\"id\":\"a\",\"name\":\"X\",\"updated_at\":\"2026-01-01\"},"
                + "{\"id\":\"b\",\"name\":\"Y\",\"updated_at\":\"2026-01-02\"}]}")));
        // Run 2: request carries updated_since=2026-01-02 → only c (updated_at 2026-01-03).
        stubFor(get(urlPathEqualTo(path)).withQueryParam("updated_since", equalTo("2026-01-02"))
            .willReturn(okJson("{\"data\":[{\"id\":\"c\",\"name\":\"Z\",\"updated_at\":\"2026-01-03\"}]}")));

        UUID[] ids = seed(
            "{\"kind\":\"rest-generic\",\"base_url\":\"http://localhost:" + wm.port()
                + "\",\"default_rate_limit\":\"100/s\"}",
            path,
            "{\"pagination\":{\"kind\":\"page\",\"page_param\":\"page\",\"size_param\":\"size\",\"size\":100,"
                + "\"start_page\":1,\"has_more_path\":\"$.has_more\",\"response_path\":\"$.data\"},"
                + "\"incremental\":{\"mode\":\"watermark\",\"watermark_path\":\"$.updated_at\",\"param\":\"updated_since\"},"
                + "\"target\":{\"kind\":\"hybrid\",\"table\":\"" + table + "\",\"unique_key\":\"$.id\","
                + "\"promote\":[{\"name\":\"name\",\"path\":\"$.name\",\"type\":\"text\"}]}}");
        UUID connId = ids[0];
        UUID epId = ids[1];

        // Run 1.
        RunStatus s1 = TenantContext.callAsSystem(() -> engine.runSync(connId, new RunTrigger.Manual(1L)));
        assertInstanceOf(RunStatus.Completed.class, s1);
        assertEquals(2L, count(table), "run 1 ingests a,b");
        assertEquals("2026-01-02", persistedWatermark(epId), "watermark = MAX(updated_at) of run 1");

        // Run 2: delta exactly 1 (only c, behind the stored watermark).
        RunStatus s2 = TenantContext.callAsSystem(() -> engine.runSync(connId, new RunTrigger.Manual(1L)));
        assertInstanceOf(RunStatus.Completed.class, s2);
        assertEquals(3L, count(table), "run 2 adds exactly c → 3 total");
        assertEquals("2026-01-03", persistedWatermark(epId), "watermark advances to 2026-01-03");
        // The run-2 first request must have carried the stored watermark.
        verify(getRequestedFor(urlPathEqualTo(path)).withQueryParam("updated_since", equalTo("2026-01-02")));

        // Run 3 (C): no new records behind the advanced watermark → count stays 3.
        wm.resetAll();
        stubFor(get(urlPathEqualTo(path)).withQueryParam("updated_since", equalTo("2026-01-03"))
            .willReturn(okJson("{\"data\":[]}")));
        RunStatus s3 = TenantContext.callAsSystem(() -> engine.runSync(connId, new RunTrigger.Manual(1L)));
        assertInstanceOf(RunStatus.Completed.class, s3);
        assertEquals(3L, count(table), "run 3 (no new data) leaves count at 3");
        assertEquals("2026-01-03", persistedWatermark(epId), "watermark unchanged when no items");
    }

    /** #1633: a Link header echoing the watermark param (Gitea, GitHub) — every page carries it once, not once more per page. */
    @Test
    void link_header_pages_carry_the_watermark_once() {
        String path = "/v1/lh";
        String table = "ext.c2_lh_" + Math.abs(System.nanoTime());
        String base = "http://localhost:" + wm.port();
        stubFor(get(urlPathEqualTo(path)).withQueryParam("since", absent())
            .willReturn(okJson("[{\"id\":\"a\",\"updated_at\":\"2026-01-02\"}]")));
        stubFor(get(urlPathEqualTo(path)).withQueryParam("since", equalTo("2026-01-02")).withQueryParam("page", absent())
            .willReturn(okJson("[{\"id\":\"b\",\"updated_at\":\"2026-01-03\"}]")
                .withHeader("Link", "<" + base + path + "?page=2&since=2026-01-02>; rel=\"next\"")));
        stubFor(get(urlPathEqualTo(path)).withQueryParam("page", equalTo("2"))
            .willReturn(okJson("[{\"id\":\"c\",\"updated_at\":\"2026-01-03\"}]")
                .withHeader("Link", "<" + base + path + "?page=3&since=2026-01-02>; rel=\"next\"")));
        stubFor(get(urlPathEqualTo(path)).withQueryParam("page", equalTo("3")).willReturn(okJson("[]")));

        UUID connId = seed("{\"kind\":\"rest-generic\",\"base_url\":\"" + base + "\",\"default_rate_limit\":\"100/s\"}", path,
            "{\"pagination\":{\"kind\":\"link-header\",\"response_path\":\"$\"},"
                + "\"incremental\":{\"mode\":\"watermark\",\"watermark_path\":\"$.updated_at\",\"param\":\"since\"},"
                + "\"target\":{\"kind\":\"hybrid\",\"table\":\"" + table + "\",\"unique_key\":\"$.id\",\"promote\":[]}}")[0];

        assertInstanceOf(RunStatus.Completed.class, TenantContext.callAsSystem(() -> engine.runSync(connId, new RunTrigger.Manual(1L))));
        assertInstanceOf(RunStatus.Completed.class, TenantContext.callAsSystem(() -> engine.runSync(connId, new RunTrigger.Manual(1L))));

        assertEquals(3L, count(table));
        List<String> paged = wm.getAllServeEvents().stream().map(e -> e.getRequest().getUrl())
            .filter(u -> u.contains("page=")).toList();
        assertEquals(2, paged.size(), () -> "pages 2 and 3, got " + paged);
        paged.forEach(u -> assertEquals(1, u.split("since=", -1).length - 1, () -> "since once in " + u));
    }
}
