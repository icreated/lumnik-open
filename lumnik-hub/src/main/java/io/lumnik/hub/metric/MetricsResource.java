package io.lumnik.hub.metric;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.DeploymentWide;
import io.lumnik.hub.ask.SchemaCardRefresher;
import io.lumnik.hub.ask.ScopeFreshness;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.metric.MetricReader.MetricRows;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.ask.ScopeFreshness.Shown;
import io.lumnik.hub.metric.MetricViewCompiler.MetricDelete;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.unit.DisplayUnits;
import io.lumnik.hub.unit.ReadUnits;
import io.lumnik.hub.unit.UnitsManifest;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.view.ViewDataReader;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Scope-bound reads of kind:Metric, and its delete. A tenant reads its own metrics and the shared ones; another
 * tenant's is a {@code 404}. {@code GET /{name}} refuses in this order, each refusal hiding the next: no such metric
 * ({@code 404}), its scope not held (the uniform {@code 403}), invalid ({@code 409} with its reason).
 */
@CallerBound
@Path("/api/metrics")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_user")
public class MetricsResource {

  /** PostgreSQL's {@code query_canceled}: the read's statement timeout fired, worded as a view render words it. */
  private static final String QUERY_CANCELED = "57014";
  private static final String NUMERIC_OUT_OF_RANGE = "22003";
  private static final ObjectMapper JSON = Mappers.reading().build();
  /** A materialised metric with no current generation (#2156): asked again after this many seconds. */
  private static final String RETRY_AFTER_S = "60";

  @Inject MetricStore store;
  @Inject MetricReader reader;
  @Inject ScopeFreshness freshness;
  @Inject HeldByNames heldByNames;
  @Inject MetricViewCompiler compiler;
  @Inject SchemaCardRefresher cardRefresher;
  @Inject AuditRecorder audit;
  @Inject UnitsStore units;

  /**
   * One metric of the list: {@code invalidReason} is null while it is valid; {@code cuts} names its cut entries
   * (#2191), read from the definition its row compiled, as its title.
   */
  public record MetricSummary(String name, String title, String entity, String scope, String status,
                              String invalidReason, boolean materialized, List<String> cuts) {}

  /**
   * One metric's numbers: the definition and {@code definitionVersion} are those of the compilation the rows were read
   * from; {@code dataAsOf} is what the oldest source of its entity's rows attests ({@code ScopeFreshness}, #2343), null
   * when there is none, and for a materialised metric the {@code as_of} of the generation served.
   * {@code dataAsOfHeldBy} (#2400) names the source holding it, for a caller who may read that source
   * ({@link HeldByNames}); absent otherwise. {@code materialization} is that metric's state ({@link Availability#said}),
   * absent for a live metric.
   */
  public record MetricResponse(String name, String title, Map<String, Object> definition, List<String> columns,
                               List<Map<String, Object>> rows, boolean truncated, String dataAsOf,
                               @JsonInclude(JsonInclude.Include.NON_NULL) DataAsOfHeldBy dataAsOfHeldBy,
                               int definitionVersion,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> materialization,
                               @JsonInclude(JsonInclude.Include.NON_NULL)
                               List<MetricDistributions.Distribution> distributions,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Boolean distributionTruncated,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> display) {}

  /** The metrics of the held scopes, valid or not. */
  @GET
  public List<MetricSummary> list() {
    return store.list(RequireTenant.current(), ScopeGrants.granted()).stream()
        .map(l -> new MetricSummary(l.metric().name(), l.title(), l.metric().entity(), l.metric().scope(),
            l.metric().status(), l.metric().invalidReason(), l.metric().materialize(), cuts(l)))
        .toList();
  }

  @GET
  @Path("/{name}")
  public Response get(@PathParam("name") String name, @Context UriInfo uri) {
    ApiErrors.checkOrBadRequest(() -> MetricManifestParser.metricName(name, "name"));
    long tenant = RequireTenant.current();
    Optional<StoredMetric> found = store.find(tenant, name);
    Optional<Response> refused = refusal(found, name);
    if (refused.isPresent()) return refused.get();
    StoredMetric m = found.get();

    // #2191: the read plan of its cuts, from the version expected, a class selector validated against it, before any read
    Optional<MetricDistributions.Plan> plan;
    Optional<String> expected = store.definition(tenant, name, m.definitionVersion());
    if (expected.isEmpty()) return definitionGone(tenant, name, m, m.definitionVersion());
    try {
      plan = MetricDistributions.plan(StoredCitation.parse(name, expected.get()), m.definitionVersion(),
          uri.getQueryParameters());
    } catch (IllegalArgumentException e) {
      return ApiErrors.badRequest(e.getMessage());
    }

    MetricRows read;
    try {
      read = reader.read(tenant, name, ViewDataReader.MAX_ROWS, plan);
    } catch (MetricReader.VersionMoved e) {
      return changedMeanwhile(tenant, name);
    } catch (MetricReader.KeyRefused e) {
      return ApiErrors.badRequest(e.getMessage());
    } catch (MetricReader.BudgetSpent e) {
      return timedOut();
    } catch (RuntimeException e) {
      String state = Jdbc.sqlStateOf(e);
      if (QUERY_CANCELED.equals(state)) return timedOut();
      // The view went between the row and the read (invalidated or deleted meanwhile): it was gone before the read's
      // lock resolved its name. Under the lock the view stays, so any other SQLSTATE, like a view without a version, is
      // a 500; so is a version without a definition while the very same row stands (a different row is a race, a 409).
      if (MetricReader.UNDEFINED_TABLE.equals(state)) return changedMeanwhile(tenant, name);
      if (state != null && state.startsWith("22")) return notComputable(state);
      throw e;
    }
    // Compiled again between the row and the read: the scope and the status were the old version's. Answered as the
    // next get would, never with this one's rows.
    if (read.definitionVersion() != m.definitionVersion()) return changedMeanwhile(tenant, name);
    // #2156: no current generation at the version read, decided in the rows' own snapshot: owed, never an empty 200
    Optional<Availability> materialized = read.materialized();
    if (materialized.filter(Availability::computing).isPresent()) return notComputedYet(materialized.get());
    // The words of the version the rows came from: append-only, so read after the commit without a race.
    int version = read.definitionVersion();
    // the rows are the version expected (checked above): its definition is the one read before the read
    Optional<String> definition = expected;
    Shown dated;
    if (materialized.isPresent()) {
      // the generation served dates its rows: read in their snapshot, with the source its build stored (#2400)
      Availability served = materialized.get();
      dated = served.asOf() == null ? null : new Shown(served.asOf(), heldByNames.shown(tenant, served.heldBy()));
    } else {
      // The data-as-of belongs to the version served: read now, once the version and the definition hold, then checked
      // against the row again. A re-apply landing in between would date these rows with the next version's view.
      dated = freshness.shown(tenant, List.of(MetricCompiler.VIEW_PREFIX + name), new TreeMap<>()).orElse(null);
      if (store.find(tenant, name).map(StoredMetric::definitionVersion).orElse(-1) != version)
        return changedMeanwhile(tenant, name);
    }
    Map<String, Object> cited = citation(definition.get());
    Map<String, Object> shown = new LinkedHashMap<>();
    shown.put("measures", cited.get("measures"));
    // a metric without across keeps today's body: the key is absent, not empty
    if (cited.get("across") != null) shown.put("across", cited.get("across"));
    if (cited.get("overTime") != null) shown.put("overTime", cited.get("overTime"));
    if (cited.get("periods") != null) shown.put("periods", cited.get("periods"));
    if (cited.get("durations") != null) shown.put("durations", cited.get("durations"));
    UnitsManifest.Display display = units.display(tenant);
    Vocabulary written = display.moves() ? units.vocabulary(m.owner()) : Vocabulary.CATALOGUE;   // its owner's (#2542)
    return Response.ok(new MetricResponse(name, (String) cited.get("title"), shown,
        read.columns(), TemporalText.wired(read.rows()), read.truncated(), dated == null ? null : dated.at().toString(),
        dated == null ? null : dated.heldBy(), version,
        materialized.map(state -> said(tenant, state)).orElse(null),
        read.distributions().map(MetricDistributions.Distributions::partitions).orElse(null),
        read.distributions().map(MetricDistributions.Distributions::truncated).orElse(null),
        displayed(name, definition.get(), read, display, m.owner(), written))).build();
  }

  /** {@code state} as the door says it, with what the Entity left out of the result (#2720) when it left something. */
  private Map<String, Object> said(long tenant, Availability state) {
    Map<String, Object> said = state.said();
    if (state.leftOut() != null && !state.leftOut().isEmpty())
      said.put("leftOut", heldByNames.shown(tenant, state.leftOut()));
    return said;
  }

  /**
   * #2523: beside the figures as stored, what the tenant's display shows of them — each column it moves, with the unit
   * shown, and every row's figures in them, rounded once; null when it moves none. The unit of a column is the
   * citation's, in the view's order. A periods entry's window — its days, its bounds, its coverage — is no figure and
   * never moves; a unit with an offset moves only a level: a measure averaging, or taking the least or the most of, one
   * column ({@link DisplayUnits#read}).
   */
  private static Map<String, Object> displayed(String name, String definition, MetricRows read,
                                               UnitsManifest.Display display, Long owner, Vocabulary written) {
    ReadUnits units = ReadUnits.of(StoredCitation.parse(name, definition), read.columns(), owner);
    return DisplayUnits.read(read.rows(), units.moving(), units.levels(), display, written).map(shown -> {
      Map<String, Object> block = new LinkedHashMap<>();
      block.put("units", shown.units());
      block.put("rows", shown.rows());
      return block;
    }).orElse(null);
  }

  /**
   * {@code m}'s definition at {@code version} is not there: gone with its metric (deleted, or taken by a shared apply of
   * the name, so the owned version is filtered out by owner), the next get's answer. Only the very same row, same owner
   * and version, standing without its definition is a fault.
   */
  private Response definitionGone(long tenant, String name, StoredMetric m, int version) {
    Optional<StoredMetric> again = store.find(tenant, name);
    if (again.isPresent() && (!Objects.equals(again.get().owner(), m.owner())
        || again.get().definitionVersion() != m.definitionVersion()))
      return changedMeanwhile(tenant, name);
    return refusal(again, name).orElseThrow(() -> new IllegalStateException(name + " has no definition v" + version));
  }

  /** #2897: class 22, a data exception: what the rows hold, never the hub's fault, and the same on every read until they change. */
  private static Response notComputable(String state) {
    String why = NUMERIC_OUT_OF_RANGE.equals(state) ? "a figure is too large to compute" : "a value cannot be computed";
    return ApiErrors.status(422, "the metric has no result over these rows: " + why + " (SQLSTATE " + state
        + ") — correct the source, then run its connector again").build();
  }

  /** {@code 503}: the read's budget ran out, worded as a view render words it. */
  private static Response timedOut() {
    return ApiErrors.status(503, "the metric took longer than " + ViewDataReader.TIMEOUT_S
        + " s to compute — try again later").build();
  }

  /**
   * {@code 503} with {@code Retry-After}: no generation to serve yet. {@code since} is when its build was asked for,
   * absent when none is pending yet (a tenant created after the apply, before the sweep): never invented.
   */
  private static Response notComputedYet(Availability computing) {
    String why = "metric not computed yet";
    Response.ResponseBuilder refused = computing.since() == null ? ApiErrors.status(503, why)
        : ApiErrors.status(503, why, "since", computing.since().toString());
    return refused.header("Retry-After", RETRY_AFTER_S).build();
  }

  /** Why this caller may not read {@code found}, in the order that hides the next: 404, the uniform 403, 409. */
  private static Optional<Response> refusal(Optional<StoredMetric> found, String name) {
    if (found.isEmpty()) return Optional.of(notFound(name));
    StoredMetric m = found.get();
    if (!inScope(m)) return Optional.of(ApiErrors.scopeNotGranted());
    if (!"valid".equals(m.status()))
      return Optional.of(ApiErrors.conflict("metric " + name + " is invalid: " + m.invalidReason()));
    return Optional.empty();
  }

  /**
   * The metric doors' scope rule on a metric the tenant reads ({@link MetricStore#find}): the caller holds its scope, or
   * is unbound. Also what names a joined metric holding a « data as of » (#2400, {@link HeldByNames}).
   */
  static boolean inScope(StoredMetric m) {
    return ScopeGrants.allows(m.scope());
  }

  /** The metric changed while it was read: the refusal its row now earns, or a 409 asking to retry. */
  private Response changedMeanwhile(long tenant, String name) {
    return refusal(store.find(tenant, name), name)
        .orElseGet(() -> ApiErrors.conflict("metric " + name + " changed while reading; retry"));
  }

  /**
   * Drops the metric this tenant owns, its view with it; its definitions stay, they are its history. Its scope is
   * decided by the compiler on the row under the metric's lock (the uniform {@code 403}, nothing touched). A shared
   * metric read by this tenant but not its own is the same {@code 404} as none.
   */
  @DELETE
  @Path("/{name}")
  @RequiresPermission("lm_integrator")
  @DeploymentWide
  public Response delete(@PathParam("name") String name) {
    ApiErrors.checkOrBadRequest(() -> MetricManifestParser.metricName(name, "name"));
    long tenant = RequireTenant.current();
    // a ChangedMeanwhile is ChangedMeanwhileMapper's 409
    return switch (compiler.delete(tenant, name, ScopeGrants.granted().orElse(null))) {
      case MetricDelete.Absent ignored -> notFound(name);
      case MetricDelete.OutOfScope ignored -> ApiErrors.scopeNotGranted();
      case MetricDelete.Deleted deleted -> {
        // committed: the cards of the scope it left follow. Best-effort, never failing
        cardRefresher.afterMetricsChanged(List.of(name), tenant, Set.of(deleted.scope()));
        audit.record("Metric", name, "DELETE", Map.of("scope", deleted.scope()));
        yield Response.noContent().build();
      }
    };
  }

  /** {@code DELETE /api/metrics/} names no metric: the caller's malformed input, refused naming the field. */
  @DELETE
  @RequiresPermission("lm_integrator")
  @DeploymentWide
  public Response deleteWithoutName() {
    return ApiErrors.badRequest("name is required");
  }

  private static Response notFound(String name) {
    return ApiErrors.notFound("no metric named '" + name + "'");
  }

  /**
   * The names of {@code listed}'s classifications, from its citation: its cuts, then its over_time classes (#2249);
   * none without one.
   */
  private static List<String> cuts(MetricStore.ListedMetric listed) {
    if (listed.citation() == null) return List.of();
    try {
      StoredCitation citation = StoredCitation.parse(listed.metric().name(), listed.citation());
      return Stream.concat(citation.cuts().stream().map(StoredCitation.AcrossEntry::entry),
          citation.seriesClasses().stream().map(StoredCitation.OverTimeEntry::entry)).toList();
    } catch (IllegalStateException unreadable) {
      return List.of(); // a citation this hub cannot read never fails the list
    }
  }

  private static Map<String, Object> citation(String json) {
    try {
      return JSON.readValue(json, new TypeReference<>() {});
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("a stored metric citation did not parse", e);
    }
  }
}
