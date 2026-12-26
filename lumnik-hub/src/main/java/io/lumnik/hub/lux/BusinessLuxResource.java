package io.lumnik.hub.lux;

import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.AppScope;
import io.lumnik.hub.lux.LuxService.Found;
import io.lumnik.hub.tenant.RequireTenant;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;

import java.util.Optional;

/**
 * Lux for the business user (#2695): {@code GET /api/lux}, the vitals the caller may read, in words' codes and dates
 * ({@link BusinessReading}). {@code scope=} is the open app's ({@link AppScope}). The verdicts are {@link LuxService}'s,
 * those {@code /api/platform/lux} gives the integrator: one truth, told to two readers. A read writes nothing.
 */
@CallerBound
@Path("/api/lux")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_user")
public class BusinessLuxResource {

    @Inject LuxService lux;

    @GET
    public BusinessReading all(@Context UriInfo uri) {
        Optional<String> app = AppScope.of(uri.getQueryParameters());
        long tenant = RequireTenant.current();
        Found found = lux.found(tenant, Optional.empty())
            .where(m -> VitalStore.visible(m, app));
        return BusinessReading.of(lux.answer(tenant, found), lux.titles(found));
    }
}
