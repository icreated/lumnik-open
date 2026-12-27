package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.testsupport.EventItSupport;
import io.lumnik.hub.testsupport.TestServers;
import io.lumnik.hub.webhook.WebhookConsumer;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.lumnik.hub.process.MetricWatchFixture.PROCESS;
import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * #2213, spec §11 and §13: a decision opened by a metric reaches a webhook subscription as any decision does — the
 * payload the outbox holds, its evidence included — and only its own tenant's subscription.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricDecisionDeliveryIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ENDPOINT = "mdd2213-";
    private static WireMockServer wm;

    @Inject MetricWatchFixture f;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject OutboxSweeper sweeper;
    @Inject WebhookConsumer consumer;

    @BeforeAll
    static void startWm() {
        wm = new WireMockServer(TestServers.onLoopback());
        wm.start();
    }

    @AfterAll
    static void stopWm() {
        wm.stop();
    }

    @BeforeEach
    void anEntityAMetricAndTwoSubscriptions() throws Exception {
        f.setUp();
        clean();
        wm.resetAll();
        wm.stubFor(post("/t1").willReturn(aResponse().withStatus(200)));
        wm.stubFor(post("/t2").willReturn(aResponse().withStatus(200)));
        subscribe(1, "/t1");
        subscribe(2, "/t2");
    }

    @AfterEach
    void cleanUp() {
        clean();
        f.clean();
    }

    /** In one transaction: the scheduled webhook tick runs in this profile, and may deliver between two deletes. */
    private void clean() {
        EventItSupport.purgeWebhookEndpoints(adminDs, ENDPOINT + "%");
    }

    private void subscribe(long tenant, String path) {
        f.sql("INSERT INTO core.webhook_endpoint (tenant_id, name, target_url, platform, auth_mode, event_types, enabled) "
            + "VALUES (" + tenant + ", '" + ENDPOINT + tenant + "', '" + wm.baseUrl() + path + "', 'generic', 'NONE', "
            + "ARRAY['decision.low-stock'], TRUE)");
    }

    private List<LoggedRequest> received(String path) {
        return wm.findAll(postRequestedFor(urlEqualTo(path)));
    }

    /**
     * Spec §11: the decision reaches a webhook unchanged — its numbers as the outbox keeps them, digit for digit, on the
     * first delivery, a retry and a replay alike. A value past a double's precision is the one a double would round.
     */
    @Test
    void the_body_is_the_payload_as_stored_on_every_delivery() {
        String exact = "12345678901234567.89";   // a double reads 1.2345678901234568E16
        f.publish(1, "A=1");
        f.apply(1, PROCESS, "stock > 5", null);
        f.publish(1, "A=" + exact);
        f.evaluate(1, PROCESS);
        assertThat(f.decisions(1, PROCESS)).singleElement()
            .satisfies(d -> assertThat(d.payload().toString()).contains(exact));

        wm.stubFor(post("/t1").willReturn(aResponse().withStatus(500)));   // the first attempt fails
        await().atMost(30, SECONDS).until(() -> {
            TenantContext.runAsSystem(() -> sweeper.drain("webhook", 500, consumer::batchProcessor));
            consumer.awaitDeliveries();
            return !received("/t1").isEmpty();
        });
        wm.stubFor(post("/t1").willReturn(aResponse().withStatus(200)));
        // the retry sweep runs on its own in this profile, every 30 s
        await().atMost(75, SECONDS).until(() -> received("/t1").size() >= 2);
        long delivery = f.scalar("SELECT max(id) FROM core.webhook_delivery WHERE endpoint_id = (SELECT id FROM "
            + "core.webhook_endpoint WHERE name = '" + ENDPOINT + "1')");
        given().headers(TestIdentity.tenantAndUser(1)).when()
            .post("/api/platform/deliveries/" + delivery + "/replay").then().statusCode(200);

        List<LoggedRequest> bodies = received("/t1");
        assertThat(bodies).as("first delivery, retry, replay").hasSize(3)
            .allSatisfy(r -> assertThat(r.getBodyAsString()).contains("\"value\": " + exact));
    }

    @Test
    void a_webhook_receives_the_evidence_of_its_tenant_only() throws Exception {
        f.publish(1, "A=18");
        f.publish(2, "A=18");
        f.apply(1, PROCESS, "stock < 15", null);
        f.apply(2, PROCESS, "stock < 15", null);
        f.publish(1, "A=8");
        f.publish(2, "A=18");   // tenant 2's group stays outside: nothing of its own to deliver
        f.evaluate(1, PROCESS);
        f.evaluate(2, PROCESS);
        MetricWatchFixture.Decision d = f.decisions(1, PROCESS).getFirst();

        await().atMost(30, SECONDS).until(() -> {
            TenantContext.runAsSystem(() -> sweeper.drain("webhook", 500, consumer::batchProcessor));
            consumer.awaitDeliveries();
            return !received("/t1").isEmpty();
        });
        assertThat(received("/t1")).singleElement()
            .satisfies(r -> assertThat(JSON.readTree(r.getBodyAsString())).isEqualTo(d.payload()));
        assertThat(d.payload().path("evidence").path("metric").path("name").asText()).isEqualTo(MetricWatchFixture.METRIC);
        assertThat(received("/t2")).as("tenant 2 never receives tenant 1's decision").isEmpty();
    }
}
