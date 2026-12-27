package io.lumnik.hub.webhook;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.function.Supplier;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * What a target said to a person's test or replay is older than what its queue meets next (#2742): the timeouts that come
 * once the target is let go stay counted, however late the door that asked goes on.
 */
@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
@Timeout(60)
class WebhookAskedThenTimeoutIT {

    @InjectMock WebhookDeliveryService service;
    @InjectSpy WebhookDispatcher dispatcher;
    @Inject WebhookConsumer consumer;
    @Inject WebhookEndpointRepository endpoints;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private long id;

    @BeforeEach
    void aTargetOneTimeoutFromItsRest() {
        clean();
        id = Long.parseLong(one("INSERT INTO core.webhook_endpoint (tenant_id, name, target_url, platform, auth_mode, event_types, enabled, timeouts_in_a_row) "
            + "VALUES (2, 'asked-target', 'http://localhost:1/asked', 'generic', 'NONE', '{asked.*}', TRUE, 2) RETURNING id::text"));
    }

    @AfterEach
    void clean() {
        consumer.awaitDeliveries();
        execSql(adminDs, "DELETE FROM core.webhook_delivery WHERE endpoint_id IN (SELECT id FROM core.webhook_endpoint WHERE name = 'asked-target')");
        execSql(adminDs, "DELETE FROM core.webhook_endpoint WHERE name = 'asked-target'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "replay"})
    void theTimeoutsThatFollowAnAnswerStayCounted(String door) {
        long old = Long.parseLong(delivery("asked.old", 1, true));
        when(service.deliver(any(), any(), any(), any())).thenAnswer(call -> "asked.queued".equals(call.getArgument(1))
            ? WebhookDeliveryService.DeliveryResult.timeout("no answer in time", 10_000)
            : WebhookDeliveryService.DeliveryResult.success(200, "ok", 1));
        doAnswer(call -> {
            Object answered = call.callRealMethod();
            for (int i = 0; i < 3; i++) delivery("asked.queued", 0, false);   // the target is let go, the door has not gone on yet
            TenantContext.runAsSystem(consumer::retryBatch);
            return answered;
        }).when(dispatcher).sendAsked(any(), any());

        given().headers(TestIdentity.tenantAndUser(2, 2)).contentType("application/json").body("{\"eventType\":\"org.created\"}")
            .post("/api/tenants/2/integrations/" + id + (door.equals("test") ? "/test" : "/deliveries/" + old + "/replay"))
            .then().statusCode(200);

        assertThat(one("SELECT timeouts_in_a_row || ' timeouts, rests ' || rest_seconds || ' s, resting ' || (resting_until > now()) "
            + "FROM core.webhook_endpoint WHERE id = " + id))
            .as("the answer cleared the two before it, never the three after").isEqualTo("3 timeouts, rests 60 s, resting true");
    }

    /** Past its time, the queue may have gone on: what was learnt under it is older than what the queue met, though nobody took it since. */
    @Test
    void aTargetKeptPastItsTimeIsNoLongerKept() {
        assertThat(keptThenLetGo(60)).isTrue();
        assertThat(keptThenLetGo(0)).isFalse();
    }

    private boolean keptThenLetGo(int seconds) {
        String kept = asTenant(() -> endpoints.keep(id, seconds));
        return asTenant(() -> endpoints.letGo(id, kept));
    }

    private static <T> T asTenant(Supplier<T> work) {
        return QuarkusTransaction.requiringNew().call(() -> TenantContext.callAs(2L, work::get));
    }

    private String delivery(String type, int attempts, boolean succeeded) {
        return one("INSERT INTO core.webhook_delivery (tenant_id, endpoint_id, event_type, payload, attempts, succeeded) "
            + "VALUES (2, " + id + ", '" + type + "', '{}', " + attempts + ", " + succeeded + ") RETURNING id::text");
    }

    private String one(String sql) {
        return Jdbc.query(adminDs, "WebhookAskedThenTimeoutIT", sql, ps -> {}, rs -> rs.getString(1)).getFirst();
    }
}
