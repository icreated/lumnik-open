package io.lumnik.hub.webhook;

import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.DeadLetterReplayer;
import io.lumnik.hub.event.EntityFilters;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.consumer.BatchProcessor;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.webhook.WebhookDeliveryRepository.Target;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Outbox consumer "webhook": delivers each event to the tenant's subscribed
 * endpoints. Per-delivery outcome (succeeded/attempts) lives in webhook_delivery;
 * {@link WebhookDispatcher} sends them, first and again.
 */
@ApplicationScoped
public class WebhookConsumer implements DeadLetterReplayer {

    static final String CONSUMER_NAME = "webhook";

    @Inject OutboxSweeper sweeper;
    @Inject WebhookEndpointRepository endpointRepo;
    @Inject WebhookDispatcher dispatcher;
    @Inject WebhookDeliveryRepository deliveryRepo;
    @Inject EntityManager em;

    @Scheduled(every = "5s", concurrentExecution = SKIP)
    void tick() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER_NAME, 100, this::batchProcessor));
        // whatever waits: a rest that ended, rows a hub that stopped left
        TenantContext.runAsSystem(() -> dispatcher.wakeAll(false));
    }

    @Scheduled(every = "30s", concurrentExecution = SKIP)
    void retryTick() {
        TenantContext.runAsSystem(() -> dispatcher.wakeAll(true));
    }

    /**
     * {@link #retryTick} to its end, for a test. The failed webhook_delivery row is the retry unit, not the event, so
     * endpoints that already succeeded are never sent it again; three attempts at most.
     */
    void retryBatch() {
        dispatcher.wakeAll(true);
        dispatcher.awaitIdle();
    }

    /** Waits until everything recorded was sent, for a test. */
    public void awaitDeliveries() {
        dispatcher.awaitIdle();
    }

    /**
     * Whether a live endpoint subscribes to this event — one rule for the first delivery and the
     * retry alike. entity_filter narrows only events that carry an entity; entity-less events
     * reach every endpoint subscribed to their type.
     */
    static boolean wants(WebhookEndpoint ep, String eventType, String entity) {
        return ep.matches(eventType) && EntityFilters.passes(ep.getEntityFilter(), entity);
    }

    /**
     * The processor of one outbox batch. A tenant's live endpoints are read at its first event in
     * the batch and reused for the rest of it, never for the next one: an endpoint created, changed
     * or deleted is seen from the next batch on, so at most the rest of the current batch is late.
     *
     * <p>The batch only RECORDS (#944): one pending {@code webhook_delivery} row per (event, endpoint). Each event
     * commits its rows in its own transaction (#943) and the batch commits the cursor after them, so a failure of the
     * batch's own commit can leave rows without the cursor: the replay records them again, and both are sent.
     * {@link BatchProcessor#afterCommit} then wakes the targets' lanes ({@link WebhookDispatcher}) and waits for none:
     * the next batch is recorded whatever a receiver does (#2742). A crash between the two loses nothing: the next tick
     * finds the rows.
     */
    public BatchProcessor batchProcessor() {
        return new BatchProcessor() {
            private final Map<Long, List<WebhookEndpoint>> liveByTenant = new HashMap<>();
            private final Set<Target> recorded = new LinkedHashSet<>();

            @Override public void accept(EventOutboxRow row) { record(row, liveByTenant, recorded); }

            @Override public void afterCommit() { dispatcher.wake(recorded, false); }
        };
    }

    @Override
    public String consumer() {
        return CONSUMER_NAME;
    }

    /**
     * Records the event's deliveries again (#1837). The event failed before its deliveries existed, so none is served
     * twice; they are sent by the next tick. A replay that
     * recorded none (no live endpoint wants the event any more) redid nothing, and
     * says so: the letter stays open.
     */
    @Override
    public void replay(EventOutboxRow event, String targetKey) {
        if (record(event, new HashMap<>(), new HashSet<>()) == 0)
            throw new IllegalStateException("no live endpoint takes event " + event.getId());
    }

    /** @return how many deliveries were recorded */
    private int record(EventOutboxRow row, Map<Long, List<WebhookEndpoint>> liveByTenant, Set<Target> recorded) {
        List<WebhookEndpoint> targets =
            liveByTenant.computeIfAbsent(row.getTenantId(), endpointRepo::findEnabled).stream()
                .filter(ep -> wants(ep, row.getEventType(), row.getEntity()))
                .toList();
        if (targets.isEmpty()) return 0;

        // the event's text as PostgreSQL keeps it, never its Map re-written: a number through a double loses digits (#2213)
        String body = (String) em.createNativeQuery("SELECT payload::text FROM core.event_outbox WHERE id = :id")
            .setParameter("id", row.getId()).getSingleResult();

        for (WebhookEndpoint ep : targets) {
            WebhookDelivery d = new WebhookDelivery();
            d.setTenantId(row.getTenantId());
            d.setEndpointId(ep.getId());
            d.setEventId(row.getId());
            d.setEventType(row.getEventType());
            d.setPayload(body);
            d.setAttempts(0);          // pending: never attempted
            deliveryRepo.persist(d);
            recorded.add(new Target(row.getTenantId(), ep.getId()));
        }
        return targets.size();
    }
}
