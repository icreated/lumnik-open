package io.lumnik.hub.api.run;

import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.connector.ConnectorScope;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.lumnik.hub.connector.repository.ConnectorDeadLetterRepository;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.connector.runtime.ConnectorRunDispatcher;
import io.lumnik.hub.connector.runtime.RunCancelRequests;
import io.lumnik.hub.process.RunEvaluation;
import io.lumnik.hub.tenant.RequireUser;
import io.lumnik.hub.tenant.TenantContextFilter;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@CallerBound
@Path("/api/platform/runs")
@Produces(MediaType.APPLICATION_JSON)
public class RunAdminResource {

  @Inject ConnectorRunRepository repo;
  @Inject ConnectorDeadLetterRepository dlq;
  @Inject ConnectorRepository connectors;
  @Inject ConnectorEndpointRepository endpoints;
  @Inject ConnectorEngine engine;
  @Inject ConnectorRunDispatcher dispatcher;
  @Inject RunCancelRequests requests;
  @Inject RunEvaluation evaluation;
  @Inject CoverageStepBack stepBack;

  @GET
  @Transactional
  public List<RunAdminDto> list(@QueryParam("limit") @DefaultValue("50") int limit,
                                @QueryParam("connector") String connectorId,
                                @QueryParam("endpoint") String endpointId) {
    int capped = Math.min(Math.max(limit, 1), 200); // >=1: page(0,0) would throw; limit<=0 is a nonsense request
    // Newest first — the ledger is read top-down for "what just happened"; findAll() alone is unordered.
    // Both filters narrow the QUERY, not its result: the ledger is global, so a page filtered after
    // the fact answers about the hub's newest N runs rather than what was asked for — on a busy hub
    // a quiet connector came back as an empty table, read as "this connector never ran".
    // ?endpoint= is the finer half of the same address: a connector fans out and writes one row per
    // endpoint, so ?connector= cannot answer "this table's runs" — which is what a drill-down asks.
    // A scope-bound caller sees the runs of the connectors they hold (#1212): a named connector of
    // another scope is the uniform 403, and the query itself is narrowed to their reach.
    UUID cid = filterId(connectorId);
    if (cid != null) ConnectorScope.held(connectors, cid);
    var page = repo.findRecent(TenantContextFilter.current(), cid, filterId(endpointId),
        ConnectorScope.heldIds(connectors), capped);
    var names = connectors.namesById(page.stream().map(ConnectorRun::getConnectorId).distinct().toList());
    // One more projection, one more query: without it a connector that fans out over several
    // endpoints writes rows this ledger cannot tell apart. A run with no endpoint contributes no
    // id and gets no name — and the null is checked BEFORE the lookup below, not after: a page
    // where no run has an endpoint leaves namesById returning Map.of(), whose get(null) throws
    // rather than answering null.
    var endpointNames = endpoints.namesById(
        page.stream().map(ConnectorRun::getEndpointId).filter(Objects::nonNull).distinct().toList());
    // One grouped COUNT for the whole page: it used to be one per run, up to 200 on each refresh (#892).
    var deadLetters = dlq.countByRuns(page.stream().map(ConnectorRun::getId).toList());
    var steppedBack = stepBack.of(page.stream().map(ConnectorRun::getId).toList());
    var evaluated = evaluation.snapshot(TenantContextFilter.current());
    return page.stream()
        .map(r -> RunAdminDto.from(r, engine.waitsTurnSince(r.getId()), deadLetters.get(r.getId()), names.get(r.getConnectorId()),
            r.getEndpointId() == null ? null : endpointNames.get(r.getEndpointId()),
            steppedBack.get(r.getId()), evaluated))
        .toList();
  }

  @GET
  @Path("{id}")
  @Transactional
  public Response get(@PathParam("id") UUID id) {
    var r = held(id);
    if (r == null) return ApiErrors.notFound("run " + id + " not found");
    var names = connectors.namesById(List.of(r.getConnectorId()));
    // null when the run has no endpoint: a row predating endpoints, or one whose endpoint was
    // hard-deleted (ON DELETE SET NULL, V13). List.of(null) would throw either way.
    var endpointName = r.getEndpointId() == null ? null
        : endpoints.namesById(List.of(r.getEndpointId())).get(r.getEndpointId());
    return Response.ok(RunAdminDto.from(r, engine.waitsTurnSince(r.getId()), dlq.countByRun(r.getId()),
        names.get(r.getConnectorId()), endpointName, stepBack.of(List.of(r.getId())).get(r.getId()),
        evaluation.snapshot(TenantContextFilter.current()))).build();
  }

  /**
   * The tenant's run under {@code id}, null when it has none; 403 thrown when the caller does not
   * hold its connector (#1212) — a run carries counts, table names and the error message.
   */
  private ConnectorRun held(UUID id) {
    var r = repo.findByIdForTenant(id, TenantContextFilter.current());
    if (r != null) ConnectorScope.held(connectors, r.getConnectorId());
    return r;
  }

  /** A filter id, or null when the caller gave none — never ignored when it cannot be read. */
  private static UUID filterId(String raw) {
    return raw == null ? null : ApiErrors.uuidOrRefuse(raw);
  }

  /**
   * Requests cancellation of a run. Cooperative, same as {@link ConnectorEngine#cancel(UUID)}: a
   * 202 means the request was recorded, not that the run has stopped — one waiting on its source
   * ends at once, one that is writing after that chunk, or completes if that chunk was its last.
   *
   * <p>There is a real window between the run row being created ({@code Running} in the ledger) and
   * the engine's chunk loop registering the run (endpoint/connector lookup, advisory-lock
   * acquisition — several DB round-trips): a cancel arriving in that window finds a {@code Running}
   * row but no chunk loop watching it yet, and is refused with the same 409 as a genuinely orphaned
   * run. That is honest, not a bug — in that window, a retry a moment later succeeds once the loop
   * has registered; a genuinely orphaned run — one with no chunk loop in this JVM watching it —
   * sees no retry succeed.
   *
   * <p>No role annotation here: {@code /api/platform/*} is already integrator-only via
   * {@code PlatformApiAuthFilter}.
   */
  @POST
  @Path("{id}/cancel")
  @Consumes(MediaType.WILDCARD)
  @Transactional
  public Response cancel(@PathParam("id") UUID id) {
    // Same tenant-scoped lookup as get(): engine.cancel(UUID) is blind to the tenant and to the
    // scope, so this read is both boundaries.
    var r = held(id);
    if (r == null) return ApiErrors.notFound("run " + id + " not found");

    // A queued run belongs to no worker: it is ended here, not cancelled cooperatively (#952).
    if (ConnectorRunStatus.QUEUED.sqlValue().equals(r.getStatus())) {
      var outcome = dispatcher.cancelQueued(id, TenantContextFilter.current());
      if (outcome == ConnectorRunDispatcher.QueuedCancel.CANCELLED) {
        return Response.status(202).type(MediaType.APPLICATION_JSON)
            .entity(Map.of("status", "cancelled", "runId", id.toString())).build();
      }
      if (outcome == ConnectorRunDispatcher.QueuedCancel.BUSY) {
        return ApiErrors.conflict("run " + id + " is being started; try again in a moment");
      }
      // It started or ended while the cancel waited: read what it is now and go on as for any other run.
      repo.getEntityManager().clear();
      r = repo.findByIdForTenant(id, TenantContextFilter.current());
      if (r == null) return ApiErrors.notFound("run " + id + " not found");
    }

    if (!ConnectorRunStatus.isRunning(r.getStatus())) {
      return ApiErrors.conflict("run " + id + " already ended (" + r.getStatus() + ")");
    }

    // engine.cancel() mutates in-JVM state (liveRuns) that a transaction rollback cannot undo —
    // safe here because nothing above this point has dirtied the entity, so there is nothing to
    // roll back if the request fails after this line.
    if (!engine.cancel(id) && !requests.ask(id, r.getTenantId(), r.getEndpointId())) {
      // A lost race, not necessarily an orphan: the run may have ended naturally between the
      // Running read above and this call, in which case liveRuns no longer holds it for a reason
      // unrelated to "nothing is watching this run". Re-read past the L1 cache — this row is
      // already managed in this @Transactional's persistence context, so a naive re-read would
      // hand back the stale Running snapshot instead of the committed terminal status (the same
      // trap ConnectorEngine.currentCursor() clears the persistence context for) — so the 409
      // names the real cause instead of mislabeling it.
      repo.getEntityManager().clear();
      var after = repo.findByIdForTenant(id, TenantContextFilter.current());
      if (after != null && !ConnectorRunStatus.isRunning(after.getStatus())) {
        return ApiErrors.conflict("run " + id + " already ended (" + after.getStatus() + ")");
      }
      return ApiErrors.conflict("no hub is running run " + id + ": it is marked Failed within a minute");
    }

    return Response.status(202).type(MediaType.APPLICATION_JSON)
        .entity(Map.of("status", "cancellation requested", "runId", id.toString())).build();
  }
  /**
   * #2470: a person accepts that the values run {@code id} emptied are missing — never that they were delivered or
   * corrected. Its cell_errors stay as counted; who accepted, and when, is written beside them, and Lux stops counting
   * the run against its stream. {@code {"accepted": 0}} for a run that owes nothing: it emptied no cell, was accepted
   * already, or its stream was read again whole since. A run still going is refused, 409: it may empty more.
   */
  @POST
  @Path("{id}/accept-loss")
  @Consumes(MediaType.WILDCARD)
  @Transactional
  public Response acceptLoss(@PathParam("id") UUID id) {
    var r = held(id);
    if (r == null) return ApiErrors.notFound("run " + id + " not found");
    ConnectorScope.heldForUpdate(connectors, r.getConnectorId());   // held until the acceptance commits (#1217)
    if (!ConnectorRunStatus.fromSql(r.getStatus()).isTerminal()) {
      return ApiErrors.conflict("run " + id + " has not ended (" + r.getStatus() + "): accept its loss once it ends");
    }
    return accepted(repo.acceptLoss(TenantContextFilter.current(), id, null, null, RequireUser.current(),
        Instant.now()));
  }

  /**
   * #2470: the same acceptance over every ended run of {@code connector} — of {@code endpoint} when named — that still
   * owes values it emptied; a run still going is left to owe its own. How many it accepted; none again on a second
   * call.
   */
  @POST
  @Path("accept-loss")
  @Consumes(MediaType.WILDCARD)
  @Transactional
  public Response acceptLossAll(@QueryParam("connector") String connectorId,
                                @QueryParam("endpoint") String endpointId) {
    if (connectorId == null) {
      return ApiErrors.badRequest("name the run, or the connector (connector) whose emptied values to accept missing");
    }
    UUID cid = ApiErrors.uuidOrRefuse(connectorId);
    UUID eid = filterId(endpointId);
    if (ConnectorScope.heldForUpdate(connectors, cid) == null) {
      return ApiErrors.notFound("connector " + cid + " not found");
    }
    return accepted(repo.acceptLoss(TenantContextFilter.current(), null, cid, eid, RequireUser.current(),
        Instant.now()));
  }

  private static Response accepted(int runs) {
    return Response.ok(Map.of("accepted", runs)).type(MediaType.APPLICATION_JSON).build();
  }
}
