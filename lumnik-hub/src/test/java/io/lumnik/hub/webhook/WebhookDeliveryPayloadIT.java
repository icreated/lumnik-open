package io.lumnik.hub.webhook;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.EventItSupport;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A delivery's payload is JSON text the hub already holds (the event's {@code payload::text}, PostgreSQL's own form),
 * mapped as a JSON column of a {@code String}: Hibernate hands it to PostgreSQL as it is, never as a JSON string, and
 * reads it back as it is (#2592, with {@code JsonColumnsIT}). Red after a Hibernate upgrade means every delivery would
 * store another body. {@code MetricDecisionDeliveryIT} pins the body a delivery, a retry and a replay send; this pins
 * what is stored, which a write quoting the text and a read unquoting it would change while those still match.
 */
@QuarkusTest
class WebhookDeliveryPayloadIT {

    private static final String PREFIX = "delivery-payload-it-";

    @Inject EntityManager em;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @AfterEach
    void purge() {
        EventItSupport.purgeWebhookEndpoints(adminDs, PREFIX + "%");
    }

    @Test
    void aDeliverysPayloadIsTheJsonItWasGiven() {
        // Disabled, subscribed to nothing, already succeeded: no sweep or consumer touches it.
        long endpoint = Jdbc.queryOne(adminDs, "webhook endpoint", """
                INSERT INTO core.webhook_endpoint (tenant_id, name, target_url, platform, auth_mode, event_types, enabled)
                VALUES (1, ?, 'http://localhost:1/none', 'generic', 'NONE', '{delivery.payload.none}', FALSE)
                RETURNING id""", ps -> ps.setString(1, PREFIX + System.nanoTime()), rs -> rs.getLong(1))
            .orElseThrow();
        WebhookDelivery delivery = new WebhookDelivery();
        delivery.setTenantId(1L);
        delivery.setEndpointId(endpoint);
        delivery.setEventType("delivery.payload.probe");
        String payload = "{\"a\": [1, 2.50], \"b\": 1, \"c\": {\"z\": null}}";
        delivery.setPayload(payload);
        delivery.setAttempts(3);
        delivery.setSucceeded(true);
        long id = EventItSupport.runInTxAsSystem(utx, () -> {
            em.persist(delivery);
            return delivery.getId();
        });

        assertThat(Jdbc.queryOne(adminDs, "stored", "SELECT payload::text FROM core.webhook_delivery WHERE id = ?",
            ps -> ps.setLong(1, id), rs -> rs.getString(1)).orElseThrow()).isEqualTo(payload);
        assertThat(EventItSupport.runInTxAsSystem(utx, () -> em.find(WebhookDelivery.class, id)).getPayload())
            .isEqualTo(payload);
    }
}
