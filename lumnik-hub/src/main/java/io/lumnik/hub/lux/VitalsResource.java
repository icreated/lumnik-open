package io.lumnik.hub.lux;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.lux.VitalStore.StoredVital;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.tenant.RequireTenant;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reads and deletes of kind:Vital (#2336). A vital follows its metric's current scope ({@link VitalStore#visible}):
 * a caller outside it gets the uniform {@code 403}, and a vital whose metric is gone is as absent to a bound caller.
 */
@CallerBound
@Path("/api/vitals")
@Produces(MediaType.APPLICATION_JSON)
public class VitalsResource {

    /** What {@code status} says of a vital this hub no longer reads ({@link StoredVital#valid}). */
    static final String INVALID = "invalid";

    /**
     * One vital on the wire; {@code owner} is absent when none is declared. A vital this hub no longer reads has
     * {@code status} {@code invalid} and only its name, metric, revision and apply time; {@code status} is absent
     * otherwise.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VitalView(String name, String metric, String measure, String direction, BigDecimal watch,
                            BigDecimal critical, String owner, long revision, String appliedAt, String status) {}

    @Inject VitalStore store;
    @Inject MetricStore metrics;
    @Inject AuditRecorder audit;

    @GET
    @RequiresPermission("lm_user")
    public List<VitalView> list() {
        long tenant = RequireTenant.current();
        List<StoredVital> stored = store.list(tenant);
        Set<String> names = stored.stream().map(StoredVital::metric).collect(Collectors.toSet());
        Map<String, StoredMetric> byName = names.isEmpty() ? Map.of() : metrics.findAll(tenant, names);
        return stored.stream()
            .filter(v -> VitalStore.visible(Optional.ofNullable(byName.get(v.metric()))))
            .map(VitalsResource::view)
            .toList();
    }

    @GET
    @Path("/{name}")
    @RequiresPermission("lm_user")
    public Response get(@PathParam("name") String name) {
        ApiErrors.checkOrBadRequest(() -> VitalName.check(name, "name"));
        long tenant = RequireTenant.current();
        Optional<StoredVital> found = store.find(tenant, name);
        return refusal(tenant, found, name).orElseGet(() -> Response.ok(view(found.get())).build());
    }

    /** Drops the vital this tenant owns; a shared one it only reads is a {@code 404}, as none. */
    @DELETE
    @Path("/{name}")
    @RequiresPermission("lm_integrator")
    @DeploymentWide
    public Response delete(@PathParam("name") String name) {
        ApiErrors.checkOrBadRequest(() -> VitalName.check(name, "name"));
        long tenant = RequireTenant.current();
        Optional<StoredVital> found = store.find(tenant, name);
        Optional<Response> refused = refusal(tenant, found, name);
        if (refused.isPresent()) return refused.get();
        // the write asks the stored metric scope again, atomically, as the metric's own delete does
        return switch (store.delete(tenant, name, ScopeGrants.granted().orElse(null))) {
            case ABSENT -> VitalStore.notFound(name);
            case HELD_OUT_OF_SCOPE -> ApiErrors.scopeNotGranted();
            case DELETED -> {
                audit.record("Vital", name, "DELETE", Map.of());
                yield Response.noContent().build();
            }
        };
    }

    /** {@code DELETE /api/vitals/} names no vital: the caller's malformed input, refused naming the field. */
    @DELETE
    @RequiresPermission("lm_integrator")
    @DeploymentWide
    public Response deleteWithoutName() {
        return ApiErrors.badRequest("name is required");
    }

    /** {@link VitalStore#refusal} of {@code found}, its metric as the tenant reads it now. */
    private Optional<Response> refusal(long tenant, Optional<StoredVital> found, String name) {
        return VitalStore.refusal(name, found, v -> metrics.find(tenant, v.metric()));
    }

    private static VitalView view(StoredVital v) {
        String appliedAt = v.appliedAt().toString();
        if (!v.valid()) {
            return new VitalView(v.name(), v.metric(), null, null, null, null, null, v.revision(), appliedAt, INVALID);
        }
        VitalManifest m = v.manifest();
        return new VitalView(m.name(), m.metric(), m.measure(), m.direction().name().toLowerCase(Locale.ROOT),
            m.watch(), m.critical(), m.owner(), v.revision(), appliedAt, null);
    }
}
