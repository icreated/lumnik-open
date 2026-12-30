package io.lumnik.hub.export;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.run.ExportEntryDrainer;
import io.lumnik.hub.export.run.ExportObligations;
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
import jakarta.ws.rs.DELETE;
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
 * Scope- and tenant-bound reads over the export manifest store, and its removal ({@link #remove}). The reads carry
 * @Transactional even though they only read: SET LOCAL app.current_tenant is transaction-scoped
 * (TenantConnectionInterceptor fires it once per JTA transaction), so a read without one sees an
 * empty GUC, the RLS policy's NULLIF(...)::bigint guard turns that into NULL, and
 * tenant_id = NULL matches nothing — the exact defect SecretResourceRlsIT exists to catch for
 * platform.secret. Omitting @Transactional here would reproduce it for exports.
 */
@CallerBound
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
    @Inject AuditRecorder audit;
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
                         // #2697: true when that wait ends on its own; absent when a person must end it
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean waitingPasses,
                         @JsonInclude(JsonInclude.Include.NON_NULL) ExportQueueHold.Hold queue,
                         // #2485: why a unit moved under it; it runs again once applied again
                         @JsonInclude(JsonInclude.Include.NON_NULL) String unitSuspended,
                         // #2697: how its last run ended; absent when it never ran to an end
                         @JsonInclude(JsonInclude.Include.NON_NULL) ExportRunLedger.LastRun lastRun,
                         // #2843: the documents that failed and were not delivered since; absent when there are none
                         @JsonInclude(JsonInclude.Include.NON_NULL) Integer undelivered) {}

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
        Map<String, Integer> undelivered = exports.stream().anyMatch(e -> e.on() != null)   // an entry's documents only
            ? store.undeliveredByExport(tenant) : Map.of();
        Map<String, Boolean> writing = new HashMap<>();   // several Exports may read one entity
        Map<String, MetricNow> metricsNow = new HashMap<>();   // several Exports may read one metric
        Map<String, ExportRunLedger.LastRun> lastRuns = exports.isEmpty() ? Map.of() : ledger.lastEnded(tenant);
        return Response.ok(exports.stream()
            .map(e -> listed(tenant, e, enabled, graphs, holds, pending, writing, metricsNow,
                lastRuns.get(e.name()), undelivered.get(e.name()))).toList()).build();
    }

    private Listed listed(long tenant, ExportManifestStore.Summary e, Map<String, Boolean> enabled,
                          Map<String, Optional<WorkflowGraph>> graphs, Map<String, ExportQueueHold.Hold> holds,
                          Map<String, Integer> pending, Map<String, Boolean> writing,
                          Map<String, MetricNow> metricsNow, ExportRunLedger.LastRun last, Integer undelivered) {
        if (e.onMetric() != null) {
            Wait wait = metricWaiting(tenant, e, metricsNow);
            return new Listed(e.name(), e.scope(), null, e.sourceMetric(), null, e.destinationKind(), null,
                "newest result of " + e.onMetric(), wait.why(), wait.passes(), holds.get(e.name()), e.unitSuspended(),
                last, undelivered);
        }
        ExportManifest.On on = e.on();
        if (on == null)
            return new Listed(e.name(), e.scope(), e.entityName(), e.sourceMetric(), e.sourceDecisions(),
                e.destinationKind(), e.schedule(), null, null, null, holds.get(e.name()), e.unitSuspended(), last,
                undelivered);
        EntityManifest entity = entities.findReloadingIfMissing(tenant, e.entityName());
        Wait wait = Wait.until(ExportSubscription.waiting(on, e.scope(),
                graphs.computeIfAbsent(on.workflow(), name -> ExportSubscription.workflow(workflows, tenant, name)),
                enabled.getOrDefault(on.workflow(), false), entity));
        ExportQueueHold.Hold held = holds.get(e.name());
        // Deliveries that wait behind a connector run say so (#2234): the loading's parcels may still be landing. A held
        // queue says why it waits instead.
        if (wait == Wait.NONE && held == null && entity != null && pending.getOrDefault(e.name(), 0) > 0
                && writing.computeIfAbsent(entity.name(), name -> writers.writing(tenant, entity)))
            wait = Wait.passing("a run is writing a table of entity " + entity.name());
        return new Listed(e.name(), e.scope(), e.entityName(), null, null, e.destinationKind(), e.schedule(), on.label(),
            wait.why(), wait.passes(), held, e.unitSuspended(), last, undelivered);
    }

    /** Why an Export's deliveries wait, null when they do not, and whether that ends with nobody's hand (#2697). */
    private record Wait(String why, Boolean passes) {

        static final Wait NONE = new Wait(null, null);

        /** One a person ends: a subscription that cannot fire. */
        static Wait until(Optional<String> fixed) {
            return fixed.map(why -> new Wait(why, null)).orElse(NONE);
        }

        static Wait passing(String why) {
            return new Wait(why, true);
        }
    }

    /** A metric as the list reads it once per request: as stored, its view's columns, and whether a result is current. */
    private record MetricNow(Optional<MetricStore.StoredMetric> metric, Set<String> columns, boolean computed) {}

    /**
     * Why a publication of the metric cannot be delivered to this Export now (#2243): the metric as it is now, against
     * the Export's stored definition.
     */
    private Wait metricWaiting(long tenant, ExportManifestStore.Summary e, Map<String, MetricNow> metricsNow) {
        Optional<ExportManifestStore.Row> row = store.find(tenant, e.name());
        if (row.isEmpty()) return Wait.NONE;
        ExportManifest manifest;
        try {
            manifest = parser.parse(row.get().yaml());
        } catch (IllegalArgumentException bad) {
            return Wait.until(Optional.of("its stored manifest no longer reads: " + bad.getMessage()));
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
        Optional<String> gap = MetricSource.waiting(manifest, now.metric(), now.columns(), true);
        if (gap.isPresent() || now.computed()) return Wait.until(gap);
        return MetricSource.waiting(manifest, now.metric(), now.columns(), false).map(Wait::passing).orElse(Wait.NONE);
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
        return ledger.deliveryState(row, id)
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
            // #2485: a unit moved under it — a resume acknowledges no new contract, its re-apply does
            if (row.unitSuspended() != null)
                return ApiErrors.conflict(ExportUnitFit.sentence(row.name(), row.unitSuspended()));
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

    /**
     * {@code lm export rm} (#2394): removes the Export — its definition, and with it its schedule or its subscription —
     * its deliveries still waiting and its held queue, in one transaction. Its runs stay in the table, with their
     * receipts, for an audit; no door serves them again. An Export applied again under the name is a new Export, by id:
     * it starts with no history, and nothing the removed one delivered counts against it.
     * Judged as every Export door, on the row as stored: 404, then the scope's 403 — before any lock, so a caller
     * without the scope never holds the Export's row. Then the row is locked and judged again, since it may have changed
     * meanwhile: removed and applied again (another id: its scope first — the uniform 403 when the caller does not hold
     * it, else a 409 to remove it again), or applied again in another scope (same id: the 403). A run in flight refuses
     * it (409): the row is locked before the runs are asked, and every claim asks that row under a share lock first, so
     * no run starts between the answer and the delete. On the admin datasource, as the deliveries' own writers (the app
     * role has no DELETE on them): every statement binds the tenant.
     */
    @DELETE
    @Path("/{name}")
    public Response remove(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Object outcome = Jdbc.transaction(adminDs, "ExportRegistryResource.remove", (Jdbc.TxFunction<Object>) c -> {
            Optional<ExportManifestStore.Row> found = ExportManifestStore.read(c, tenant, name);
            if (found.isEmpty()) return ApiErrors.notFound("no export named '" + name + "'");
            ExportManifestStore.Row row = found.get();
            if (!ScopeGrants.allows(row.scope())) return ApiErrors.scopeNotGranted();
            Optional<ExportManifestStore.Row> locked = ExportManifestStore.lockForRemoval(c, tenant, name);
            // the row this statement waited on was deleted: whether the name was applied again is the next one's to see
            if (locked.isEmpty()) locked = ExportManifestStore.read(c, tenant, name);
            if (locked.isEmpty()) return ApiErrors.notFound("no export named '" + name + "'");
            ExportManifestStore.Row held = locked.get();
            // judged again on the row now there: a re-apply may change the scope, keeping the id or not — a caller who
            // does not hold the new one learns nothing of it but the uniform 403
            if (!ScopeGrants.allows(held.scope())) return ApiErrors.scopeNotGranted();
            if (!held.id().equals(row.id()))
                return ApiErrors.conflict("export '" + row.name() + "' changed while it was being removed: remove it again");
            Optional<UUID> inFlight = ExportRunLedger.runInFlight(c, tenant, held.name());
            if (inFlight.isPresent())
                return ApiErrors.conflict("export '" + held.name() + "' has a run in flight: wait for it to end, then "
                    + "remove it", "runId", inFlight.get());
            ExportObligations.dropWaiting(c, tenant, held.name());
            ExportQueueHold.release(c, tenant, held.name());
            ExportManifestStore.delete(c, tenant, held.id());
            return held;
        });
        if (outcome instanceof Response refused) return refused;
        ExportManifestStore.Row removed = (ExportManifestStore.Row) outcome;
        audit.record("Export", removed.name(), "DELETE", Map.of(
            "scope", removed.scope(),
            "manifest_sha256", AuditRecorder.sha256(removed.yaml())));
        return Response.noContent().build();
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
