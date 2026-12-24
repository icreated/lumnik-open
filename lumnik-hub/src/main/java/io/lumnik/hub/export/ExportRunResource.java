package io.lumnik.hub.export;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.export.run.ExportEntryDrainer;
import io.lumnik.hub.export.run.ExportObligations;
import io.lumnik.hub.export.run.ExportQueueHold;
import io.lumnik.hub.export.run.ExportRunDispatcher;
import io.lumnik.hub.export.run.ExportRunLedger;
import io.lumnik.hub.export.run.ExportRunLedger.RetrySeed;
import io.lumnik.hub.export.run.ExportRunRequest;
import io.lumnik.hub.export.run.ExportRunStatus;
import io.lumnik.hub.export.run.ExportRunView;
import io.lumnik.hub.export.run.ExportRunner;
import io.lumnik.hub.export.run.ExportTrigger;
import io.lumnik.hub.export.run.RunCause;
import io.lumnik.hub.export.run.StartResult;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.tenant.RequireUser;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The integrator doors over an export's managed runs: start one, list them, read one, retry a
 * failed one. Every door resolves the manifest first (404) and then its scope (403).
 *
 * <p>The two GETs carry @Transactional for the reason {@link ExportRegistryResource} spells out
 * (SET LOCAL app.current_tenant is transaction-scoped). The two POSTs deliberately do not: the
 * runner claims its row in its own requiringNew transaction and must not run inside a request
 * transaction that would hold the claim uncommitted; their own reads use a short requiringNew
 * transaction instead. Neither POST waits for the run — the worker is a virtual thread and the
 * answer is {@code 202 {"runId"}} as soon as the row is claimed.
 */
@CallerBound
@Path("/api/exports/{name}/runs")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class ExportRunResource {

    @Inject ExportManifestStore store;
    @Inject ExportRunLedger ledger;
    @Inject ExportRunner runner;
    @Inject ExportRunDispatcher dispatcher;
    @Inject ExportEntryDrainer drainer;
    @Inject MetricHandRun metricRuns;

    @POST
    public Response start(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Object checked = QuarkusTransaction.requiringNew().call(() -> authorize(store, tenant, name));
        if (checked instanceof Response refused) return refused;
        ExportManifestStore.Row row = (ExportManifestStore.Row) checked;
        // #2242: an Export of a metric reserves its current result; the drainer, its one path of execution, sends it
        if (row.sourceMetric() != null) {
            // a held queue sends nothing until it is resumed: said now, not after a --wait that never ends
            Optional<ExportQueueHold.Hold> held =
                QuarkusTransaction.requiringNew().call(() -> store.hold(tenant, row.name()));
            if (held.isPresent()) return ApiErrors.conflict(heldSentence(row.name(), held.get()));
            Object reserved = metricRuns.reserve(tenant, row, null, 0);
            if (reserved instanceof Response refused) return refused;
            drainer.wake();
            return MetricHandRun.accepted((UUID) reserved, null);
        }
        // #2233: an Export on an entry runs per document; a run by hand would have none to read or to name its file by
        if (row.on() != null)
            return ApiErrors.conflict("export '" + row.name() + "' runs when a document enters " + row.on().label()
                + ": it has no document to run by hand — lm export retry <run> redoes a failed delivery");
        // row.name(), not the path segment: the store resolves names case-insensitively, and the
        // runner requires the request to name the very row it was authorized on.
        return answer(name, started(runner.start(ExportRunRequest.manual(tenant, row.name(), RequireUser.current()),
            row)));
    }

    @GET
    @Transactional
    public Response list(@PathParam("name") String name,
                         @QueryParam("limit") @DefaultValue("50") int limit) {
        Object authorized = authorize(store, RequireTenant.current(), name);
        if (!(authorized instanceof ExportManifestStore.Row row)) return (Response) authorized;
        int capped = Math.min(Math.max(limit, 1), 200);
        return Response.ok(ledger.list(row, capped)).build();
    }

    /**
     * The deliveries of an Export on an entry still waiting (#2233), in the order they will leave: the document and
     * when it entered. Empty for any other Export.
     */
    @GET
    @Path("/pending")
    @Transactional
    public Response pending(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Object authorized = authorize(store, tenant, name);
        if (authorized instanceof Response refused) return refused;
        ExportManifestStore.Row row = (ExportManifestStore.Row) authorized;
        return Response.ok(ledger.pending(row)).build();
    }

    @GET
    @Path("/{id}")
    @Transactional
    public Response get(@PathParam("name") String name, @PathParam("id") String rawId) {
        long tenant = RequireTenant.current();
        Object authorized = authorize(store, tenant, name);
        if (!(authorized instanceof ExportManifestStore.Row row)) return (Response) authorized;
        UUID id = ApiErrors.uuidOrRefuse(rawId);
        return ledger.find(row, id)
            .map(run -> Response.ok(new RunDetail(run, store.hold(tenant, name).orElse(null))).build())
            .orElseGet(() -> ApiErrors.notFound("no run " + id + " of export '" + name + "'"));
    }

    @POST
    @Path("/{id}/retry")
    public Response retry(@PathParam("name") String name, @PathParam("id") String rawId) {
        long tenant = RequireTenant.current();
        Object checked = QuarkusTransaction.requiringNew().call(() -> {
            Object authorized = authorize(store, tenant, name);
            if (!(authorized instanceof ExportManifestStore.Row row)) return authorized;
            UUID id = ApiErrors.uuidOrRefuse(rawId);
            Optional<RetrySeed> seed = ledger.retrySeed(row, id);
            if (seed.isEmpty()) return ApiErrors.notFound("no run " + id + " of export '" + name + "'");
            if (seed.get().status() != ExportRunStatus.FAILED) {
                return ApiErrors.conflict("run " + id + " is " + seed.get().status().sqlValue()
                    + "; only a Failed run can be retried");
            }
            RetrySeed s = seed.get();
            if (s.trigger() == ExportTrigger.ENTRY) return redeliver(tenant, row, s);
            if (s.trigger() == ExportTrigger.METRIC) return redeliverMetric(tenant, row, id, s);
            // a retry reads the source its run read (#2294): an entity's run is not redone as decisions, nor the reverse
            if (s.decisions() != (row.sourceDecisions() != null))
                return ApiErrors.conflict(s.decisions()
                    ? "export '" + row.name() + "' no longer sends decisions: this run cannot be redone"
                    : "export '" + row.name() + "' now sends decisions: a run of an entity cannot be redone");
            // a run made before the Export sent a metric read an entity the Export no longer names (#2242)
            if (row.sourceMetric() != null)
                return ApiErrors.conflict("export '" + row.name() + "' now sends metric " + row.sourceMetric()
                    + ": a run of an entity cannot be redone");
            // a run made before the Export subscribed to an entry has no document to name its file or filter its rows
            if (row.on() != null)
                return ApiErrors.conflict("export '" + row.name() + "' runs when a document enters " + row.on().label()
                    + ": a run without a document cannot be redone");
            return new Retry(new ExportRunRequest(tenant, row.name(), RunCause.of(s.trigger(), s.occurrence()),
                RequireUser.current(), s.artifactTime(), s.nextAttempt(), id), row);
        });
        if (checked instanceof Response r) return r;
        if (checked instanceof MetricRequeued m) {
            drainer.wake();
            return MetricHandRun.accepted(m.delivery(), m.retryOf());
        }
        if (checked instanceof Requeued q) {
            drainer.wake();
            return Response.accepted(Map.of("eventId", q.eventId(), "status", "Pending", "retryOf", q.retryOf())).build();
        }
        Retry retry = (Retry) checked;
        return answer(name, started(runner.start(retry.request(), retry.row())));
    }

    /**
     * One run as its detail shows it (#2234, spec §12): the run's own fields, and its Export's queue while it is held —
     * paused or suspended, why, and when it tries again. A list row carries none.
     */
    record RunDetail(@JsonUnwrapped ExportRunView run,
                     @JsonInclude(JsonInclude.Include.NON_NULL) ExportQueueHold.Hold queue) {}

    /** A run the door just queued is not left to the next poll (a no-op unless {@code lumnik.run-queue.enabled}). */
    private StartResult started(StartResult result) {
        if (result instanceof StartResult.Started) dispatcher.wake();
        return result;
    }

    /** The retry of a failed run and the manifest row it was authorized on. */
    private record Retry(ExportRunRequest request, ExportManifestStore.Row row) {}

    /** A failed delivery put back at the head of its Export's queue; its next attempt will be a retry of {@code retryOf}. */
    private record Requeued(long eventId, UUID retryOf) {}

    /**
     * The retry of an entry run acts on its delivery, never beside it (#2233, spec §10): the delivery goes back to
     * waiting, the oldest of its Export's by its fact, and the drainer — its one path of execution — takes it next. No
     * run is made here. Refused while it waits, while an attempt is in flight, once delivered, and when the Export no
     * longer subscribes to that entry (a cron has no document to run it with). The Export is asked first, under the
     * share lock a removal waits on (#2394): a delivery is never put back for an Export removed since it was read.
     */
    private Object redeliver(long tenant, ExportManifestStore.Row row, RetrySeed seed) {
        switch (store.standing(row)) {
            case GONE -> { return ApiErrors.notFound("no export named '" + row.name() + "'"); }
            case CHANGED -> {
                return ApiErrors.conflict("export '" + row.name() + "' was removed and applied again: "
                    + "this run cannot be redone");
            }
            case SUSPENDED -> {   // #2485
                return ApiErrors.conflict(ExportUnitFit.sentence(row.name(),
                    store.unitSuspended(tenant, row.name()).orElseThrow()));
            }
            case STORED -> { }
        }
        Optional<ExportObligations.Obligation> found = ledger.delivery(row, seed.eventId());
        if (found.isEmpty()) return ApiErrors.notFound("no delivery of export '" + row.name() + "' for this run");
        ExportObligations.Obligation o = found.get();
        ExportRunView last = ledger.find(row, o.runId()).orElseThrow();
        switch (last.status()) {
            case QUEUED, RUNNING -> {
                return ApiErrors.conflict("the delivery of this document has an attempt in flight", "runId", last.id());
            }
            case COMPLETED, UNCHANGED -> {
                return ApiErrors.conflict("already delivered");
            }
            case FAILED -> { }
        }
        // A held queue moves for no retry (#2234): lm export resume is that gesture, for the head and for whatever
        // would wait behind it. Asked after the attempt in flight and the delivery, which no resume changes.
        Optional<ExportQueueHold.Hold> held = store.hold(tenant, row.name());
        if (held.isPresent()) return ApiErrors.conflict(heldSentence(row.name(), held.get()));
        if (!o.reservedUnder(row))
            // names nothing of the old subscription: its scope may not be the caller's
            return ApiErrors.conflict("export '" + row.name() + "' no longer subscribes as this delivery was reserved: "
                + "it cannot be redone");
        // Taken by the run read above, or it waits already (a retry earlier, or a race): requeue says which.
        if (!ledger.requeue(tenant, row.name(), seed.eventId(), o.runId()))
            return ApiErrors.conflict("the delivery of this document is already waiting in its queue");
        return new Requeued(seed.eventId(), o.runId());
    }

    /** A metric run's retry: a delivery of the current result reserved, the retry of {@code retryOf}. */
    private record MetricRequeued(UUID delivery, UUID retryOf) {}

    /**
     * The retry of a metric run (#2242) reserves a delivery of the metric's current result — maybe newer than the one
     * that failed — as the retry of that run. Refused while its queue is held (resume is that gesture), while a run is
     * in flight or a delivery waits, and when the Export no longer sends that metric.
     */
    private Object redeliverMetric(long tenant, ExportManifestStore.Row row, UUID failed, RetrySeed seed) {
        if (row.sourceMetric() == null)
            return ApiErrors.conflict("export '" + row.name() + "' no longer sends a metric: this run cannot be redone");
        if (!row.sourceMetric().equals(seed.metric()))
            return ApiErrors.conflict("export '" + row.name() + "' now sends metric " + row.sourceMetric()
                + ": a run of metric " + seed.metric() + " cannot be redone");
        Optional<ExportQueueHold.Hold> held = store.hold(tenant, row.name());
        if (held.isPresent()) return ApiErrors.conflict(heldSentence(row.name(), held.get()));
        Object reserved = metricRuns.reserve(tenant, row, failed, seed.nextAttempt() - 1);
        return reserved instanceof Response refused ? refused : new MetricRequeued((UUID) reserved, failed);
    }

    /** Why a retry waits for a resume: when a paused queue tries again by itself, or that a suspended one never will. */
    static String heldSentence(String name, ExportQueueHold.Hold hold) {
        return hold.nextAttemptAt() != null
            ? "export '" + name + "' is paused: its next attempt is at " + hold.nextAttemptAt()
                + ", or now with lm export resume " + name
            : "export '" + name + "' is suspended: lm export resume " + name + " once its destination is fixed";
    }

    /**
     * 404 for an unknown export, 403 for one outside the caller's scopes, else the manifest row
     * that was checked. The POSTs hand that very row to the runner, so the definition a run
     * executes is the one whose scope was checked here, not whatever a concurrent re-apply left.
     */
    static Object authorize(ExportManifestStore store, long tenant, String name) {
        Optional<ExportManifestStore.Row> row = store.find(tenant, name);
        if (row.isEmpty()) return ApiErrors.notFound("no export named '" + name + "'");
        if (!ScopeGrants.allows(row.get().scope())) return ApiErrors.scopeNotGranted();
        return row.get();
    }

    static Response answer(String name, StartResult result) {
        return switch (result) {
            case StartResult.Started s -> Response.accepted(Map.of("runId", s.runId())).build();
            case StartResult.AlreadyRunning a -> {
                String why = "export '" + name + "' already has a run in flight";
                yield a.runId() == null ? ApiErrors.conflict(why) : ApiErrors.conflict(why, "runId", a.runId());
            }
            case StartResult.OccurrenceTaken o -> ApiErrors.conflict("already delivered");
            case StartResult.NotFound n -> ApiErrors.notFound("no export named '" + name + "'");
            case StartResult.Changed c -> ApiErrors.conflict("export '" + name + "' changed while the run was starting: "
                + "run it again");
            case StartResult.Suspended u -> ApiErrors.conflict(ExportUnitFit.sentence(name, u.cause()));   // #2485
        };
    }
}
