package io.lumnik.hub.export;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.run.ExportEntryDrainer;
import io.lumnik.hub.export.run.ExportRunLedger;
import io.lumnik.hub.export.run.ExportQueueHold;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifestStore;
import io.lumnik.hub.workflow.WorkflowRegistry;
import io.lumnik.hub.workflow.entry.EntryWriters;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.Set;

/**
 * Scope- and tenant-bound reads over the export manifest store. Both methods carry
 * @Transactional even though they only read: SET LOCAL app.current_tenant is transaction-scoped
 * (TenantConnectionInterceptor fires it once per JTA transaction), so a read without one sees an
 * empty GUC, the RLS policy's NULLIF(...)::bigint guard turns that into NULL, and
 * tenant_id = NULL matches nothing — the exact defect SecretResourceRlsIT exists to catch for
 * platform.secret. Omitting @Transactional here would reproduce it for exports.
 */
@Path("/api/exports")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class ExportRegistryResource {

    @Inject ExportManifestStore store;
    @Inject WorkflowRegistry workflows;
    @Inject WorkflowManifestStore workflowStore;
    @Inject EntityRegistry entities;
    @Inject ExportEntryDrainer drainer;
    @Inject EntryWriters writers;
    @Inject ExportRunLedger ledger;
    @Inject MetricStore metrics;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final ExportManifestParser parser = new ExportManifestParser();

    /**
     * One Export as {@code lm export list} shows it. {@code on} is its subscription ({@code loading/ready-to-ship}) and
     * {@code waiting} why it cannot fire, computed at read (#2233): a delivery never stops leaving without a word.
     * Both are null for a cron or a hand-run Export. {@code processes} are an Export of decisions' (#2294), absent for any
     * other source.
     */
    public record Listed(String name, String scope, String entityName,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String metric,
                         @JsonInclude(JsonInclude.Include.NON_NULL) List<String> processes,
                         String destinationKind, String schedule,
                         String on, String waiting,
                         @JsonInclude(JsonInclude.Include.NON_NULL) ExportQueueHold.Hold queue) {}

    @GET
    @Transactional
    public Response list() {
        long tenant = RequireTenant.current();
        Set<String> granted = ScopeGrants.granted().orElse(null);
        List<ExportManifestStore.Summary> exports = store.list(tenant, granted);
        Map<String, Boolean> enabled = new HashMap<>();
        if (exports.stream().anyMatch(e -> e.on() != null))
            workflowStore.listByTenant(tenant).forEach(w -> enabled.put(w.name(), w.enabled()));
        Map<String, Optional<WorkflowGraph>> graphs = new HashMap<>();   // several Exports may share a Workflow
        // only deliveries have a queue (#2234): an entry's, or a metric's (#2242)
        boolean entries = exports.stream().anyMatch(e -> e.on() != null || e.sourceMetric() != null);
        Map<String, ExportQueueHold.Hold> holds = entries ? store.holds(tenant) : Map.of();
        Map<String, Integer> pending = entries ? store.pendingByExport(tenant) : Map.of();
        Map<String, Boolean> writing = new HashMap<>();   // several Exports may read one entity
        Map<String, MetricNow> metricsNow = new HashMap<>();   // several Exports may read one metric
        return Response.ok(exports.stream()
            .map(e -> listed(tenant, e, enabled, graphs, holds, pending, writing, metricsNow)).toList()).build();
    }

    private Listed listed(long tenant, ExportManifestStore.Summary e, Map<String, Boolean> enabled,
                          Map<String, Optional<WorkflowGraph>> graphs, Map<String, ExportQueueHold.Hold> holds,
                          Map<String, Integer> pending, Map<String, Boolean> writing,
                          Map<String, MetricNow> metricsNow) {
        if (e.onMetric() != null)
            return new Listed(e.name(), e.scope(), null, e.sourceMetric(), null, e.destinationKind(), null,
                "newest result of " + e.onMetric(), metricWaiting(tenant, e, metricsNow).orElse(null), holds.get(e.name()));
        ExportManifest.On on = e.on();
        if (on == null)
            return new Listed(e.name(), e.scope(), e.entityName(), e.sourceMetric(), e.sourceDecisions(),
                e.destinationKind(), e.schedule(), null, null, holds.get(e.name()));
        EntityManifest entity = entities.findReloadingIfMissing(tenant, e.entityName());
        String waiting = ExportSubscription.waiting(on, e.scope(),
                graphs.computeIfAbsent(on.workflow(), name -> ExportSubscription.workflow(workflows, tenant, name)),
                enabled.getOrDefault(on.workflow(), false), entity)
            .orElse(null);
        ExportQueueHold.Hold held = holds.get(e.name());
        // Deliveries that wait behind a connector run say so (#2234): the loading's parcels may still be landing. A held
        // queue says why it waits instead.
        if (waiting == null && held == null && entity != null && pending.getOrDefault(e.name(), 0) > 0
                && writing.computeIfAbsent(entity.name(), name -> writers.writing(tenant, entity)))
            waiting = "a run is writing a table of entity " + entity.name();
        return new Listed(e.name(), e.scope(), e.entityName(), null, null, e.destinationKind(), e.schedule(), on.label(),
            waiting, held);
    }

    /** A metric as the list reads it once per request: as stored, its view's columns, and whether a result is current. */
    private record MetricNow(Optional<MetricStore.StoredMetric> metric, Set<String> columns, boolean computed) {}

    /**
     * Why a publication of the metric cannot be delivered to this Export now (#2243): the metric as it is now, against
     * the Export's stored definition.
     */
    private Optional<String> metricWaiting(long tenant, ExportManifestStore.Summary e, Map<String, MetricNow> metricsNow) {
        Optional<ExportManifestStore.Row> row = store.find(tenant, e.name());
        if (row.isEmpty()) return Optional.empty();
        ExportManifest manifest;
        try {
            manifest = parser.parse(row.get().yaml());
        } catch (IllegalArgumentException bad) {
            return Optional.of("its stored manifest no longer reads: " + bad.getMessage());
        }
        MetricNow now = metricsNow.computeIfAbsent(e.sourceMetric(), name -> Jdbc.transaction(adminDs,
            "ExportRegistryResource.metricNow", (Jdbc.TxFunction<MetricNow>) c -> {
                Optional<MetricStore.StoredMetric> metric = metrics.find(c, tenant, name);
                if (metric.isEmpty()) return new MetricNow(metric, Set.of(), false);
                MetricStore.StoredMetric m = metric.get();
                return new MetricNow(metric,
                    Set.copyOf(EntityViewCompiler.columnTypesOf(c, MetricCompiler.viewName(m.name())).keySet()),
                    MetricReader.currentGeneration(c, tenant, m.name(), m.definitionVersion()).isPresent());
            }));
        return MetricSource.waiting(manifest, now.metric(), now.columns(), now.computed());
    }

    /**
     * One delivery of an Export of a metric (#2242): what a hand run's {@code --wait} follows, from its reservation to
     * the run that took it — or, {@code Closed}, the run that had already handled its result at this address.
     */
    @GET
    @Path("/{name}/deliveries/{id}")
    @Transactional
    public Response delivery(@PathParam("name") String name, @PathParam("id") String rawId) {
        long tenant = RequireTenant.current();
        Object authorized = ExportRunResource.authorize(store, tenant, name);
        if (!(authorized instanceof ExportManifestStore.Row row)) return (Response) authorized;
        UUID id = ApiErrors.uuidOrRefuse(rawId);
        return ledger.deliveryState(tenant, row.name(), id)
            .map(d -> Response.ok(d).build())
            .orElseGet(() -> ApiErrors.notFound("no delivery " + id + " of export '" + row.name() + "'"));
    }

    /**
     * {@code lm export resume} (#2234, spec 2026-11-30 §10): releases a paused or suspended queue, and its head is tried
     * at once. One short transaction authorizes and releases; the drainer is woken only once it has committed, so its
     * next read no longer sees the hold.
     */
    @POST
    @Path("/{name}/resume")
    public Response resume(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Object outcome = QuarkusTransaction.requiringNew().call(() -> {
            Object authorized = ExportRunResource.authorize(store, tenant, name);
            if (!(authorized instanceof ExportManifestStore.Row row)) return authorized;
            Optional<ExportQueueHold.Released> released = store.release(tenant, row.name());
            if (released.isEmpty())
                return ApiErrors.conflict("export '" + row.name() + "' is not paused or suspended: nothing to resume");
            return released.get();
        });
        if (outcome instanceof Response refused) return refused;
        ExportQueueHold.Released released = (ExportQueueHold.Released) outcome;
        drainer.wake();
        return Response.accepted(Map.of("resumed", released.state(), "waiting", released.waiting())).build();
    }

    @GET
    @Path("/{name}")
    @Produces({MediaType.APPLICATION_JSON, "application/yaml"})
    @Transactional
    public Response get(@PathParam("name") String name) {
        Object authorized = ExportRunResource.authorize(store, RequireTenant.current(), name);
        if (!(authorized instanceof ExportManifestStore.Row row)) return (Response) authorized;
        return Response.ok(row.yaml(), "application/yaml").build();
    }
}
