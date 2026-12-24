package io.lumnik.hub.unit;

import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.TenantWide;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.tenant.RequireTenant;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The doors of kind: Units (#2522): the tenant's display. Read by every user ({@code lm_user}); deleted by an integrator,
 * applied by one at {@link UnitsApplyResource}. A display has no scope of its own: it is the whole tenant's, and a caller
 * bound to a scope is refused it — the PWA reads it from {@code /api/bff/v1/me}, whoever calls.
 */
@TenantWide
@CallerBound
@Path("/api/units")
@Produces(MediaType.APPLICATION_JSON)
public class UnitsResource {

    @Inject UnitsStore store;
    @Inject AuditRecorder audit;

    @GET
    @RequiresPermission("lm_user")
    public Map<String, Object> get() {
        long tenant = RequireTenant.current();
        Optional<UnitsStore.StoredUnits> stored = store.find(tenant);
        DisplayView view = DisplayView.of(stored.map(UnitsStore.StoredUnits::display).orElse(UnitsManifest.DEFAULT));
        Map<String, Object> answer = new LinkedHashMap<>();
        stored.ifPresent(s -> answer.put("name", s.name()));
        answer.put("locale", view.locale());
        if (view.system() != null) answer.put("system", view.system());   // none chosen: every figure as stored
        answer.put("units", view.units());
        stored.ifPresent(s -> {
            if (!s.units().isEmpty()) answer.put("defines", defines(s.units()));
            answer.put("shared", s.owner() == null);
            answer.put("revision", s.revision());
            answer.put("appliedAt", s.appliedAt().toString());
        });
        return answer;
    }

    /** The tenant's own, gone: it reads the shared one again, or today's. One that defines units is kept (#2539). */
    @DELETE
    @RequiresPermission("lm_integrator")
    @DeploymentWide
    public Response delete() {
        Optional<String> deleted = store.delete(RequireTenant.current());   // refused: UnitsRefusedMapper
        if (deleted.isEmpty()) return ApiErrors.notFound("no units of this tenant");
        audit.record("Units", deleted.get(), "DELETE", Map.of());
        return Response.noContent().build();
    }

    /** #2539: each unit the tenant defines, by its name: its definition as written, its aliases when it has some. */
    private static Map<String, Object> defines(List<UnitsManifest.Defined> units) {
        Map<String, Object> defines = new LinkedHashMap<>();
        for (UnitsManifest.Defined d : units) {
            Map<String, Object> unit = new LinkedHashMap<>();
            unit.put("is", d.is());
            if (!d.unit().aliases().isEmpty()) unit.put("aliases", d.unit().aliases());
            defines.put(d.unit().symbol(), unit);
        }
        return defines;
    }
}
