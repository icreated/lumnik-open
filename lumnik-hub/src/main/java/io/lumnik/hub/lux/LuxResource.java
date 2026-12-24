package io.lumnik.hub.lux;

import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.lux.LuxService.Found;
import io.lumnik.hub.tenant.RequireTenant;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Optional;

/**
 * Lux (#2336): {@code GET /api/platform/lux}, every vital the caller may read with its two verdicts, and
 * {@code GET /api/platform/lux/{name}}, one, in the same shape. The integrator's door. A vital follows its metric's
 * current scope ({@link VitalStore#visible}): another scope's is the uniform {@code 403}, decided before anything is
 * read; a vital whose metric is gone is scopeless, as absent as none to a bound caller. A read writes nothing.
 */
@CallerBound
@Path("/api/platform/lux")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class LuxResource {

    @Inject LuxService lux;

    @GET
    public LuxAnswer all() {
        return lux.answer(RequireTenant.current(), Optional.empty());
    }

    @GET
    @Path("/{name}")
    public Response one(@PathParam("name") String name) {
        ApiErrors.checkOrBadRequest(() -> VitalName.check(name, "name"));
        long tenant = RequireTenant.current();
        Found found = lux.found(tenant, Optional.of(name));
        return VitalStore.refusal(name, found.vitals().stream().findFirst(), found::metricOf)
            .orElseGet(() -> Response.ok(lux.answer(tenant, found)).build());
    }
}
