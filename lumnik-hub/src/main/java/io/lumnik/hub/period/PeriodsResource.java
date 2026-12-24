package io.lumnik.hub.period;

import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.period.CloseSnapshotStore.Refused;
import io.lumnik.hub.process.BandTable;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.tenant.TenantContextFilter;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Closed periods (#2302), closed and read. A close is its tiers' scope's: a caller bound to scopes reads those it holds; another
 * scope's close, like another tenant's, is not shown to exist ({@code 404}), so a name says nothing of what a caller
 * may not read. A listing leaves the subjects out; one close comes whole, with the close that replaced it.
 */
@CallerBound
@Path("/api/periods")
@RequiresPermission("lm_user")
@Produces(MediaType.APPLICATION_JSON)
public class PeriodsResource {

    @Inject CloseSnapshotStore store;
    @Inject PeriodCapture capture;
    @Inject AuditRecorder audit;

    /**
     * Closes a period (#2302): {@code lm_integrator}, holding the tiers' scope — decided before anything of the source
     * is read: a Process of a scope the caller does not hold is « no process », as an absent one. {@code 201} with the
     * close; a correction of a close whose scope the caller does not hold is « no period », for it is not shown to
     * exist.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @RequiresPermission("lm_integrator")
    public Response close(JsonNode body) {
        PeriodRequest request;
        try {
            request = PeriodRequest.parse(body);
        } catch (IllegalArgumentException e) {
            return ApiErrors.badRequest(e.getMessage());
        }
        long tenant = RequireTenant.current();
        Long actor = TenantContextFilter.currentUser();
        CloseSnapshot close;
        try {
            close = capture.close(tenant, actor, request, ScopeGrants::allows);
        } catch (Refused r) {
            if (r.targetScope() != null && !ScopeGrants.allows(r.targetScope()))
                return ApiErrors.notFound("no period " + request.replaces());
            return ApiErrors.status(r.status(), r.getMessage()).build();
        }
        audit.record(tenant, actor, "period", close.name(), "close", summary(close));
        return Response.status(Response.Status.CREATED).entity(close).build();
    }

    /** What the audit keeps of a close: its tiers, how many subjects, the close it corrects. */
    private static Map<String, Object> summary(CloseSnapshot close) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("scope", close.scope());
        s.put("tiers", close.tiers().stream().map(t -> t.name() + "=" + t.process()).toList());
        s.put("default", close.defaultTier());
        s.put("subjects", close.subjectCount());
        s.put("replaces", close.replaces());
        return s;
    }

    /** This tenant's closes in the caller's scopes, newest first, without their subjects. */
    @GET
    public List<CloseSnapshot> list() {
        return store.list(RequireTenant.current()).stream().filter(c -> ScopeGrants.allows(c.scope())).toList();
    }

    /** One close, whole; {@code 400} for a name outside the rule, {@code 404} for one the caller may not read. */
    @GET
    @Path("{name}")
    public Response get(@PathParam("name") String name) {
        if (name == null || !CloseSnapshot.NAME.matcher(name).matches())
            return ApiErrors.badRequest("a period's name is " + BandTable.NAME_RULE);
        Optional<CloseSnapshot> close = store.find(RequireTenant.current(), name);
        if (close.isEmpty() || !ScopeGrants.allows(close.get().scope())) return ApiErrors.notFound("no period " + name);
        return Response.ok(close.get()).build();
    }
}
