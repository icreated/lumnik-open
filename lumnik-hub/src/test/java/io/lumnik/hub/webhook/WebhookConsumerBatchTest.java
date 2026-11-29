package io.lumnik.hub.webhook;

import io.lumnik.hub.event.EventOutboxRow;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The webhook consumer reads a tenant's live endpoints once per outbox batch, not once per event,
 * and never carries them into the next batch — so an endpoint change is seen one batch later at most.
 */
class WebhookConsumerBatchTest {

    private final List<Long> endpointReads = new ArrayList<>();
    private final WebhookConsumer consumer = new WebhookConsumer();

    WebhookConsumerBatchTest() {
        consumer.endpointRepo = new WebhookEndpointRepository() {
            @Override public List<WebhookEndpoint> findEnabled(Long tenantId) {
                endpointReads.add(tenantId);
                return List.of();
            }
        };
    }

    @Test
    void a_batch_reads_each_tenants_endpoints_once_and_the_next_batch_reads_them_again() {
        Consumer<EventOutboxRow> batch = consumer.batchProcessor();
        for (long tenant : new long[] {1, 2, 1, 1, 2}) batch.accept(EventOutboxRow.of(tenant, "order.created", Map.of()));
        assertThat(endpointReads).containsExactly(1L, 2L);

        consumer.batchProcessor().accept(EventOutboxRow.of(1L, "order.created", Map.of()));
        assertThat(endpointReads).containsExactly(1L, 2L, 1L);
    }

    /**
     * #1837: an event whose payload cannot be had is a failure of the consumer, kept as a dead letter — not a quiet
     * skip. Since #2213 the body is the text PostgreSQL keeps: a read that fails is that failure.
     */
    @Test
    void a_payload_that_cannot_be_read_fails_the_event_instead_of_skipping_it() {
        WebhookEndpoint live = new WebhookEndpoint();
        live.setEventTypes(List.of("order.*"));
        consumer.endpointRepo = new WebhookEndpointRepository() {
            @Override public List<WebhookEndpoint> findEnabled(Long tenantId) { return List.of(live); }
        };
        consumer.em = mock(EntityManager.class);
        when(consumer.em.createNativeQuery(anyString())).thenThrow(new PersistenceException("no"));

        assertThatThrownBy(() -> consumer.batchProcessor().accept(EventOutboxRow.of(1L, "order.created", Map.of())))
            .isInstanceOf(PersistenceException.class);
    }
}
