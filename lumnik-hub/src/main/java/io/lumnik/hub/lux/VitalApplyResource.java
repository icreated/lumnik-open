package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyDoorSupport;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.lux.VitalStore.Upserted;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.tenant.TenantContextFilter;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.unit.UnitsStore;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Curated writes of kind:Vital (#2336): validate, then upsert. Integrator door. A vital has no scope of its own: the
 * caller holds the scope of the metric it reads, and the one the name's existing vital reads today. A metric the
 * tenant does not read is a {@code 400}, as the entity of a metric is.
 */
@DeploymentWide
@CallerBound
@Path("/api/vitals/apply")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class VitalApplyResource {

    /** The sibling literal under /api/vitals: a vital so named would list but never be read or deleted. */
    private static final String RESERVED_NAME = "apply";

    @Inject VitalStore store;
    @Inject MetricStore metrics;
    @Inject AuditRecorder audit;
    @Inject UnitsStore units;

    @POST
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    public Response apply(String body) {
        long tenant = RequireTenant.current();
        VitalManifestParser parser = VitalManifestParser.INSTANCE;

        JsonNode root = ApiErrors.orBadRequest(() -> parser.readTree(HubYaml.unambiguous(body)));
        // Before the parse: a key the door does not honor is refused as unknown whatever its value.
        Optional<Response> unknownRefusal = ApplyDoorSupport.refuseUnknownKeys("Vital", parser.unknownKeys(root),
            VitalManifestParser.honoredSurface());
        if (unknownRefusal.isPresent()) return unknownRefusal.get();
        VitalManifest vital = ApiErrors.orBadRequest(() -> parser.parse(root));
        if (RESERVED_NAME.equals(vital.name()))
            return ApiErrors.badRequest("metadata.name: this name is reserved");

        Optional<StoredMetric> metric = metrics.find(tenant, vital.metric());
        if (metric.isEmpty()) return ApiErrors.badRequest("spec.metric: no such metric");
        // The scope of the metric the vital would read, then the one the name's vital reads today: both before the
        // fitness is judged, so a refused caller learns nothing of the metric's shape.
        if (!ScopeGrants.allows(metric.get().scope())) return ApiErrors.scopeNotGranted();
        // a stored vital whose metric is gone reads no scope: a bound caller never overwrites it
        ApplyScopeBoundary.refuseUnlessCallerHolds(store.find(tenant, vital.name())
            .map(held -> metrics.find(tenant, held.metric()).map(m -> List.of(m.scope())).orElse(List.of())));

        // the fitness Lux reads by: a vital refused here could only read « the rule no longer fits »
        Optional<MetricManifest> read = VitalFit.readable(metric.get().yaml());
        Long owner = ManifestOwner.of(tenant);
        Vocabulary vocabulary = units.vocabulary(owner);   // its thresholds' units (#2541)
        Optional<String> unfit = VitalFit.unfit(metric.get(), owner, read, vital.measure(), vital.unit(), null,
            vocabulary);
        if (unfit.isPresent()) return ApiErrors.badRequest(unfit.get());

        // the write asks both scopes again, atomically — the metric's the vital now reads, and the stored vital's: a
        // re-scope of either between the reads above and here is a 403
        // #2483: the unit its thresholds are written in, as the measure holds it now — checked against at every read
        Upserted written = store.upsert(vital, body, tenant, TenantContextFilter.currentUser(),
            ScopeGrants.granted().orElse(null),
            VitalStore.recordedUnit(read.orElseThrow().measures().get(vital.measure()).unit()));
        ApplyScopeBoundary.refuseUnlessApplied(written.outcome());
        audit.record("Vital", vital.name(), "APPLY", Map.of(
            "scope", metric.get().scope(),
            "manifest_sha256", AuditRecorder.sha256(body)));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", vital.name());
        result.put("revision", written.revision());
        // #2476: the unit its thresholds are written in, against the measure's — said, never refused
        List<String> warnings = read.map(m -> UnitWarnings.of(vital, m, vocabulary,
            UnitsStore.ofSource(metric.get().owner(), vocabulary))).orElse(List.of());
        if (!warnings.isEmpty()) result.put("warnings", warnings);
        return Response.ok(result).build();
    }
}
