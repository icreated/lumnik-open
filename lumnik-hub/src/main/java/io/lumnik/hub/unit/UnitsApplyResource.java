package io.lumnik.hub.unit;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.TenantWide;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyDoorSupport;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.tenant.TenantContextFilter;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;
import java.util.Optional;

/**
 * Curated writes of kind: Units (#2522): validate, then upsert as the tenant's display, replacing what it held — never
 * dropping or changing a unit it defined ({@code 409}, #2539). A display
 * has no scope of its own: the door is the whole tenant's ({@code @TenantWide}), so no caller bound to a scope reaches it
 * and no stored scope is overwritten unseen.
 */
@TenantWide
@DeploymentWide
@CallerBound
@Path("/api/units/apply")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class UnitsApplyResource {

    @Inject UnitsStore store;
    @Inject AuditRecorder audit;

    @POST
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    public Response apply(String body) {
        long tenant = RequireTenant.current();
        UnitsManifestParser parser = UnitsManifestParser.INSTANCE;
        JsonNode root = ApiErrors.orBadRequest(() -> parser.readTree(HubYaml.unambiguous(body)));
        // before the parse: a key the door does not honor is refused as unknown whatever its value
        Optional<Response> unknown = ApplyDoorSupport.refuseUnknownKeys("Units", parser.unknownKeys(root),
            UnitsManifestParser.honoredSurface());
        if (unknown.isPresent()) return unknown.get();
        UnitsManifest units = ApiErrors.orBadRequest(() -> parser.parse(root));
        long revision = store.apply(units, body, tenant, TenantContextFilter.currentUser());   // refused: UnitsRefusedMapper
        audit.record("Units", units.name(), "APPLY", Map.of("manifest_sha256", AuditRecorder.sha256(body)));
        return Response.ok(Map.of("name", units.name(), "revision", revision)).build();
    }
}
