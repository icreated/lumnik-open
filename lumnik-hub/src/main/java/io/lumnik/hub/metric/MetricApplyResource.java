package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyDoorSupport;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.SchemaCardRefresher;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.RequireTenant;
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
import java.util.Set;
import java.util.TreeSet;

/**
 * Curated writes of kind:Metric: apply = validate, then compile, in one transaction ({@link MetricViewCompiler#apply}).
 * Integrator door. The caller holds the scope it declares and the scope already stored under the name; a name another
 * tenant holds is a {@code 409}, an entity this tenant does not read a {@code 404}.
 */
@DeploymentWide
@Path("/api/metrics/apply")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class MetricApplyResource {
  /**
   * The sibling literal under /api/metrics: a metric so named would list but never be read or deleted (a get or a
   * delete of it reaches this door, a 405). The parser refuses it ({@link MetricManifestParser#metricName}).
   */
  static final Set<String> RESERVED_NAMES = Set.of("apply");

  @Inject MetricViewCompiler compiler;
  @Inject MetricStore store;
  @Inject AuditRecorder audit;
  @Inject SchemaCardRefresher cardRefresher;

  @POST
  @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
  public Response apply(String body) {
    long tenant = RequireTenant.current();
    MetricManifestParser parser = MetricManifestParser.INSTANCE;

    JsonNode root = ApiErrors.orBadRequest(() -> parser.readTree(body));
    // Before the parse: a key the door does not honor is refused as unknown whatever its value, never by the
    // parser's own words, which would tell that the key exists.
    List<String> unknown = parser.unknownKeys(root);
    Optional<Response> unknownRefusal =
        ApplyDoorSupport.refuseUnknownKeys("Metric", unknown, MetricManifestParser.honoredSurface());
    if (unknownRefusal.isPresent()) return unknownRefusal.get();
    MetricManifest manifest = ApiErrors.orBadRequest(() -> parser.parse(root));

    // The scope declared, then the one stored under the name: both before the entity is looked up, so a caller refused
    // for either learns nothing of which entities exist. The compiler's guarded upsert asks the second again, atomically,
    // and answers an entity of none of a bound caller's scopes as it answers a missing one.
    if (!ScopeGrants.allows(manifest.scope())) return ApiErrors.scopeNotGranted();
    ApplyScopeBoundary.refuseUnlessCallerHoldsScope(store.find(tenant, manifest.name()).map(StoredMetric::scope));

    // a ChangedMeanwhile is ChangedMeanwhileMapper's 409; each refusal has ApplyScopeBoundary.refuseUnlessApplied's words
    return switch (ApiErrors.orBadRequest(
        () -> compiler.apply(manifest, body, ScopeGrants.granted().orElse(null), tenant))) {
      case MetricApplyResult.Applied applied -> {
        // Committed: the cards follow, the scope the metric left and the one it entered. Best-effort, never failing.
        Set<String> scopes = new TreeSet<>(applied.previousScope().stream().toList());
        scopes.add(manifest.scope());
        cardRefresher.afterMetricsChanged(List.of(manifest.name()), tenant, scopes);
        yield applied(manifest, body, applied.version());
      }
      case MetricApplyResult.NameTaken ignored -> ApiErrors.conflict(ScopeGuardedUpsert.NAME_TAKEN);
      case MetricApplyResult.NameHeldOutOfScope ignored -> ApiErrors.scopeNotGranted();
    };
  }

  private Response applied(MetricManifest manifest, String body, int version) {
    // The compiler writes raw JDBC on the admin datasource: this is the only record of who changed the metric when.
    audit.record("Metric", manifest.name(), "APPLY", Map.of(
        "scope", manifest.scope(),
        "manifest_sha256", AuditRecorder.sha256(body)));
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("name", manifest.name());
    // the version this apply compiled, as it committed: a read-back could see a later apply's
    result.put("definitionVersion", version);
    return Response.ok(result).build();
  }
}
