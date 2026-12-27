package io.lumnik.hub.webhook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.connector.rest.OutboundFailure;
import io.lumnik.hub.webhook.WebhookDeliveryRepository.Target;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Sends the recorded deliveries (#2742): each target in its own lane, one delivery at a time in the order of the events,
 * and {@link #AT_ONCE} targets at once at most, first deliveries, retries, probes and what a person asks ({@link #sendAsked}) together. A target that does not
 * answer holds its own lane, never another's. After {@link WebhookDeliveryRepository#TIMEOUTS_BEFORE_REST} timeouts in a
 * row it rests: its deliveries wait, their attempts not counted. Then one is tried, the oldest: answered, its lane goes
 * on; timed out, the rest is twice as long, up to ten minutes.
 *
 * <p>The table is the queue: a lane claims its next row when it is free to send it, in a short transaction (a
 * {@code claimed_until} lease that outlives it), sends it with no transaction and no pooled connection held, and writes
 * the outcome in a second one. So a hub that stops loses nothing, another instance never sends the same row, and a target
 * with thousands of deliveries waiting takes no memory.
 */
@ApplicationScoped
public class WebhookDispatcher {

    private static final Logger LOG = Logger.getLogger(WebhookDispatcher.class);

    static final int AT_ONCE = 8;
    /** Of these, the most a person's tests and replays take: the queues of every tenant keep the others. */
    static final int ASKED_AT_ONCE = 4;

    /**
     * Claim lease. One delivery costs at most 25 s of HTTP (WebhookDeliveryService: 5 s connect + 10 s request + 10 s
     * reading the body, #2002), plus the resolver's own time for the address rule, so 60 s covers a worst-case delivery
     * about twice over. It is also the longest a delivery stays stranded, and its target with it, if this process dies
     * mid-flight. Not configurable: it is derived from the HTTP budget, which is itself fixed.
     */
    private static final int CLAIM_LEASE_SECONDS = 60;

    /** What a stop leaves a delivery in flight: most answer in far less, and Docker kills a container after ten. */
    private static final int STOP_SECONDS = 6;

    /** A row takes this GUC to be read across tenants; no bind placeholder is accepted in SET LOCAL. */
    private static final String SET_SYSTEM_TENANT = "SET LOCAL app.current_tenant = '0'";

    @Inject WebhookEndpointRepository endpoints;
    @Inject WebhookDeliveryService service;
    @Inject WebhookDeliveryRepository deliveries;
    @Inject ObjectMapper mapper;
    @Inject EntityManager em;

    private final Semaphore slots = new Semaphore(AT_ONCE, true);
    private final Semaphore asked = new Semaphore(ASKED_AT_ONCE, true);
    private final ExecutorService threads = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("webhook-lane-", 0).factory());
    /** The lanes running, by target: guarded by itself, with what each is asked to do once more. */
    private final Map<Target, Lane> lanes = new HashMap<>();

    /** What a running lane is asked again: nothing, a pass, a pass over the failed ones too. */
    private static final class Lane {
        boolean again;
        boolean retries;
    }

    /** The hub stops: no lane takes another delivery. */
    volatile boolean stopping;

    /**
     * What is in flight may end; cut, it stays claimed, no attempt counted, and is sent again when the claim ends. At the
     * shutdown event, while the database can still be written.
     */
    void stop(@Observes ShutdownEvent event) {
        stopping = true;
        threads.shutdown();
        try {
            if (!threads.awaitTermination(STOP_SECONDS, TimeUnit.SECONDS)) threads.shutdownNow();
        } catch (InterruptedException e) {
            threads.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** Every target with a delivery to send, and with {@code retries} one to send again. */
    void wakeAll(boolean retries) {
        wake(QuarkusTransaction.requiringNew().call(() -> {
            em.createNativeQuery(SET_SYSTEM_TENANT).executeUpdate();
            return deliveries.waiting();
        }), retries);
    }

    /**
     * The target was just reached another way, or is another one: whatever is held against it goes, and if it rested its
     * queue leaves at once, in order, those that timed out included. In a caller's transaction, the lane waits for it.
     */
    void reachable(Target target) {
        if (endpoints.answered(target.endpoint())) wake(List.of(target), true);
    }

    void wake(Collection<Target> targets, boolean retries) {
        synchronized (lanes) {
            if (stopping) return;
            for (Target target : targets) {
                Lane lane = lanes.get(target);
                if (lane == null) {
                    lanes.put(target, lane = new Lane());
                    threads.execute(() -> TenantContext.runAsSystem(() -> run(target)));
                }
                lane.again = true;
                lane.retries |= retries;
            }
        }
    }

    private void run(Target target) {
        Lane lane;
        synchronized (lanes) {
            lane = lanes.get(target);
        }
        try {
            while (!stopping) {
                synchronized (lanes) {
                    if (!lane.again) {   // asked and removed under one lock: a wake finds it, or starts another
                        lanes.remove(target);
                        lanes.notifyAll();
                        return;
                    }
                    lane.again = false;
                }
                try {
                    pass(target, lane);
                } catch (RuntimeException e) {
                    // the database, most likely: the rows are as they were, the next tick wakes the lane again
                    LOG.errorf(e, "webhook deliveries of integration %d stopped", target.endpoint());
                }
            }
        } catch (InterruptedException cut) {
            Thread.currentThread().interrupt();
        } finally {
            // whatever ended it, an Error included: a lane left here would never be started again
            synchronized (lanes) {
                if (lanes.remove(target, lane)) lanes.notifyAll();
            }
        }
    }

    /** Waits until no lane runs, for a test. */
    void awaitIdle() {
        synchronized (lanes) {
            try {
                while (!lanes.isEmpty()) lanes.wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * By id, each row once: one that fails again waits for the next retry sweep. A sweep asked for meanwhile starts at
     * the oldest again, at once: on a target that events keep busy, a pass may never end.
     */
    private void pass(Target target, Lane lane) throws InterruptedException {
        long afterId = 0;
        boolean retries = false;
        boolean aPersonFirst = false;
        while (!stopping) {
            synchronized (lanes) {
                if (lane.retries) {
                    lane.retries = false;
                    retries = true;
                    afterId = 0;
                }
            }
            if (aPersonFirst) Thread.sleep(LOOK_MS);   // holding no place
            aPersonFirst = false;
            slots.acquire();
            try {
                if (stopping) return;   // a slot the stop freed
                Claim claim = claimNext(target, afterId, retries);
                if (claim == null) return;
                if (claim == A_PERSON_FIRST) {
                    aPersonFirst = true;
                    continue;
                }
                afterId = claim.deliveryId();
                if (claim.endpoint() != null) deliver(claim);
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                retries |= claim.probe();   // it answers again: its queue in order, those that timed out included
            } finally {
                slots.release();
            }
        }
    }

    /** How long a person's test or replay waits for its turn: longer than a delivery in flight lasts. */
    Duration patience = Duration.ofSeconds(30);
    private static final int LOOK_MS = 100;

    /**
     * One POST a person asked, a test or a replay, under the limits of every other: alone at its target, one of the
     * {@link #AT_ONCE}. It goes before the target's queue, and at once to one that rests or is switched off. Never in a
     * transaction: it waits, then sends to the integration as it is by then. What the target answered is written as it is
     * let go, before its queue goes on: a timeout that follows is newer, and stays counted.
     *
     * @throws ServiceUnavailableException when its turn does not come in {@link #patience}, or the hub stops: nothing was sent
     * @throws NotFoundException           when the integration was deleted meanwhile: nothing was sent
     */
    WebhookDeliveryService.DeliveryResult sendAsked(Target target, Function<WebhookEndpoint, WebhookDeliveryService.DeliveryResult> post) {
        long deadline = System.nanoTime() + patience.toNanos();
        try {
            boolean answered = false;
            String kept = whenThere(deadline, () -> asTenantOf(target, () -> endpoints.keep(target.endpoint(), CLAIM_LEASE_SECONDS)));
            try {
                whenThere(deadline, () -> asTenantOf(target, () -> deliveries.inFlight(target.endpoint()) ? null : true));
                place(asked, deadline);
                try {
                    place(slots, deadline);
                    try {
                        if (stopping) throw notYet();   // a place the stop freed
                        String was = kept;   // the wait may have taken most of it
                        kept = asTenantOf(target, () -> endpoints.keepOn(target.endpoint(), CLAIM_LEASE_SECONDS, was));
                        if (kept == null) throw notYet();
                        WebhookEndpoint now = asTenantOf(target, () -> endpoints.findLiveForTenant(target.endpoint(), target.tenant()));
                        if (now == null) throw new NotFoundException("endpoint " + target.endpoint() + " not found");
                        WebhookDeliveryService.DeliveryResult r = post.apply(now);
                        answered = !r.timedOut() && r.httpStatus() != null;
                        return r;
                    } finally {
                        slots.release();
                    }
                } finally {
                    asked.release();
                }
            } finally {
                if (kept != null) letGo(target, kept, answered);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw notYet();
        }
    }

    /** Its failure hides neither what the POST gave nor why there was none: kept, the target is free when the time runs out. */
    private void letGo(Target target, String kept, boolean answered) {
        try {
            asTenantOf(target, () -> {
                if (endpoints.letGo(target.endpoint(), kept) && answered) reachable(target);
                return null;
            });
        } catch (RuntimeException e) {
            LOG.warnf(e, "integration %d: its deliveries wait up to %d s more", target.endpoint(), CLAIM_LEASE_SECONDS);
        }
    }

    private static void place(Semaphore places, long deadline) throws InterruptedException {
        if (!places.tryAcquire(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) throw notYet();
    }

    private <T> T whenThere(long deadline, Supplier<T> look) throws InterruptedException {
        while (true) {
            if (stopping) throw notYet();
            T there = look.get();
            if (there != null) return there;
            if (System.nanoTime() > deadline) throw notYet();
            Thread.sleep(LOOK_MS);
        }
    }

    private static ServiceUnavailableException notYet() {
        return new ServiceUnavailableException(ApiErrors.status(503,
            "nothing was sent: the hub is still sending other deliveries — try again in a moment").build());
    }

    /** What a delivery says of its target: it answered, whatever it said; it let the time run out; it was not reached. */
    private enum Heard { AN_ANSWER, SILENCE, NOTHING }

    /** A claimed delivery, detached from its claim transaction. A null endpoint = already given up on. */
    private record Claim(long deliveryId, Target target, WebhookEndpoint endpoint, String eventType, Long eventId, String payload,
                         boolean probe) {}

    private static final Claim A_PERSON_FIRST = new Claim(0, null, null, null, null, null, false);

    /**
     * Claims the target's next delivery and resolves its endpoint, in one short transaction. The give-up decision
     * (endpoint gone, unsubscribed, filtered out) performs no HTTP, so it is settled here.
     */
    private Claim claimNext(Target target, long afterId, boolean retries) {
        return asTenantOf(target, () -> {
            WebhookDeliveryRepository.Claimed claimed = deliveries.claimNext(target.endpoint(), afterId, retries, CLAIM_LEASE_SECONDS);
            if (claimed == null) return null;
            if (claimed == WebhookDeliveryRepository.Claimed.A_PERSON_FIRST) return A_PERSON_FIRST;
            WebhookDelivery d = claimed.delivery();
            WebhookEndpoint ep = endpoints.findLiveById(d.getEndpointId());
            if (ep == null || !WebhookConsumer.wants(ep, d.getEventType(), entityOf(d))) {
                d.setAttempts(WebhookDeliveryRepository.MOST_ATTEMPTS);
                noHttpResult(d, "endpoint gone, unsubscribed, or entity_filter no longer matches — retries stopped");
                d.setClaimedUntil(null);
                return new Claim(d.getId(), target, null, null, null, null, false);
            }
            return new Claim(d.getId(), target, ep, d.getEventType(), d.getEventId(), d.getPayload(), claimed.probe());
        });
    }

    /** Sends a claimed row with NO transaction open, then records the outcome in a short one. */
    private void deliver(Claim c) {
        WebhookDeliveryService.DeliveryResult r;
        try {
            r = service.deliver(c.endpoint(), c.eventType(), c.eventId(), c.payload());
        } catch (RuntimeException e) {
            // Count the failed attempt so a row that throws every time still caps at 3 instead of being sent for ever.
            // The kind, never the exception: a message or a stack can quote the target URL, which is often the webhook's
            // credential itself (#1162, #1166).
            LOG.errorf("webhook delivery %d threw — %s — counting the attempt", c.deliveryId(), OutboundFailure.describe(e));
            recordOutcome(c, Heard.NOTHING, d -> noHttpResult(d, "delivery threw: " + OutboundFailure.describe(e)));
            return;
        }
        boolean cut = Thread.interrupted();   // the hub stops: what is known is written, else it stays claimed until its lease ends
        if (cut && r.httpStatus() == null) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!r.ok()) {
            LOG.warnf("Webhook delivery failed: delivery %d event %s — %s (sent again up to %d times)",
                c.deliveryId(), c.eventId(), r.error(), WebhookDeliveryRepository.MOST_ATTEMPTS);
        }
        recordOutcome(c, r.timedOut() ? Heard.SILENCE : r.httpStatus() != null ? Heard.AN_ANSWER : Heard.NOTHING, d -> {
            d.setAttemptedAt(OffsetDateTime.now(ZoneOffset.UTC));
            d.setSucceeded(r.ok());
            d.setHttpStatus(r.httpStatus());
            d.setResponseBody(r.responseBody());
            d.setError(r.error());
            d.setDurationMs(r.durationMs());
        });
        if (cut) Thread.currentThread().interrupt();
    }

    /** Writes one delivery's outcome, the attempt counted and the claim released, and what it says of the target. */
    private void recordOutcome(Claim c, Heard heard, Consumer<WebhookDelivery> outcome) {
        Integer rest = asTenantOf(c.target(), () -> {
            // the target before its delivery, the order a claim takes them in
            Integer seconds = switch (heard) {
                case AN_ANSWER -> {
                    endpoints.answered(c.target().endpoint());
                    yield null;
                }
                case SILENCE -> endpoints.timedOut(c.target().endpoint());
                case NOTHING -> endpoints.notReached(c.target().endpoint());
            };
            WebhookDelivery d = deliveries.findById(c.deliveryId());
            if (d == null) return seconds; // purged under us — nothing left to record
            d.setAttempts(d.getAttempts() + 1);
            outcome.accept(d);
            d.setClaimedUntil(null);
            return seconds;
        });
        if (rest != null) LOG.warnf("integration %d of tenant %d does not answer: its deliveries rest %d s",
            c.target().endpoint(), c.target().tenant(), rest);
    }

    private <T> T asTenantOf(Target target, Supplier<T> work) {
        return QuarkusTransaction.requiringNew().call(() -> {
            em.createNativeQuery("SET LOCAL app.current_tenant = '" + target.tenant() + "'").executeUpdate();
            return TenantContext.callAs(target.tenant(), work::get);
        });
    }

    /** An attempt that performed no HTTP exchange: the prior one's HTTP fields would mislead whoever lists it. */
    private static void noHttpResult(WebhookDelivery d, String error) {
        d.setAttemptedAt(OffsetDateTime.now(ZoneOffset.UTC));
        d.setSucceeded(false);
        d.setHttpStatus(null);
        d.setResponseBody(null);
        d.setDurationMs(null);
        d.setError(error);
    }

    /** Reads the entity from a stored delivery payload (data events carry {entity, ...}); null when absent. */
    private String entityOf(WebhookDelivery d) {
        if (d.getPayload() == null) return null;
        try {
            JsonNode e = mapper.readTree(d.getPayload()).get("entity");
            return (e == null || e.isNull()) ? null : e.asText();
        } catch (JsonProcessingException notJson) {
            return null;   // a jsonb column holds JSON: never
        }
    }
}
