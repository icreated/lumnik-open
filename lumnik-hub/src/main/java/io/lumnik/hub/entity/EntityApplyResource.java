package io.lumnik.hub.entity;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.SchemaCardRefresher;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.export.ExportUnitFit;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricViewCompiler.MetricOutcome;
import io.lumnik.hub.process.MatchIndexes;
import io.lumnik.hub.process.RowRollFit;
import io.lumnik.hub.search.SearchIndexRevalidator;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.tenant.TenantContextFilter;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.workflow.WorkflowChunks;
import io.lumnik.hub.workflow.WorkflowColumnFit;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import io.quarkus.agroal.DataSource;

@DeploymentWide
@CallerBound
@Path("/api/entities/apply")
@RequiresPermission("lm_admin")
public class EntityApplyResource {

  private static final Logger LOG = Logger.getLogger(EntityApplyResource.class);

  @Inject EntityManifestParser parser;
  @Inject EntityViewCompiler compiler;
  @Inject EntityRegistry registry;
  @Inject SchemaCardRefresher cardRefresher;
  @Inject SearchIndexRevalidator searchIndexes;
  @Inject MatchIndexes matchIndexes;
  @Inject AuditRecorder audit;
  @Inject MetricStore metrics;
  @Inject UnitsStore units;
  @Inject WorkflowChunks workflowChunks;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  /** {@code metricsInvalidated}: the metrics over the entity this apply left invalid that the caller reads (#2150). */
  public record ApplyResult(String name, String view,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> warnings,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<InvalidatedMetric> metricsInvalidated) {
    public ApplyResult(String name, String view) {
      this(name, view, List.of(), List.of());
    }
  }

  /** A metric that no longer compiles over the entity, and why. */
  public record InvalidatedMetric(String name, String reason) {}

  /** 63 bytes, PostgreSQL's identifier limit, less the view's {@code v_} prefix (names are ASCII). */
  static final int MAX_NAME_LENGTH = 61;

  @POST
  @Consumes("application/yaml")
  @Produces(MediaType.APPLICATION_JSON)
  public ApplyResult apply(String body) {
    // The message IS the refusal: the twelve docs/entities.md tables promise the exact problem
    // quoted back, and EntityApplyIT asserts it.
    EntityManifest m = ApiErrors.orBadRequest(() -> parser.parse(HubYaml.unambiguous(body)));
    // C3, for the kind that never got it. Jackson deserializes this manifest with
    // FAIL_ON_UNKNOWN_PROPERTIES=false, so a key the record does not declare is dropped in silence:
    // `scope:` for `scopes:` empties the scope list and the entity becomes invisible to every bound
    // user, and `colums:` takes the whole grounding block — labels, examples, and the values domain
    // the DomainGuard enforces — with a clean 200 either way. Same words and same order as the
    // View, Process and Workflow doors: one refusal, not one per kind.
    List<String> unknown = parser.unknownKeys(body);
    if (!unknown.isEmpty()) {
      throw new WebApplicationException(ApiErrors.badRequest(
          "unknown key(s) in the manifest: " + String.join(", ", unknown)
              + " — kind:Entity honors " + EntityManifestParser.honoredSurface()));
    }

    // #1604: PostgreSQL truncates an identifier past 63 bytes in silence, and every reader that maps
    // a view back to its entity (entityNameFromView, the #1600 widening's exact match) then misses
    // it. Refused here, not in the parser: an entity already stored must stay readable.
    if (m.name().length() > MAX_NAME_LENGTH) {
      throw new WebApplicationException(ApiErrors.badRequest("name has " + m.name().length()
          + " characters; at most " + MAX_NAME_LENGTH
          + " — its view v_<name> must fit PostgreSQL's 63-byte names"));
    }

    // A WRITE door asks allowsAll, not allowsAny. EntityReadResource is right to accept an overlap
    // — one grant is enough to SEE a resource someone else tagged — but publishing into a list you
    // only partly hold widens the scopes you do not. Before the compiler, which writes a view on
    // the BYPASSRLS admin datasource. A scopeless entity is likewise not a bound user's to create:
    // it would be invisible to them by the same rule that makes it visible to everyone else.
    if (!ScopeGrants.allowsAll(m.scopes())) {
      throw new WebApplicationException(ApiErrors.scopeNotGranted());
    }

    // …and the NAME is the other half of the address. EntityViewCompiler.apply conflicts on (name)
    // and sets scopes = EXCLUDED.scopes, so a caller who holds every scope they DECLARE can still
    // rewrite a manifest that lives in scopes they do not — re-homing it, or simply narrowing it out
    // of a scope by re-applying a subset. Same words as the check above (#509).
    //
    // ORDERED — read, then write — which a race can jump; the compiler re-asks atomically and
    // refuseUnlessApplied below is that second answer. This earlier one is kept because it refuses
    // BEFORE the compiler does any work and before the discovery/rediscover side effects, which no
    // rollback reaches (#582).
    long tenant = RequireTenant.current();
    // #2050: a name another owner's Entity holds is refused first, before any check below can say more about it.
    Optional<EntityRegistry.Stored> stored = registry.storedHubwide(m.name());
    if (stored.filter(s -> !ManifestOwner.ownedBy(tenant, s.owner())).isPresent()) {
      throw new WebApplicationException(ApiErrors.conflict(ScopeGuardedUpsert.NAME_TAKEN));
    }
    ApplyScopeBoundary.refuseUnlessCallerHolds(stored.map(EntityRegistry.Stored::scopes));

    // #1838: before anything is stored or compiled — a process already watching this Entity must not be left on a read
    // that can only scan.
    matchIndexes.refusalBeforeApply(m).ifPresent(why -> {
      throw new WebApplicationException(ApiErrors.badRequest(why));
    });

    EntityViewCompiler.ApplyReport report;
    try {
      // granted().orElse(null) — empty Optional means unscoped, i.e. every scope. The compiler
      // rolled its whole transaction back on a refusal, DDL included, so the view is as it was.
      report = compiler.applyReporting(m, body, ScopeGrants.granted().orElse(null), tenant);
      ApplyScopeBoundary.refuseUnlessApplied(report.outcome());
    } catch (SourceNotReadableException e) {
      LOG.infof("entity %s not applied: %s", m.name(), e.getMessage());   // the door answers the uniform 403 only
      throw new WebApplicationException(ApiErrors.scopeNotGranted());
    } catch (MissingSourceTableException | SourceEntityNotAppliedException | ProcessRollUnfitException
             | ProcessColumnGoneException | ProcessUnitChangedException | WorkflowWatchUnfitException
             | EntityReadException e) {
      // Predictable state (a fresh install, a Process to apply again first) — an honest refusal, not an anonymous 500.
      throw new WebApplicationException(ApiErrors.conflict(e.getMessage()));
    } catch (MissingSourceColumnException | MissingLookupColumnException | PointNotANumberException | UnitNotANumberException
             | SourceUnitRefusedException
             | LatestByUnorderedException | PreviousReadingRefusedException | SourceNotIngestedException | SourceEntityScopesException
             | RunProvenanceMappedException
             | MetricJoinRefusedException | FormulaRefusedException e) {
      throw new WebApplicationException(ApiErrors.badRequest(e.getMessage()));
    }
    registry.put(m, ManifestOwner.of(tenant));
    // #2316: committed, and outside every transaction, as a workflow's own disable clears it: the chat no longer reads a
    // lifecycle the hub stopped watching. Recorded in that workflow's tenant's trail as a disable by hand is, with why.
    for (WorkflowColumnFit.Elsewhere w : report.workflowsDisabled()) {
      workflowChunks.clear(w.tenant(), w.workflow());
      audit.record(w.tenant(), TenantContextFilter.currentUser(), "WorkflowManifest", w.workflow(), "UPDATE",
          Map.of("scope", w.scope(), "enabled", false, "reason", w.reason()));
    }
    // #2412: a Process it disabled, as the Process's own disable records it, with why
    for (RowRollFit.Elsewhere p : report.processesDisabled())
      audit.record(p.tenant(), TenantContextFilter.currentUser(), "Process", p.process(), "UPDATE",
          Map.of("scope", p.scope(), "enabled", false, "reason", p.reason()));
    // #2485: an Export it suspended, in its own tenant's trail, with why and what releases it
    for (ExportUnitFit.Suspended e : report.exportsSuspended())
      audit.record(e.tenant(), TenantContextFilter.currentUser(), "Export", e.export(), "UPDATE",
          Map.of("scope", e.scope(), "suspended", true, "reason", e.cause() + ExportUnitFit.GESTURE));
    audit.record("Entity", m.name(), "APPLY", Map.of(
        "scopes", m.scopes(), "manifest_sha256", AuditRecorder.sha256(body)));
    // #669: a column this re-apply dropped turns every tenant's SearchIndex that used it invalid.
    // Best-effort by contract — Search is optional and never refuses an Entity apply.
    searchIndexes.afterEntityApplied(m, body);
    for (EntityViewCompiler.StoredEntity reader : report.readers())   // #2728: their rows moved with this one's
      searchIndexes.afterEntityApplied(reader.manifest(), reader.yaml());
    // Make the entity askable in its scopes immediately, for the tenant of this request — resolved by
    // TenantContextFilter (header in dev, JWT in prod), NOT a raw header — and refresh every card, in
    // any tenant, that lists its view or describes one of its scopes: a scope it left, a column it
    // dropped, must not stay on a card Ask reads (#1538). Best-effort: the view + manifest are already
    // committed, so a discovery failure must NOT fail the apply. The metrics over the entity it recompiled or invalidated
    // follow in the same pass (#2150), their cards with the entity's: one listing, one rebuild per card.
    List<EntityManifest> changed = Stream.concat(Stream.of(m),
        report.readers().stream().map(EntityViewCompiler.StoredEntity::manifest)).toList();
    cardRefresher.afterEntitiesChanged(changed.stream().map(EntityManifest::name).toList(), tenant,
        changed.stream().flatMap(e -> e.scopes().stream()).distinct().toList(), report.metrics());
    // #2474: a unit the catalogue reads as a near miss or two ways is said, never refused; it is stored as written.
    Vocabulary vocabulary = units.vocabulary(ManifestOwner.of(tenant));   // its own: it is applied by its owner
    List<String> warnings = new ArrayList<>(UnitWarnings.of(m, vocabulary));
    // #2515: and one written for a column it joins from a metric, other than the measure's: the measure's is read
    warnings.addAll(UnitWarnings.joinedApart(m, metric -> metrics.latestCitation(tenant, metric), vocabulary));
    // #1838: a changed key expression may need an index no Process apply will ever ask for.
    warnings.addAll(matchIndexes.afterEntityApplied(m));
    // #2729: what watched it in a scope it has left decides nothing more there
    warnings.addAll(leftBehind(tenant, m.name()));
    warnings.addAll(ExportUnitFit.said(report.exportsSuspended(), tenant, ScopeGrants.granted().orElse(null)));
    return new ApplyResult(m.name(), EntityViewCompiler.viewName(m.name()), warnings,
        readable(tenant, report.metricsInvalidated()));
  }

  /** What the apply left in a scope without the Entity. It has committed: a failed read is logged, never the answer. */
  private List<String> leftBehind(long tenant, String entity) {
    try {
      return TableScope.leftOn(adminDs, tenant, EntityViewCompiler.VIEW_PREFIX
          + entity.toLowerCase(Locale.ROOT), ScopeGrants.granted().orElse(null));
    } catch (RuntimeException e) {
      LOG.warnf(e, "entity applied; what it suspended could not be listed: `lm process list` shows it");
      return List.of();
    }
  }

  /**
   * The invalidated metrics the caller would list ({@code GET /api/metrics}): its own and the shared ones, in the
   * scopes it holds. A shared entity carries other tenants' metrics too; their names are theirs. The apply has
   * committed: a list that cannot be read is logged and leaves the field out, never the answer the apply earned.
   */
  private List<InvalidatedMetric> readable(long tenant, List<MetricOutcome.Invalidated> invalidated) {
    if (invalidated.isEmpty()) return List.of();
    Set<String> listed;
    try {
      listed = metrics.listed(tenant, ScopeGrants.granted(), invalidated.stream().map(MetricOutcome::name).toList());
    } catch (RuntimeException e) {
      LOG.warnf(e, "entity applied; the metrics it invalidated could not be listed: `lm metric list` shows them");
      return List.of();
    }
    return invalidated.stream().filter(i -> listed.contains(i.name()))
        .map(i -> new InvalidatedMetric(i.name(), i.reason())).toList();
  }
}
