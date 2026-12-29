package io.lumnik.hub.entity;

import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.ask.SchemaCardRefresher;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.search.SearchIndexStore;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.tenant.TenantContextFilter;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The integrator's write door for canonical entities — global and {@code lm_admin}, the inverse of
 * {@code /api/entities/apply}. Kept off {@link EntityReadResource} on purpose: that class stays a
 * read of the RLS datasource, and this one never drags a write-side collaborator into an RLS read
 * path (the same reason {@code EntityApplyResource} is its own door). Its collaborators are apply's
 * — the compiler, the registry, the card refresher — not the read resource's.
 */
@DeploymentWide
@CallerBound
@Path("/api/entities")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_admin")
public class EntityWriteResource {

  @Inject EntityRegistry registry;
  @Inject EntityViewCompiler compiler;
  @Inject SchemaCardRefresher cardRefresher;
  @Inject SearchIndexStore searchIndexStore;
  @Inject AuditRecorder audit;
  @Inject DisabledWatchers watchers;

  /**
   * Remove an entity: purge every tenant's SearchIndex over it, drop its view, delete its manifest
   * row (atomically, admin DS), evict the in-memory entry, and refresh best-effort every tenant's
   * schema card that lists it, so the card drops it. Same scope asymmetry as apply — a bound integrator must hold ALL
   * the entity's scopes (allowsAll, the write rule); an unknown name is a 404. Not
   * {@code @Transactional}: the compiler runs its own atomic admin-DS transaction and rediscover
   * needs none, mirroring apply.
   *
   * <p>Trigger 6 (design §4, row 6): {@code purgeAllForEntity} runs INSIDE {@code compiler.delete}'s
   * own transaction (its {@link EntityViewCompiler.ConnectionWork} overload), not before it as a
   * separately-committed admin-DS statement — a review of this PR (#709) found that ordering left a
   * window where the purge had already landed but the DROP VIEW/manifest delete had not, if the
   * latter then failed. One commit now covers both, so a deleted entity's already-projected
   * documents are never stranded AND the SearchIndex rows can never disappear without the entity
   * itself actually going with them.
   */
  @DELETE
  @Path("/{name}")
  public Response delete(@PathParam("name") String name) {
    // entity names are hub-wide; a second hub instance's map may be cold. findReloadingIfMissing
    // re-reads the DB once before we decide the entity does not exist, so a valid delete is never a
    // false 404.
    long tenant = RequireTenant.current();
    EntityManifest m = registry.findReloadingIfMissing(tenant, name);
    if (m == null) return ApiErrors.notFound("entity " + name + " not found");
    if (!ScopeGrants.allowsAll(m.scopes())) return ApiErrors.scopeNotGranted();
    Long actor = TenantContextFilter.currentUser();
    Optional<EntityViewCompiler.Deleted> deleted;
    try {
      deleted = compiler.deleteReporting(tenant, m.name(), ScopeGrants.granted().orElse(null),
          c -> searchIndexStore.purgeAllForEntity(c, m.name(), actor));
    } catch (EntityReadException e) {
      return ApiErrors.conflict(e.getMessage());
    }
    if (deleted.isEmpty()) {
      return ApiErrors.notFound("entity " + name + " not found");
    }
    registry.remove(m.name());
    watchers.recordDisabled(deleted.get().processesDisabled(), deleted.get().workflowsDisabled());
    // The SearchIndexes it took are audited by the purge itself, each in the tenant that owned it.
    audit.record("Entity", m.name(), "DELETE", Map.of("scopes", m.scopes()));
    // Best-effort, like apply: the view + manifest row are already gone, so a card-refresh failure
    // must not fail the delete. Every card, in any tenant, that still lists the view loses it (#1538), and the views of
    // the metrics over it, which the delete left invalid (#2150): one pass.
    cardRefresher.afterEntitiesChanged(List.of(m.name()), tenant, m.scopes(), deleted.get().metrics());
    return Response.status(204).build();
  }
}
