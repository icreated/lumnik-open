package io.lumnik.hub.export.run;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.ExportDefinitionCheck;
import io.lumnik.hub.export.ExportManifest;
import io.lumnik.hub.export.ExportManifestParser;
import io.lumnik.hub.export.ExportManifestStore.Row;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.ExportSubscription;
import io.lumnik.hub.export.MetricSource;
import io.lumnik.hub.export.destination.FileDestinationRegistry;
import io.lumnik.hub.export.format.ColumnFormatterRegistry;
import io.lumnik.hub.export.run.ExportObligations.Delivery;
import io.lumnik.hub.export.run.ExportObligations.MetricDelivery;
import io.lumnik.hub.export.run.ExportObligations.Obligation;
import io.lumnik.hub.export.run.ExportRunLedger.NewRun;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.run.RunLock;
import io.lumnik.hub.run.RunQueueClaim;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.tenant.PausedTenants;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.workflow.WorkflowRegistry;
import io.lumnik.hub.workflow.entry.EntryWriters;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Delivers what {@link ExportEntryConsumer} reserves (#2233, spec 2026-11-30 §10, §11): for each Export, the oldest
 * waiting delivery, one at a time, in the order of the facts. One attempt is one transaction on the admin datasource,
 * as the export dispatcher's: the delivery is selected {@code FOR UPDATE SKIP LOCKED}, then
 * <ol>
 *   <li>the Export's definition is read under {@code FOR SHARE} — an apply, whose upsert locks that row, and a claim
 *       are serialized: a delivery either still waits (it takes the new definition) or already has a run with the
 *       old one, never in between;</li>
 *   <li>a subscription other than the one it was reserved under (another entry, another entity, another scope, a
 *       cron), or one that no longer holds ({@link ExportSubscription}), ends it {@code Failed}/{@code definition},
 *       and the queue goes on;</li>
 *   <li>a run writing a table its entity reads leaves it waiting: the loading's header may land before its
 *       parcels;</li>
 *   <li>the Export's {@link RunLock}, a run permit shared with the scheduled runs, a {@code Running} run with trigger
 *       {@code entry} under the definition just read — straight to {@code Running}: the deliveries are its queue —
 *       and the delivery taken, all committed together, then handed to {@link ExportRunner#startClaimed}.</li>
 * </ol>
 * What a failed run does to the queue is its failure's class (#2234, {@link QueueReaction}): the document's lets the
 * queue go on, and {@code lm export retry} puts it back at the head; a destination that cannot be reached pauses the
 * queue with the delivery at its turn, tried again after the metric's backoff; one that refuses the configuration
 * suspends it until a re-apply or {@code lm export resume} ({@link ExportQueueHold}). A held queue is skipped here, the
 * other Exports go on. Woken by a reservation, the end of a run, an apply or a resume that releases a queue; a drainer
 * switched off is not woken either.
 */
@ApplicationScoped
public class ExportEntryDrainer {

    private static final Logger LOG = Logger.getLogger(ExportEntryDrainer.class);

    static final String SUBSCRIPTION_CHANGED = "the export's subscription changed while this delivery waited";

    /**
     * The next delivery to take, of any tenant (cross-tenant by design, as the export dispatcher's: every write below binds the delivery's own tenant): the oldest waiting
     * one, in the order of the facts, of an Export with no run in flight, no older delivery waiting and no queue held
     * (suspended, or paused until later), of a tenant that is not paused (#2869) — one at a time per Export, in order. Its one parameter is the {@code uuid[]} already tried this pass;
     * {@code FOR UPDATE SKIP LOCKED}: two drainers never take one delivery, and neither waits for the other.
     */
    static final String NEXT = "SELECT " + ExportObligations.COLUMNS
        + " FROM connector.export_obligation o WHERE o.status = 'Pending' AND NOT (o.id = ANY (?)) "
        + "AND NOT EXISTS (SELECT 1 FROM connector.export_obligation p WHERE p.tenant_id = o.tenant_id "
        + "AND p.export_name = o.export_name AND p.status = 'Pending' "
        + "AND (p.event_xact, p.event_id) < (o.event_xact, o.event_id)) "
        + "AND NOT EXISTS (SELECT 1 FROM connector.export_run r WHERE r.tenant_id = o.tenant_id "
        + "AND r.export_name = o.export_name AND r.status IN ('Queued', 'Running')) "
        + "AND NOT EXISTS (SELECT 1 FROM connector.export_queue_hold h WHERE h.tenant_id = o.tenant_id "
        + "AND h.export_name = o.export_name AND (h.state = 'Suspended' OR h.next_attempt_at > now())) "
        // #2485: nor of an Export a unit moved under (its claim would refuse it anyway)
        + "AND NOT EXISTS (SELECT 1 FROM connector.export_manifest m WHERE m.tenant_id = o.tenant_id "
        + "AND m.name = o.export_name AND m.unit_suspended IS NOT NULL) "
        + "AND " + PausedTenants.active("o.tenant_id") + " "
        + "ORDER BY o.event_xact, o.event_id LIMIT 1 FOR UPDATE OF o SKIP LOCKED";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ExportRunner runner;
    @Inject ExportScheduler scheduler;
    @Inject WorkflowRegistry workflows;
    @Inject EntityRegistry entities;
    @Inject EntryWriters writers;
    @Inject MetricStore metrics;
    @Inject ColumnFormatterRegistry formatters;
    @Inject FileDestinationRegistry destinations;

    private final ExportManifestParser parser = new ExportManifestParser();

    @ConfigProperty(name = "lumnik.export.entries.drain-every", defaultValue = "5s")
    volatile String every;   // volatile: the cadence test seam writes it from another thread

    /** Between the definition's share lock and the run: where an apply may race the claim (a test seam). */
    private volatile Runnable afterLock = () -> {};

    /** Test seam. A method on purpose: this bean is application-scoped, so a field set from outside lands on its proxy. */
    void afterLock(Runnable hook) {
        this.afterLock = hook;
    }

    /** Between a metric result found handled and its delivery closed: where a publication may race the close (#2243). */
    private volatile Runnable beforeClose = () -> {};

    /** Test seam, as {@link #afterLock}. */
    void beforeClose(Runnable hook) {
        this.beforeClose = hook;
    }

    /**
     * Test seam (#2234): turns {@link #wake()} on or off. The scheduler read {@code lumnik.export.entries.drain-every}
     * at startup and keeps it, so with {@code off} there it never ticks: a delivery a test sees leave came from a wake.
     */
    void cadence(String every) {
        this.every = every;
    }

    @Scheduled(every = "${lumnik.export.entries.drain-every:5s}", concurrentExecution = SKIP)
    void tick() {
        try {
            drain();
        } catch (RuntimeException e) {
            LOG.error("ExportEntryDrainer.tick() failed; the next tick retries", e);
        }
    }

    /** A delivery was reserved or a run ended: the next tick is not waited for. Several may run at once (SKIP LOCKED, permits). */
    public void wake() {
        if (!"off".equalsIgnoreCase(every.strip())) Thread.startVirtualThread(this::tick);
    }

    /** Starts as many deliveries as there are permits; each run's future, complete once its permit is back. */
    List<CompletableFuture<?>> drain() {
        Semaphore permits = scheduler.runPermits();
        Set<UUID> tried = new HashSet<>();
        List<CompletableFuture<?>> started = new ArrayList<>();
        while (permits.tryAcquire()) {
            CompletableFuture<?> worker = null;
            try {
                Optional<RunQueueClaim<Delivery>> next =
                    RunQueueClaim.next(adminDs, NEXT, tried, ExportObligations::delivery);
                if (next.isEmpty()) break;
                try (RunQueueClaim<Delivery> claim = next.get()) {
                    tried.add(claim.row().id());
                    try {
                        worker = attempt(claim, permits);
                    } catch (SQLException | RuntimeException e) {
                        // One delivery's failure is that delivery's: it stays waiting (it is in `tried`), the pass goes on.
                        LOG.warnf(e, "a delivery of export %s: its attempt failed", claim.row().exportName());
                    }
                }
                if (worker != null) started.add(worker);
            } catch (SQLException e) {
                LOG.warnf("ExportEntryDrainer could not read the deliveries: %s", e.getMessage());
                break;
            } finally {
                if (worker == null) permits.release();   // a run hands its permit back itself once it has ended
            }
        }
        return started;
    }

    /** One delivery; the run's future when one started, null when the delivery ended or still waits. */
    private CompletableFuture<?> attempt(RunQueueClaim<Delivery> claim, Semaphore permits) throws SQLException {
        return switch (claim.row()) {
            case Obligation o -> attemptEntry(claim, o, permits);
            case MetricDelivery d -> attemptMetric(claim, d, permits);
        };
    }

    /**
     * A metric's newest result (#2242, spec 2026-12-01 §6): the Export still reads that metric under that scope, and the
     * metric still holds for it (else {@code definition}); no result yet, it waits; a result already handled at this
     * address closes it, naming the run that handled it; otherwise a run starts, the retry of the run it names.
     */
    private CompletableFuture<?> attemptMetric(RunQueueClaim<Delivery> claim, MetricDelivery d, Semaphore permits)
            throws SQLException {
        Connection conn = claim.connection();
        Optional<Row> found = ExportManifestStore.lockForClaim(conn, d.tenantId(), d.exportName());
        afterLock.run();
        if (notOwed(found, d)) return dropped(claim, d);
        Row row = found.get();
        // a delivery a publication reserved is the subscription's (#2243): once the Export no longer subscribes, it ends;
        // one a person reserved is sent whether or not the Export subscribes
        if (!d.metric().equals(row.sourceMetric()) || !d.scope().equals(row.scope())
                || (d.bySubscription() && row.onMetric() == null)) {
            endMetric(claim, d, row, null, SUBSCRIPTION_CHANGED);
            return null;
        }
        JsonNode root;
        ExportManifest manifest;
        try {
            root = parser.readTree(row.yaml());
            manifest = parser.parse(root);
        } catch (IllegalArgumentException e) {
            endMetric(claim, d, row, null, e.getMessage());
            return null;
        }
        String address = destinations.addressSha256(ExportRunner.destinationTemplate(root));
        Optional<StoredMetric> metric = metrics.find(conn, d.tenantId(), d.metric());
        Set<String> columns = metric.isEmpty() ? Set.of()
            : EntityViewCompiler.columnTypesOf(conn, MetricCompiler.viewName(metric.get().name())).keySet();
        Supplier<Vocabulary> units = () -> UnitsStore.vocabulary(conn, ManifestOwner.of(d.tenantId()));   // #2541
        if (MetricSource.resolve(manifest, metric, columns, formatters, units)
                instanceof ExportDefinitionCheck.Problem problem) {
            endMetric(claim, d, row, address, problem.sentence());
            return null;
        }
        Optional<MetricReader.Generation> generation = MetricReader.currentGeneration(conn, d.tenantId(),
            metric.get().name(), metric.get().definitionVersion());
        if (generation.isEmpty()) {
            LOG.debugf("a delivery of export %s waits: metric %s has no result yet", d.exportName(), d.metric());
            return null;
        }
        Optional<ExportRunLedger.Handled> handled =
            ExportRunLedger.handled(conn, row, address, generation.get().id());
        if (handled.isPresent()) {
            beforeClose.run();
            // A result published since the read may have met this delivery still waiting, so its publication added
            // nothing: then the delivery stays, to carry it. The write lock first, so a publication after the second
            // read waits for this commit and finds nothing waiting (#2243, final review).
            ExportObligations.writeLock(conn, d.tenantId(), d.id());
            if (MetricReader.currentGeneration(conn, d.tenantId(), metric.get().name(), metric.get().definitionVersion())
                    .map(MetricReader.Generation::id).equals(Optional.of(generation.get().id())))
                ExportObligations.close(conn, d.tenantId(), d.id(), handled.get().runId());
            claim.commit();
            return null;
        }
        return start(claim, row, d.id(), metricRun(d, row, address), permits);
    }

    /** The delivery's next attempt under the definition just read (#2242); its file's time is now, when the drainer takes it. */
    private static NewRun metricRun(MetricDelivery d, Row row, String address) {
        return new NewRun(d.tenantId(), row.id(), d.exportName(), d.scope(), null, row.destinationKind(),
            AuditRecorder.sha256(row.yaml()), new RunCause.Published(d.metric()), null, Instant.now(), d.attempts() + 1,
            d.runId(), address);
    }

    /** Ends a metric delivery before any run starts — a {@code Failed}/{@code definition} run — in the claim's transaction. */
    private static void endMetric(RunQueueClaim<Delivery> claim, MetricDelivery d, Row row, String address,
                                  String reason) throws SQLException {
        failed(claim, d.tenantId(), d.id(), metricRun(d, row, address), reason);
        LOG.warnf("a delivery of export %s (metric %s) failed before it started: %s", d.exportName(), d.metric(), reason);
    }

    /**
     * Whether no Export stored now owes {@code d} (#2394): its Export was removed — and maybe applied again under its
     * name, as another Export that owes nothing of the old one's.
     */
    private static boolean notOwed(Optional<Row> found, Delivery d) {
        return found.isEmpty() || !found.get().id().equals(d.exportId());
    }

    /**
     * A delivery no Export stored now owes (#2394): the removal skipped it while this drainer held it, or it was reserved
     * by a reader of the Export before its removal. Dropped, with no run: never delivered by an Export applied again
     * under the name, nor recorded under one that is gone.
     */
    private static CompletableFuture<?> dropped(RunQueueClaim<Delivery> claim, Delivery d) throws SQLException {
        ExportObligations.drop(claim.connection(), d.tenantId(), d.id());
        claim.commit();
        LOG.infof("a delivery of export %s was dropped: the export that owed it was removed", d.exportName());
        return null;
    }

    /** An entry's document (#2233). */
    private CompletableFuture<?> attemptEntry(RunQueueClaim<Delivery> claim, Obligation o, Semaphore permits)
            throws SQLException {
        Optional<Row> found = ExportManifestStore.lockForClaim(claim.connection(), o.tenantId(), o.exportName());
        afterLock.run();
        if (notOwed(found, o)) return dropped(claim, o);
        Row row = found.get();
        if (!o.reservedUnder(row)) {
            end(claim, o, row, SUBSCRIPTION_CHANGED);
            return null;
        }
        EntityManifest entity = ExportRunner.inTenant(o.tenantId(),
            () -> entities.findReloadingIfMissing(o.tenantId(), row.entityName()));
        Optional<String> problem = ExportSubscription.problem(row.on(), row.scope(),
            ExportSubscription.workflow(workflows, o.tenantId(), o.workflow()), entity);
        if (problem.isPresent()) {
            end(claim, o, row, problem.get());
            return null;
        }
        if (writers.writing(o.tenantId(), entity)) {
            LOG.debugf("a delivery of export %s waits: a run is writing a table of entity %s", o.exportName(),
                entity.name());
            return null;
        }
        return start(claim, row, o.id(), newRun(o, row), permits);
    }

    /**
     * Starts {@code run}, taking delivery {@code deliveryId} in the claim's transaction, under the Export's run lock — or
     * nothing when the lock or the claim is another run's. Once the worker holds the lock, its end releases the permit.
     */
    private CompletableFuture<?> start(RunQueueClaim<Delivery> claim, Row row, UUID deliveryId, NewRun run,
                                       Semaphore permits) throws SQLException {
        RunLock lock = RunLock.tryAcquire(adminDs, row.id());
        if (lock == null) return null;
        boolean handedOver = false;
        try {
            if (!(ExportRunLedger.claim(claim.connection(), run, false) instanceof ExportRunLedger.Claimed claimed))
                return null;   // a run of this Export is in flight, or this fact was already delivered
            ExportObligations.take(claim.connection(), run.tenantId(), deliveryId, claimed.runId());
            claim.commit();
            ExportRunRequest request = new ExportRunRequest(run.tenantId(), row.name(), run.cause(), null,
                run.artifactTime(), run.attempt(), run.retryOf());
            CompletableFuture<?> worker;
            try {
                worker = runner.startClaimed(claimed.runId(), request, row, run.artifactTime(), lock);
            } catch (RuntimeException e) {
                // committed: the delivery is taken by a Running run no worker carries — the reaper ends it interrupted
                LOG.errorf(e, "run %s of export %s took a delivery but did not start: the reaper ends it, and the delivery "
                    + "waits again", claimed.runId(), row.name());
                throw e;
            }
            handedOver = true;
            return worker.whenComplete((_, _) -> {
                permits.release();   // after the worker has released the lock
                wake();
            });
        } finally {
            if (!handedOver) lock.close();
        }
    }

    /** A delivery ended before any run started: its {@code Failed}/{@code definition} run, in the claim's transaction. */
    private static void failed(RunQueueClaim<Delivery> claim, long tenant, UUID deliveryId, NewRun run, String reason)
            throws SQLException {
        UUID failed = ExportRunLedger.insertFailed(claim.connection(), run, ExportFailureCode.DEFINITION, reason);
        ExportObligations.take(claim.connection(), tenant, deliveryId, failed);
        claim.commit();
    }

    /**
     * The delivery's next attempt under the definition just read: the subscription it was reserved under is the one the
     * delivery names (the drainer starts a run only when they are equal).
     */
    private static NewRun newRun(Obligation o, Row row) {
        return new NewRun(o.tenantId(), row.id(), o.exportName(), o.scope(), o.entityName(), row.destinationKind(),
            AuditRecorder.sha256(row.yaml()), o.cause(), null, o.observedAt(), o.attempts() + 1, o.runId(), null);
    }

    /** Ends the delivery before any run starts — a {@code Failed}/{@code definition} run — in the claim's transaction. */
    private static void end(RunQueueClaim<Delivery> claim, Obligation o, Row row, String reason)
            throws SQLException {
        failed(claim, o.tenantId(), o.id(), newRun(o, row), reason);
        LOG.warnf("a delivery of export %s (%s #%d) failed before it started: %s", o.exportName(),
            ArtifactName.shown(o.docKey()), o.entrySeq(), reason);
    }
}
