package io.lumnik.hub.api.sources;

import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.connector.ConnectorScope;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.source.csv.CsvIngestService;
import io.lumnik.hub.tenant.RequireTenant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;


/**
 * One-shot CSV ingestion endpoint. Tenant comes from the auth-resolved context
 * (JWT in prod; in dev-bypass the X-Tenant-Id header is honored via TenantContextFilter).
 *
 * <pre>
 * POST /api/platform/sources/csv/ingest
 *   Content-Type: multipart/form-data
 *
 *   file=&lt;binary&gt;  name=customers  scope=billing
 * </pre>
 */
@ApplicationScoped
@CallerBound
@Path("/api/platform/sources/csv")
@Produces(MediaType.APPLICATION_JSON)
public class CsvIngestResource {

    private static final Logger LOG = Logger.getLogger(CsvIngestResource.class);

    /** An ingest is written batch by batch, file after file: what the batches before a refused one became (#2627). */
    private static final String EARLIER_BATCHES = ". Earlier batches of this ingest may already be written, with their"
        + " events; sending it again keeps them, once, and writes the rest";

    @Inject CsvIngestService service;

    @POST
    @Path("/ingest")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public CsvIngestResult ingest(@BeanParam CsvIngestForm form) {
        // The tags the one-shot will carry — its scope, "system" when none is given — must all be
        // the caller's (#1212, the apply door's rule); a re-ingest also asks about the tags it replaces.
        ConnectorScope.refuseUnlessHolds(CsvIngestService.connectorTags(form));
        // The one-shot creates (or, on a breath, rewrites) a dormant connector: a connector write (#1193), audited as
        // its owner commits, before the first batch (#2635).
        return service.execute(form, RequireTenant.current());
    }

    /** A taken ingest name is a conflict with its own gestures, not an anonymous 500. */
    @ServerExceptionMapper
    public Response duplicate(CsvIngestService.DuplicateIngestName e) {
        return ApiErrors.conflict(e.getMessage());
    }

    /**
     * The service refuses unusable request shapes with {@link IllegalArgumentException} — a missing
     * upload, or a name over a multi-file source (A11). Unmapped, those surface as a 500 whose
     * message Quarkus withholds in production: a refusal nobody can read teaches nothing. Scoped to
     * this resource (declared inside it), so no other endpoint's error contract moves, and the
     * shape matches the house's — {@code {"error": "..."}}.
     */
    @ServerExceptionMapper
    public Response refused(IllegalArgumentException e) {
        // A message-less IllegalArgumentException is legal Java: toString() names its type, which
        // says more than ApiErrors' generic "Bad Request" fallback would; /api/platform/* is
        // integrator-only, so the type name is no leak.
        String reason = e.getMessage() != null ? e.getMessage() : e.toString();
        return ApiErrors.badRequest(reason);
    }

    /**
     * #2627: the target's event subscriptions could not be read, so the batch was not written — a 503 in the hub's
     * words, the cause to the log, and what the batches before it became.
     */
    @ServerExceptionMapper
    public Response unread(RowEventGate.SubscriptionsUnread e) {
        LOG.warnf(e, "one-shot CSV ingest stopped: %s", e.getMessage());
        return ApiErrors.status(503, e.getMessage() + EARLIER_BATCHES).build();
    }
}
