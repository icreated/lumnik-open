package io.lumnik.hub.webhook;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import io.lumnik.hub.testsupport.TenantPause;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** #2869: a paused tenant's webhooks wait, whatever the pause lasts, and leave once, in order, when it comes back. */
@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
@Timeout(20)
class WebhookPausedTenantIT {

    private static final long PAUSED = 2_869_001L;
    private static final long OTHER = 2_869_002L;
    private static final String CONSUMER = "paused2869";

    @InjectMock WebhookDeliveryService service;
    @Inject OutboxSweeper sweeper;
    @Inject WebhookConsumer consumer;
    @Inject WebhookDispatcher dispatcher;
    @Inject WebhookDeliveryRetentionPurger purger;
    @Inject EntityManager em;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<String> sent = new CopyOnWriteArrayList<>();
    private volatile Runnable whileSending = () -> { };

    @BeforeEach
    void receivers() {
        clean();
        for (long tenant : new long[] {PAUSED, OTHER}) {
            execSql(adminDs, "INSERT INTO core.webhook_endpoint (tenant_id, name, target_url, platform, auth_mode, event_types, enabled) "
                + "VALUES (" + tenant + ", 'pause-" + tenant + "', 'http://localhost:1/x', 'generic', 'NONE', '{pause.*}', TRUE)");
        }
        when(service.deliver(any(), any(), any(), any())).thenAnswer(call -> {
            sent.add(((WebhookEndpoint) call.getArgument(0)).getTenantId() == PAUSED ? call.getArgument(1) : "other");
            whileSending.run();
            return WebhookDeliveryService.DeliveryResult.success(200, "ok", 1);
        });
    }

    @AfterEach
    void clean() {
        whileSending = () -> { };
        consumer.awaitDeliveries();
        execSql(adminDs, "DELETE FROM core.webhook_delivery WHERE event_type LIKE 'pause.%' OR (succeeded = FALSE AND attempts < 3)");
        execSql(adminDs, "DELETE FROM core.webhook_endpoint WHERE name LIKE 'pause-%'");
        execSql(adminDs, "DELETE FROM core.event_outbox");
        execSql(adminDs, "DELETE FROM core.event_consumer WHERE consumer_name = '" + CONSUMER + "'");
        TenantPause.forget(adminDs, PAUSED);
        sent.clear();
    }

    @Transactional
    void event(long tenant, String type) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.persist(EventOutboxRow.of(tenant, type, Map.of("n", 1)));
    }

    private void drain() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER, 100, consumer::batchProcessor));
        consumer.awaitDeliveries();
        consumer.retryBatch();
    }

    @Test
    void what_waits_leaves_once_and_in_order_when_the_tenant_comes_back() {
        TenantPause.pause(adminDs, PAUSED);
        event(PAUSED, "pause.1");
        event(PAUSED, "pause.2");
        event(OTHER, "pause.1");
        drain();
        assertThat(sent).as("the other tenant sees no difference").containsExactly("other");

        TenantPause.resume(adminDs, PAUSED);
        consumer.retryBatch();
        consumer.retryBatch();

        assertThat(sent).containsExactly("other", "pause.1", "pause.2");
    }

    @Test
    void a_lane_at_work_ends_with_the_delivery_it_is_sending() {
        event(PAUSED, "pause.1");
        event(PAUSED, "pause.2");
        whileSending = () -> TenantPause.pause(adminDs, PAUSED);

        drain();

        assertThat(sent).containsExactly("pause.1");
        whileSending = () -> { };
        TenantPause.resume(adminDs, PAUSED);
        consumer.retryBatch();
        assertThat(sent).containsExactly("pause.1", "pause.2");
    }

    /** A pause longer than the retention: neither the nightly purge nor the age rule drops what waited. */
    @Test
    void a_long_pause_loses_nothing() {
        TenantPause.pause(adminDs, PAUSED);
        event(PAUSED, "pause.1");
        drain();
        writtenLongAgo();

        purger.purgeWithRetention(90);
        assertThat(waiting()).as("the purge of a night in the pause").isEqualTo(1);
        TenantPause.resume(adminDs, PAUSED);
        purger.purgeWithRetention(90);
        consumer.retryBatch();

        assertThat(sent).containsExactly("pause.1");
        writtenLongAgo();
        execSql(adminDs, "UPDATE identity.tenant SET resumed_at = now() - INTERVAL '91 days' WHERE id = " + PAUSED);
        purger.purgeWithRetention(90);
        assertThat(waiting()).as("then it ages as any").isZero();
    }

    private void writtenLongAgo() {
        execSql(adminDs, "UPDATE core.webhook_delivery SET attempted_at = now() - INTERVAL '200 days' WHERE event_type = 'pause.1'");
    }

    private long waiting() {
        return Jdbc.queryOne(adminDs, "waiting", "SELECT count(*) FROM core.webhook_delivery WHERE event_type = 'pause.1'", ps -> { },
            rs -> rs.getLong(1)).orElseThrow();
    }
}
