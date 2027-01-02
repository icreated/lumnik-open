package io.lumnik.hub.webhook;

import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.text.Text;
import io.lumnik.identity.KnownKeysOnly;
import io.lumnik.identity.Require;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.connector.rest.Urls;
import io.lumnik.common.security.TenantWide;
import io.lumnik.hub.event.EventPatterns;
import io.lumnik.hub.event.EventRegistry;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.hub.tenant.TenantContextFilter;
import io.lumnik.hub.webhook.WebhookDeliveryRepository.Queue;
import io.lumnik.hub.webhook.WebhookDeliveryRepository.Target;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.resteasy.reactive.jackson.CustomDeserialization;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@TenantWide
@CallerBound
@Path("/api/tenants/{tid}/integrations")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_admin")
public class IntegrationResource {

    private static final Logger LOG = Logger.getLogger(IntegrationResource.class);

    @Inject WebhookEndpointRepository repo;
    @Inject SecretCipher cipher;
    @Inject WebhookDeliveryRepository deliveryRepo;
    @Inject WebhookDeliveryService deliveryService;
    @Inject WebhookReplayService replayService;
    @Inject WebhookDispatcher dispatcher;
    @Inject EventRegistry events;
    @Inject ObjectMapper mapper;

    // ── CRUD ────────────────────────────────────────────────────────────────

    @GET
    @Transactional
    public List<IntegrationDto> list(@PathParam("tid") Long tid) {
        requireTenant(tid);
        List<WebhookEndpoint> live = repo.listLiveForTenant(tid);
        Map<Long, Queue> queues = deliveryRepo.queues(live.stream().map(WebhookEndpoint::getId).toList());
        return live.stream().map(e -> IntegrationDto.from(e, queues.getOrDefault(e.getId(), Queue.EMPTY))).toList();
    }

    @GET @Path("/{id}")
    @Transactional
    public IntegrationDto one(@PathParam("tid") Long tid, @PathParam("id") Long id) {
        requireTenant(tid);
        return withQueue(Require.owned(repo, id, tid, "Integration"), List.of());
    }

    @POST
    @Transactional
    @CustomDeserialization(KnownKeysOnly.class)
    public Response create(@PathParam("tid") Long tid, IntegrationCreate in) {
        requireTenant(tid);
        ApiErrors.requireBody(in);
        if (Text.blank(in.name())) throw new BadRequestException(ApiErrors.badRequest("name is required"));
        requireLengths(in.name(), in.targetUrl(), in.platform());
        requireNameFree(tid, in.name(), null);
        requireHttpTarget(in.targetUrl());
        WebhookEndpoint e = new WebhookEndpoint();
        e.setTenantId(tid);
        e.setName(in.name());
        e.setTargetUrl(in.targetUrl());
        e.setPlatform(in.platform() == null ? "generic" : in.platform());
        e.setAuthMode(in.authMode() == null ? AuthMode.HMAC : in.authMode());
        if (Text.present(in.secret()))
            e.setSecretEncrypted(cipher.encrypt(in.secret()));
        requireSecretForSigning(e);
        requireAcceptedPatterns(in.eventTypes());
        e.setEventTypes(in.eventTypes());
        e.setEnabled(in.enabled() == null || in.enabled());
        repo.persist(e);
        return Response.status(201).entity(IntegrationDto.from(e, Queue.EMPTY, warnings(in.eventTypes()))).build();
    }

    @PUT @Path("/{id}")
    @Transactional
    @CustomDeserialization(KnownKeysOnly.class)
    public IntegrationDto update(@PathParam("tid") Long tid, @PathParam("id") Long id,
                                 IntegrationUpdate in) {
        requireTenant(tid);
        WebhookEndpoint e = Require.owned(repo, id, tid, "Integration");
        ApiErrors.requireBody(in);
        if (in.name() != null && in.name().isBlank()) throw new BadRequestException(ApiErrors.badRequest("name is empty"));
        requireLengths(in.name(), in.targetUrl(), in.platform());
        requireNameFree(tid, in.name(), e.getId());
        if (in.name()       != null) e.setName(in.name());
        if (in.targetUrl()  != null) {
            requireHttpTarget(in.targetUrl());
            e.setTargetUrl(in.targetUrl());
        }
        if (in.platform()   != null) e.setPlatform(in.platform());
        if (in.authMode()   != null) e.setAuthMode(in.authMode());
        if (in.eventTypes() != null) {
            requireAcceptedPatterns(in.eventTypes());
            e.setEventTypes(in.eventTypes());
        }
        if (in.enabled()    != null) e.setEnabled(in.enabled());
        if (Text.present(in.secret()))
            e.setSecretEncrypted(cipher.encrypt(in.secret()));
        requireSecretForSigning(e);
        if (in.targetUrl() != null || Boolean.TRUE.equals(in.enabled())) {   // another target, or one put back: tried at once (#2742)
            dispatcher.reachable(new Target(tid, id));
            e.setRestingUntil(null);
        }
        return withQueue(e, warnings(in.eventTypes()));
    }

    @DELETE @Path("/{id}")
    @Transactional
    public Response delete(@PathParam("tid") Long tid, @PathParam("id") Long id) {
        requireTenant(tid);
        WebhookEndpoint e = Require.owned(repo, id, tid, "Integration");
        e.softDelete();
        return Response.noContent().build();
    }

    /**
     * One live integration per name, said by the door instead of by the database.
     *
     * <p>Both write doors reached uq_webhook_endpoint_name with no check at all: creating a second
     * integration under a name already taken, or renaming one onto another's name, came back as an
     * anonymous 500. The constraint is the guard of last resort — under READ COMMITTED it is what
     * keeps two concurrent creates from coexisting — but it cannot name the integration that
     * already holds the name, and 500 tells the caller nothing about what to do next.
     *
     * <p>Throws rather than returns: {@code update} answers with a domain type, so a returned
     * Response has nowhere to go there. Same channel {@link io.lumnik.hub.api.NotFoundExceptionMapper}
     * describes for 404. A null name changes nothing (PATCH semantics), and {@code selfId} lets a
     * row keep its own name on update.
     *
     * <p>The body carries the HOLDER's id, not only the name: the name is what the caller just
     * submitted, so echoing it alone says no more than "taken". The id is the handle every other
     * door here takes — {@code DELETE /{id}}, {@code PUT /{id}} — so the refusal ends the caller's
     * question instead of sending them to {@code list} to ask it again.
     */
    private void requireNameFree(Long tid, String name, Long selfId) {
        if (name == null) return;
        WebhookEndpoint holder = repo.findLiveByName(tid, name);
        if (holder == null || holder.getId().equals(selfId)) return;
        throw new ClientErrorException(ApiErrors.conflict(
            "an integration named " + name + " already exists (id " + holder.getId() + ")"));
    }

    /** What each column of the integration holds. */
    private static void requireLengths(String name, String targetUrl, String platform) {
        ApiErrors.requireLength("name", name, 120);
        ApiErrors.requireLength("targetUrl", targetUrl, 500);
        ApiErrors.requireLength("platform", platform, 32);
    }

    /**
     * An absolute http(s) URL, said here rather than at the first delivery (#2002). Where it may point is judged at
     * each delivery, on the address its host resolves to then. The refusal names the reason, never the URL.
     */
    private static void requireHttpTarget(String targetUrl) {
        Urls.whyNotHttp(targetUrl).ifPresent(why -> {
            throw new BadRequestException(ApiErrors.badRequest("targetUrl " + why));
        });
    }

    /** One warning per written type that nothing publishes (#2896); none when the write names no type. */
    private List<String> warnings(List<String> patterns) {
        if (patterns == null) return List.of();
        return patterns.stream().distinct().flatMap(p -> events.nothingPublishes(p).stream()).toList();
    }

    /** A pattern that could never match is refused here, not stored; EventPatterns owns the contract. */
    private static void requireAcceptedPatterns(List<String> patterns) {
        if (patterns == null || patterns.isEmpty())
            throw new BadRequestException(ApiErrors.badRequest("eventTypes needs at least one event type, or a prefix ending in .* (decision.*)"));
        for (String p : patterns) {
            String why = EventPatterns.refusal(p);
            if (why != null) throw new BadRequestException(ApiErrors.badRequest(why));
        }
    }

    /**
     * HMAC signs every delivery with the secret, BEARER sends it as the token; without one each
     * delivery fails (WebhookDeliveryService) while the registration itself had answered 201
     * (#1239). Thrown before the persist on create and inside the transaction on update, so
     * nothing is stored.
     */
    private static void requireSecretForSigning(WebhookEndpoint e) {
        if (e.getAuthMode() == AuthMode.NONE || e.getSecretEncrypted() != null) return;
        throw new BadRequestException(ApiErrors.badRequest(
            e.getAuthMode() + " mode needs a secret (lm integration add: --secret-stdin)"));
    }

    // ── Test / Deliveries / Replay ──────────────────────────────────────────

    public record TestRequest(String eventType) {}

    /** The receiver's status, never its body (#2002): see {@code DeliveryResult.httpFailure}. */
    public record TestResponse(boolean ok, Integer httpStatus, String error, int durationMs) {
        static TestResponse of(WebhookDeliveryService.DeliveryResult r) {
            return new TestResponse(r.ok(), r.httpStatus(), r.error(), r.durationMs());
        }
    }

    @POST @Path("/{id}/test")
    public TestResponse test(@PathParam("tid") Long tid, @PathParam("id") Long id,
                             TestRequest body) {
        requireTenant(tid);
        // /test DELIVERS — deliveryService.deliver below is a real POST — so it is a send door and
        // obeys the same liveness rule as the retry and the two replays. Scoped to the tenant IN
        // THE QUERY, not by findLiveById: the id is a path parameter, and a bare by-id lookup would
        // let one tenant fire a test webhook at ANOTHER tenant's endpoint URL. And read INSIDE a
        // transaction of its own: the tenant is bound with SET LOCAL, which is transaction-scoped,
        // so this lookup answered 404 on every RLS-enforced hub until it was. Its own, and not the
        // method's, so the delivery below — up to the HttpClient's timeouts — holds no connection.
        WebhookEndpoint e = QuarkusTransaction.requiringNew().call(() -> repo.findLiveForTenant(id, tid));
        if (e == null) throw new NotFoundException("endpoint " + id + " not found");

        var descriptor = events.find(body.eventType())
            .orElseThrow(() -> new BadRequestException("Unknown event type: " + body.eventType()));

        Map<String, Object> sample = new LinkedHashMap<>();
        descriptor.payload().forEach((k, v) -> sample.put(k, sampleValueFor(v)));

        String payload;
        try { payload = mapper.writeValueAsString(sample); }
        catch (Exception ex) { throw new InternalServerErrorException(ex); }

        // No outbox row backs a synthetic test event, so no X-Lumnik-Event-Id header is sent.
        WebhookDeliveryService.DeliveryResult result = dispatcher.sendAsked(new Target(tid, id),
            now -> deliveryService.deliver(now, body.eventType(), null, payload));
        return TestResponse.of(result);
    }

    private static Object sampleValueFor(String type) {
        return switch (type) {
            case "long", "int", "integer" -> 0;
            case "map", "object" -> Map.of();
            case "list", "array" -> List.of();
            case "boolean" -> false;
            default -> "sample";
        };
    }

    @GET @Path("/{id}/deliveries")
    @Transactional
    public List<DeliveryRow> deliveries(@PathParam("tid") Long tid, @PathParam("id") Long id,
                                        @QueryParam("limit") @DefaultValue("50") int limit,
                                        @QueryParam("status") String status) {
        requireTenant(tid);
        if (repo.countForTenant(id, tid) == 0) throw new NotFoundException("endpoint " + id + " not found");
        var list = "failed".equals(status)
            ? deliveryRepo.recentFailedForEndpoint(id, limit)
            : deliveryRepo.recentForEndpoint(id, limit);
        return list.stream().map(DeliveryRow::from).toList();
    }

    public record DeliveryRow(Long id, String eventType, Integer httpStatus, String error,
                              Integer durationMs, OffsetDateTime attemptedAt) {
        public static DeliveryRow from(WebhookDelivery d) {
            return new DeliveryRow(d.getId(), d.getEventType(), d.getHttpStatus(),
                                   d.getError(), d.getDurationMs(), d.getAttemptedAt());
        }
    }

    @POST @Path("/{id}/deliveries/{did}/replay")
    public TestResponse replay(@PathParam("tid") Long tid, @PathParam("id") Long id,
                               @PathParam("did") Long did) {
        requireTenant(tid);
        // Read in a transaction of its own, for the same two reasons as /test above: the tenant's
        // SET LOCAL binding needs one, and the send in replay() must not hold it.
        record Found(WebhookEndpoint endpoint, WebhookDelivery delivery) {}
        Found f = QuarkusTransaction.requiringNew().call(() -> {
            // A deleted integration receives nothing more, by any door.
            WebhookEndpoint e = repo.findLiveForTenant(id, tid);
            if (e == null) throw new NotFoundException("endpoint " + id + " not found");
            WebhookDelivery d = deliveryRepo.findForTenant(did, tid);
            if (d == null || !d.getEndpointId().equals(id)) throw new NotFoundException("delivery " + did + " not found");
            return new Found(e, d);
        });

        return TestResponse.of(replayService.replay(f.endpoint(), f.delivery()));
    }

    // ── Private helpers ─────────────────────────────────────────────────────

    private IntegrationDto withQueue(WebhookEndpoint e, List<String> warnings) {
        return IntegrationDto.from(e, deliveryRepo.queues(List.of(e.getId())).getOrDefault(e.getId(), Queue.EMPTY), warnings);
    }

    private void requireTenant(Long tid) {
        Long cur = TenantContextFilter.current();
        if (cur == null || !cur.equals(tid)) {
            LOG.warnf("Access denied: tenant not granted, tenant=%d, asked=%d", cur, tid);
            throw new ForbiddenException("Tenant mismatch");
        }
    }
}
