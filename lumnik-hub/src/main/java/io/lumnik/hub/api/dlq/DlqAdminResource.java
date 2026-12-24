package io.lumnik.hub.api.dlq;

import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.text.Text;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.connector.ConnectorScope;
import io.lumnik.hub.connector.domain.ConnectorDeadLetter;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorDeadLetterRepository;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.DeadLetterCapture;
import io.lumnik.hub.connector.runtime.DeadLetterCapture.Waiting;
import io.lumnik.hub.tenant.RequireUser;
import io.lumnik.hub.tenant.TenantContextFilter;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.COMPLETED;

@CallerBound
@Path("/api/platform/dlq")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.WILDCARD)
public class DlqAdminResource {

  @Inject ConnectorDeadLetterRepository repo;
  @Inject ConnectorRepository connectors;
  @Inject ConnectorEndpointRepository endpoints;
  @Inject ConnectorRunRepository runs;
  @Inject DeadLetterCapture capture;

  private static final String ENDPOINT_ALONE = "an endpoint is named with its connector (connector)";

  @GET
  @Transactional
  public List<DlqAdminDto> list(@QueryParam("limit") @DefaultValue("100") int limit,
                                 @QueryParam("connector") String connectorId,
                                 @QueryParam("endpoint") String endpointId,
                                 @QueryParam("run") String runId) {
    // ?run= wins over ?connector= (connector is ignored when both are passed).
    // ?run= = full history for that run (all reasons/resolutions).
    // ?connector= = pending queue only (unresolved entries for that connector); &endpoint= narrows it to the
    // stream Lux names (#2441).
    endpointNamesItsConnector(connectorId, endpointId);
    int capped = Math.min(Math.max(limit, 1), 200); // >=1: page(0,0) would throw; limit<=0 is a nonsense request
    // A dead letter carries the rejected row's values, so each branch asks the connector rule (#1212):
    // a named run or connector of another scope is the uniform 403, the unfiltered list narrows to
    // the connectors the caller holds.
    List<ConnectorDeadLetter> entries;
    if (runId != null) {
      UUID rid = ApiErrors.uuidOrRefuse(runId);
      var run = runs.findByIdForTenant(rid, TenantContextFilter.current());
      if (run != null) ConnectorScope.held(connectors, run.getConnectorId());
      entries = repo.findByRun(rid, capped);
    } else if (connectorId != null) {
      UUID cid = ApiErrors.uuidOrRefuse(connectorId);
      ConnectorScope.held(connectors, cid);
      entries = endpointId == null ? repo.findPendingByConnector(cid, capped)
          : repo.findPendingByEndpoint(cid, ApiErrors.uuidOrRefuse(endpointId), capped);
    } else {
      // findAllActive (not findAll): exclude soft-deleted/GDPR-erased rows, consistent with the
      // by-run/by-connector branches and GET /{id} — the unfiltered list must not leak erased payloads.
      entries = repo.findAllActive(ConnectorScope.heldIds(connectors), capped);
    }
    return dtos(entries);
  }

  @GET
  @Path("{id}")
  @Transactional
  public Response get(@PathParam("id") UUID id) {
    var d = held(id);
    if (d == null) return ApiErrors.notFound("DLQ entry " + id + " not found");
    return Response.ok(dtos(List.of(d)).get(0)).build();
  }

  /** Each entry with its connector's and its endpoint's names, one query each. */
  private List<DlqAdminDto> dtos(List<ConnectorDeadLetter> entries) {
    var names = connectors.namesById(entries.stream().map(ConnectorDeadLetter::getConnectorId).distinct().toList());
    var endpointNames = endpoints.namesById(entries.stream().map(ConnectorDeadLetter::getEndpointId)
        .filter(Objects::nonNull).distinct().toList());
    return entries.stream().map(d -> DlqAdminDto.from(d, names.get(d.getConnectorId()),
        d.getEndpointId() == null ? null : endpointNames.get(d.getEndpointId()))).toList();
  }

  /**
   * #2441: discards every waiting entry of a run ({@code run}), or of a connector ({@code connector}) — of one
   * endpoint when {@code endpoint} names it: a person accepts in one gesture that those rows are missing. A broken
   * mapping dead-letters every row of a run, and one by one they would never all be closed. How many it closed.
   */
  @POST
  @Path("discard")
  @Transactional
  public Response discardAll(@QueryParam("run") String runId, @QueryParam("connector") String connectorId,
                             @QueryParam("endpoint") String endpointId) {
    Waiting w = select(runId, connectorId, endpointId);
    return Response.ok(Map.of("discarded", capture.discardAll(w, RequireUser.current()))).build();
  }

  /**
   * #2441: marks replayed by {@code newRunId} every waiting entry the selection names that the run could have carried
   * again — under the rules one entry's replay follows ({@link #carrier}), each set aside before it started. How many
   * it closed.
   */
  @POST
  @Path("replayed")
  @Transactional
  public Response markAllReplayed(@QueryParam("run") String runId, @QueryParam("connector") String connectorId,
                                  @QueryParam("endpoint") String endpointId, @QueryParam("newRunId") String newRunId) {
    Waiting w = select(runId, connectorId, endpointId);
    if (Text.blank(newRunId)) return ApiErrors.badRequest("a replay names the run that carried the rows (newRunId);"
        + " entries no run carried are closed with discard");
    ConnectorRun run = carrier(newRunId, w.connector(), "these dead letters'");
    // a named run or endpoint is the stream the rows are owed to; a whole connector's are closed stream by stream, the
    // run's own only (DeadLetterCapture.Carrier)
    if (w.run() != null || w.endpoint() != null) sameStream(run, w.endpoint(), "these dead letters'");
    // a run that started before the one that set the rows aside — or that very run — carried none of them again
    if (w.run() != null
        && !run.getStartedAt().isAfter(runs.findByIdForTenant(w.run(), w.tenant()).getStartedAt())) {
      return ApiErrors.badRequest("run " + run.getId() + " started before run " + w.run() + " set these rows aside");
    }
    var carrier = new DeadLetterCapture.Carrier(run.getId(), run.getEndpointId(), run.getStartedAt());
    return Response.ok(Map.of("replayed", capture.markAllReplayed(w, carrier, RequireUser.current()))).build();
  }

  /**
   * #2441: what a close of several entries names — {@code run}'s entries, with the run's connector and endpoint, or
   * {@code connector}'s, of {@code endpoint} when named — its connector this tenant's and held by the caller until
   * the close commits (#1217). A run named beside a connector or an endpoint is refused: a close never guesses.
   */
  private Waiting select(String runId, String connectorId, String endpointId) {
    Long tenant = TenantContextFilter.current();
    if (runId != null) {
      if (connectorId != null || endpointId != null) {
        throw refused("name the run (run) or the connector (connector), not both: a close never guesses which");
      }
      UUID rid = ApiErrors.uuidOrRefuse(runId);
      var run = runs.findByIdForTenant(rid, tenant);
      if (run == null) throw new NotFoundException("run " + rid + " not found");
      ConnectorScope.heldForUpdate(connectors, run.getConnectorId());
      return new Waiting(tenant, rid, run.getConnectorId(), run.getEndpointId());
    }
    endpointNamesItsConnector(connectorId, endpointId);
    if (connectorId == null) {
      throw refused("name the run (run) or the connector (connector) whose waiting dead letters to close");
    }
    UUID cid = ApiErrors.uuidOrRefuse(connectorId);
    if (ConnectorScope.heldForUpdate(connectors, cid) == null) {
      throw new NotFoundException("connector " + cid + " not found");
    }
    return new Waiting(tenant, null, cid, endpointId == null ? null : ApiErrors.uuidOrRefuse(endpointId));
  }

  /**
   * The run a replay names, refused unless it can have carried the rows again (#1375): this tenant's, of
   * {@code connector}, and Completed; which stream it read is {@link #sameStream}'s. {@code whose} names the rows in
   * the refusal.
   */
  private ConnectorRun carrier(String newRunId, UUID connector, String whose) {
    UUID newRun = ApiErrors.uuidOrRefuse(newRunId);
    var run = runs.findByIdForTenant(newRun, TenantContextFilter.current());
    if (run == null) throw new NotFoundException("run " + newRun + " not found");
    if (!run.getConnectorId().equals(connector)) {
      throw refused("run " + newRun + " belongs to another connector than " + whose);
    }
    if (!COMPLETED.sqlValue().equals(run.getStatus())) {
      throw refused("run " + newRun + " ended " + run.getStatus() + ", not " + COMPLETED.sqlValue());
    }
    return run;
  }

  /**
   * #2441: refused unless {@code run} read the stream the rows are owed to — {@code endpoint}, or none, compared as
   * equals compares two nulls: an entry of no endpoint is the debt of the writer whose runs carry none, a stream of its
   * own (Lux reads it so), which a run of an endpoint never read again.
   */
  private static void sameStream(ConnectorRun run, UUID endpoint, String whose) {
    if (!Objects.equals(endpoint, run.getEndpointId())) {
      throw refused("run " + run.getId() + " read another endpoint than " + whose);
    }
  }

  private static void endpointNamesItsConnector(String connectorId, String endpointId) {
    if (endpointId != null && connectorId == null) throw refused(ENDPOINT_ALONE);
  }

  private static BadRequestException refused(String why) {
    return new BadRequestException(ApiErrors.badRequest(why));
  }

  @POST
  @Path("{id}/discard")
  @Transactional
  public Response discard(@PathParam("id") UUID id) {
    // The capture re-reads by id, which bypasses the tenant @Filter: only an entry this tenant
    // holds reaches it (#1216 review).
    var d = held(id);
    if (d == null) return ApiErrors.notFound("DLQ entry " + id + " not found");
    if (!capture.discard(id, RequireUser.current())) return alreadyResolved(d);
    return Response.status(204).build();
  }

  @POST
  @Path("{id}/replayed")
  @Transactional
  public Response markReplayed(@PathParam("id") UUID id,
                                @QueryParam("newRunId") String newRunId) {
    // The capture re-reads by id, which bypasses the tenant @Filter: only an entry this tenant
    // holds reaches it (#1216 review).
    var d = held(id);
    if (d == null) return ApiErrors.notFound("DLQ entry " + id + " not found");
    // Parsed here, not bound as a UUID: a @QueryParam that fails conversion is JAX-RS's 404,
    // where list's run/connector filters refuse the same mistake with a 400 (#1294).
    // The hub never re-reads a dead letter: without a run, "replayed" would be a discard under
    // another word, a claim nothing backs (#1377).
    if (Text.blank(newRunId)) return ApiErrors.badRequest("a replay names the run that carried the row (newRunId);"
        + " an entry no run carried is closed with discard");
    // The run is the proof the row was re-sent: it must be able to have done it (#1375).
    ConnectorRun run = carrier(newRunId, d.getConnectorId(), "this dead letter's");
    sameStream(run, d.getEndpointId(), "this dead letter's");
    if (!run.getStartedAt().isAfter(d.getCapturedAt()))
      return ApiErrors.badRequest("run " + run.getId() + " started before this dead letter was captured");
    if (!capture.markReplayed(id, run.getId(), RequireUser.current())) return alreadyResolved(d);
    return Response.status(204).build();
  }

  /**
   * A resolution is recorded once (#1375): the conditional write refused, so name the one that won —
   * re-read, since {@code d} was loaded before it (another close may have committed in between).
   */
  private Response alreadyResolved(ConnectorDeadLetter d) {
    repo.getEntityManager().refresh(d);
    return ApiErrors.conflict("DLQ entry " + d.getId() + " is already " + d.getResolution());
  }

  /**
   * The tenant's live dead letter under {@code id}, null when it has none; 403 thrown when the caller
   * does not hold its connector (#1212). Explicit tenant_id guard: EntityManager.find() bypasses
   * @Filter, so JPQL with an explicit tenantId condition prevents cross-tenant payload leakage.
   * Soft-deleted rows are absent: a GDPR-erased payload must not be fetchable by UUID.
   */
  private ConnectorDeadLetter held(UUID id) {
    var d = repo.find("id = ?1 and tenantId = ?2 and deletedAt is null", id, TenantContextFilter.current())
        .firstResult();
    if (d != null) ConnectorScope.held(connectors, d.getConnectorId());
    return d;
  }
}
