package io.lumnik.hub.export.run;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.error.Throwables;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.export.DecisionSnapshotReader.DecisionSnapshot;
import io.lumnik.hub.export.DecisionSnapshotReader;
import io.lumnik.hub.export.EntitySnapshotStreamer;
import io.lumnik.hub.export.ExportDefinitionCheck;
import io.lumnik.hub.export.ExportManifest;
import io.lumnik.hub.export.ExportManifestParser;
import io.lumnik.hub.export.ExportManifestStore.Row;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.MetricSnapshotReader.MetricSnapshot;
import io.lumnik.hub.export.MetricSnapshotReader;
import io.lumnik.hub.export.MetricSource;
import io.lumnik.hub.export.SnapshotShape;
import io.lumnik.hub.export.SnapshotStats;
import io.lumnik.hub.export.destination.FileDestination;
import io.lumnik.hub.export.destination.FileDestinationCollisionException;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.FileDestinationRegistry;
import io.lumnik.hub.export.destination.PublishedArtifact;
import io.lumnik.hub.export.format.ColumnFormatterRegistry;
import io.lumnik.hub.export.run.ExportRunLedger.Claim;
import io.lumnik.hub.export.run.ExportRunLedger.Claimed;
import io.lumnik.hub.export.run.ExportRunLedger.NewRun;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.outbound.OutboundRefusedException;
import io.lumnik.hub.run.RunLock;
import io.lumnik.hub.run.RunQueueSettings;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.secret.SecretAudience;
import io.lumnik.hub.secret.SecretNotServedException;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitsStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.Arc;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.OutputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The one execution path of an export run: a manual request and a due cron slot both end here.
 * {@link #start} takes the export's RunLock, claims a {@code Running} row and hands both to a
 * virtual thread, all before any byte moves (with {@code lumnik.run-queue.enabled} the door instead
 * claims a {@code Queued} row and no lock, and the {@link ExportRunDispatcher} later does the rest); the worker re-checks the stored definition, resolves
 * the destination, streams the snapshot into it and commits or aborts, then writes exactly one
 * terminal state and only then releases the lock.
 *
 * <p>The lock is taken before the row exists (the #693 lesson): a {@code Running} row is never
 * visible with a free lock, so the reaper cannot mistake a run that is starting for a dead one.
 */
@ApplicationScoped
public class ExportRunner {

    private static final Logger LOG = Logger.getLogger(ExportRunner.class);
    private static final ObjectMapper MAPPER = Mappers.reading().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    @Inject ExportManifestStore store;
    @Inject ExportRunLedger ledger;
    @Inject EntityRegistry registry;
    @Inject EntitySnapshotStreamer streamer;
    @Inject FileDestinationRegistry destinations;
    @Inject ColumnFormatterRegistry formatters;
    @Inject AuditRecorder auditRecorder;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RunQueueSettings runQueue;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject MetricStore metrics;
    @Inject MetricSnapshotReader snapshots;
    @Inject DecisionSnapshotReader decisionReader;

    @ConfigProperty(name = "lumnik.export.snapshot.timeout-seconds", defaultValue = "1800")
    int timeoutSeconds;

    private final ExportManifestParser parser = new ExportManifestParser();
    private ExecutorService vt;

    /**
     * Between a metric's or a decisions file written and its commit: where a publication may race a transfer (a test
     * seam, #2243).
     */
    private volatile Runnable beforeCommit = () -> {};

    /** Test seam. A method on purpose: this bean is application-scoped, so a field set from outside lands on its proxy. */
    void beforeCommit(Runnable hook) {
        this.beforeCommit = hook;
    }

    @PostConstruct
    void init() {
        vt = Executors.newVirtualThreadPerTaskExecutor();
    }

    @PreDestroy
    void shutdown() {
        vt.shutdownNow();
    }

    /**
     * A start and, when it started, the worker's future — the test seam for awaiting a run, and how
     * {@link ExportScheduler} gets its run permit back (#897). It completes once the worker has
     * released the run's lock, and is already complete when nothing started.
     */
    record Launch(StartResult result, CompletableFuture<?> worker) {}

    /**
     * Claims a run synchronously on the caller's thread and returns before any byte moves. Only
     * {@link StartResult.Started} leaves a row behind; every other answer writes nothing.
     */
    public StartResult start(ExportRunRequest request) {
        return launch(request).result();
    }

    /**
     * Starts a run of exactly {@code authorized}: the manifest row a caller has already checked
     * (scope, existence) is the one claimed and executed, never a fresh read. A re-apply landing
     * between the caller's check and this call cannot swap in a definition — another scope,
     * another destination — that the caller was never authorized for; the run carries the
     * snapshot that was checked, and its manifest_sha256 says which one. With
     * {@code lumnik.run-queue.enabled} the run is queued instead of started (#952).
     */
    public StartResult start(ExportRunRequest request, Row authorized) {
        if (runQueue.enabled()) return enqueue(request, authorized);
        return launch(request, authorized).result();
    }

    /**
     * The door with {@code lumnik.run-queue.enabled} (#952, D13): one durable {@code Queued} row and nothing else — no
     * lock, no worker. {@code uq_export_run_in_flight} counts {@code Queued}, so a run already queued or running
     * answers {@code AlreadyRunning}; the dispatcher starts the row, on this replica (the door wakes it) or another.
     */
    private StartResult enqueue(ExportRunRequest request, Row row) {
        requireAuthorized(request, row);
        Instant artifactTime = request.artifactTime() != null ? request.artifactTime() : Instant.now();
        NewRun run = newRun(request, row, artifactTime);
        Claim claim = inTenant(request.tenantId(), () -> ledger.claim(run, true));
        return switch (claim) {
            case Claimed c -> new StartResult.Started(c.runId());
            case ExportRunLedger.AlreadyRunning a -> new StartResult.AlreadyRunning(a.runId());
            case ExportRunLedger.OccurrenceTaken o -> new StartResult.OccurrenceTaken();
            case ExportRunLedger.Gone g -> new StartResult.NotFound();
            case ExportRunLedger.Changed g -> new StartResult.Changed();
            case ExportRunLedger.Suspended u -> new StartResult.Suspended(u.cause());
        };
    }

    /** The scheduler's form: no caller authorized anything, so the stored row is read here. */
    Launch launch(ExportRunRequest request) {
        long tenantId = request.tenantId();
        Optional<Row> found = inTenant(tenantId, () -> store.find(tenantId, request.exportName()));
        return found.map(row -> launch(request, row)).orElseGet(() -> idle(new StartResult.NotFound()));
    }

    Launch launch(ExportRunRequest request, Row row) {
        long tenantId = request.tenantId();
        requireAuthorized(request, row);

        RunLock lock;
        try {
            lock = RunLock.tryAcquire(adminDs, row.id());
        } catch (SQLException e) {
            throw new IllegalStateException("export " + row.name() + ": could not take its run lock", e);
        }
        if (lock == null) return idle(new StartResult.AlreadyRunning(null));

        Instant artifactTime = request.artifactTime() != null ? request.artifactTime() : Instant.now();
        Claim claim;
        try {
            NewRun run = newRun(request, row, artifactTime);
            claim = inTenant(tenantId, () -> ledger.claim(run, false));
        } catch (RuntimeException e) {
            lock.close();
            throw e;
        }
        UUID runId;
        switch (claim) {
            case Claimed c -> runId = c.runId();
            case ExportRunLedger.AlreadyRunning a -> {
                return refused(lock, new StartResult.AlreadyRunning(a.runId()));
            }
            case ExportRunLedger.OccurrenceTaken o -> {
                return refused(lock, new StartResult.OccurrenceTaken());
            }
            case ExportRunLedger.Gone g -> {
                return refused(lock, new StartResult.NotFound());
            }
            case ExportRunLedger.Changed g -> {
                return refused(lock, new StartResult.Changed());
            }
            case ExportRunLedger.Suspended u -> {
                return refused(lock, new StartResult.Suspended(u.cause()));
            }
        }

        CompletableFuture<?> worker;
        try {
            worker = startClaimed(runId, request, row, artifactTime, lock);
        } catch (RuntimeException e) {
            // Executor shut down: the worker that would close the lock never starts. The row stays
            // Running with a free lock, which is exactly what the reaper collects.
            lock.close();
            throw e;
        }
        return new Launch(new StartResult.Started(runId), worker);
    }

    /**
     * The worker of a run whose row is already {@code Running} and whose lock the caller holds (#952): it
     * owns {@code lock} from here. A throw from the submit leaves the lock to the caller.
     */
    CompletableFuture<?> startClaimed(UUID runId, ExportRunRequest request, Row row, Instant artifactTime,
                                      RunLock lock) {
        return CompletableFuture.runAsync(() -> execute(runId, request, row, artifactTime, lock), vt);
    }

    private static void requireAuthorized(ExportRunRequest request, Row row) {
        if (row.tenantId() != request.tenantId() || !row.name().equals(request.exportName()))
            throw new IllegalArgumentException("export run request does not match its authorized row");
    }

    /**
     * What a run freezes at claim time, the same for a started run and a queued one. A decisions run (#2294) learns its
     * address when it reads its definition, as a metric run does: a definition that no longer reads fails the run.
     */
    private static NewRun newRun(ExportRunRequest request, Row row, Instant artifactTime) {
        return new NewRun(request.tenantId(), row.id(), row.name(), row.scope(), row.entityName(),
            row.destinationKind(), AuditRecorder.sha256(row.yaml()), request.cause(), request.actorId(),
            artifactTime, request.attempt(), request.retryOf(), null, row.sourceDecisions() != null);
    }

    /** A claim the ledger refused: nothing was written, so the lock is released at once. */
    private static Launch refused(RunLock lock, StartResult result) {
        lock.close();
        return idle(result);
    }

    private static Launch idle(StartResult result) {
        return new Launch(result, CompletableFuture.completedFuture(null));
    }

    private void execute(UUID runId, ExportRunRequest request, Row row, Instant artifactTime,
                         RunLock lock) {
        // The lock outlives the terminal write: a failing run still owns its row while it records
        // the failure, so the reaper cannot take the row from under it.
        try (lock) {
            executeLocked(runId, request, row, artifactTime, lock);
        }
    }

    private void executeLocked(UUID runId, ExportRunRequest request, Row row, Instant artifactTime, RunLock lock) {
        var requestContext = Arc.container().requestContext();
        requestContext.activate();
        try {
            Outcome outcome = deliver(runId, request, row, artifactTime, lock);
            // vt.shutdownNow() at hub shutdown reaches this worker as a real interrupt; a flagged
            // thread would poison the terminal write below and leave the row Running until the
            // reaper. Cleared for that write only and restored after, as ConnectorEngine does.
            boolean interrupted = Thread.interrupted();
            try {
                record(runId, request, row, outcome);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        } finally {
            requestContext.deactivate();
        }
    }

    /** How the delivery ended: a receipt, or a failure already classified and aborted. */
    private sealed interface Outcome {}

    /**
     * A file written; for a metric run (#2242) also the result it holds, else both null; for a decisions run (#2294)
     * the address it was written to, which its claim did not know, else null.
     */
    private record Delivered(SnapshotStats stats, PublishedArtifact artifact, Long generation, Instant computedAt,
                             String address) implements Outcome {
        Delivered(SnapshotStats stats, PublishedArtifact artifact) {
            this(stats, artifact, null, null, null);
        }
    }

    /**
     * A metric's or a decisions file (#2242, #2294) with the same bytes as the last one delivered to the same address:
     * nothing written, and its bytes not kept — only what they render. A decisions file has no generation, its time is
     * the run's artifact time, and it carries its address; a metric's address is its claim's ({@code address} null).
     */
    private record Same(Long generation, Instant computedAt, SnapshotStats stats, UUID sameAs, String address)
        implements Outcome {}

    private record Failed(ExportFailureCode code, Throwable cause) implements Outcome {}

    /** What the re-checked stored definition resolves to for this run. */
    private record Definition(ExportManifest manifest, EntityManifest entity, SnapshotShape shape,
                              Map<String, Object> cfg) {}

    /** Spec steps 3–6. Never throws: every failure comes back as a Failed, already aborted. */
    private Outcome deliver(UUID runId, ExportRunRequest request, Row row, Instant artifactTime, RunLock lock) {
        // the tenant's units (#2541), read when a definition asks, on the run's own connection: a second admin one
        // would starve the pool
        Supplier<Vocabulary> units = () -> lock.transaction("ExportRunner.units",
            c -> UnitsStore.vocabulary(c, ManifestOwner.of(request.tenantId())));
        if (request.cause() instanceof RunCause.Published published)
            return deliverMetric(runId, request, row, published, units);
        if (row.sourceDecisions() != null)
            return deliverDecisions(runId, request, row, artifactTime);
        long tenantId = request.tenantId();
        Definition definition;
        try {
            definition = define(tenantId, row, artifactTime, request.cause(), lock);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            return new Failed(classify(e, ExportFailureCode.DEFINITION), e);
        }

        FileDestination destination = null;
        // What a failure that names no cause of its own is: the transport's until the snapshot
        // read starts, the read's while it runs, the transport's again for the commit.
        ExportFailureCode otherwise = ExportFailureCode.PUBLICATION;
        try {
            // SecretRefs reads the tenant's lm secret registry, so build() runs inside the tenant — and as the export's
            // scope, which every secret it names must serve (#2015).
            boolean afterLost = inTenant(tenantId, () -> ledger.followsLost(runId));
            FileDestination built = TenantScope.get(tenantId, () -> SecretAudience.get(
                List.of(definition.manifest().scope()), () -> destination(definition.cfg(), afterLost)));
            destination = built;
            OutputStream out = built.open();

            otherwise = ExportFailureCode.GENERATION;
            SnapshotStats stats = generate(tenantId, definition, out, lock, row.unitRevision());
            // An entry promises the lot of one document: an empty file could read as a valid order, or as "cancel the
            // lot". Nothing is published; a retry after the data is fixed delivers it (#2233, spec §11).
            if (request.cause() instanceof RunCause.Entered entered && stats.rowCount() == 0)
                throw new ExportRunFailure(ExportFailureCode.EMPTY, "no row of entity " + definition.entity().name()
                    + " matches this document (" + ArtifactName.shown(entered.docKey()) + "): nothing was published");

            otherwise = ExportFailureCode.PUBLICATION;
            return new Delivered(stats, commit(runId, built, stats, afterLost));
        } catch (Exception e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            abortQuietly(destination, runId);
            return new Failed(classify(e, otherwise), e);
        } finally {
            closeQuietly(destination, runId);
        }
    }

    private FileDestination destination(Map<String, Object> cfg, boolean afterLost) {
        return afterLost ? destinations.buildAfterLost(cfg) : destinations.build(cfg);
    }

    /**
     * Publishes; after a run the hub lost (#2843), a file already under the name is that run's when it holds the very bytes
     * this one would have sent: then the delivery is confirmed, not refused. Any other file stays a collision.
     */
    static PublishedArtifact commit(UUID runId, FileDestination built, SnapshotStats stats, boolean afterLost) {
        try {
            return built.commit();
        } catch (FileDestinationCollisionException taken) {
            if (!afterLost) throw taken;
            PublishedArtifact there = built.existing(stats.byteCount(), stats.sha256Hex()).orElseThrow(() -> taken);
            LOG.infof("Export run %s: %s holds this run's bytes, published by a run the hub lost: delivered", runId,
                there.location());
            return there;
        }
    }

    /** A failed write's file withdrawn; a failure doing so is only logged — the run's own failure is the one it keeps. */
    private static void abortQuietly(FileDestination destination, UUID runId) {
        if (destination == null) return;
        try {
            destination.abort();
        } catch (RuntimeException cleanup) {
            LOG.warnf(cleanup, "Export run %s: abort after failure also failed", runId);
        }
    }

    private static void closeQuietly(FileDestination destination, UUID runId) {
        if (destination == null) return;
        try {
            destination.close();
        } catch (RuntimeException closing) {
            LOG.warnf(closing, "Export run %s: closing the destination failed", runId);
        }
    }

    /**
     * A metric's newest result (#2242, spec 2026-12-01 §6): the definition re-checked against the metric now, the
     * current generation read and rendered whole in one snapshot, then compared with the last file delivered to the same
     * destination address — the same bytes write nothing and connect to nothing; other bytes are written under the
     * result's own name. Never throws: every failure comes back as a Failed.
     */
    private Outcome deliverMetric(UUID runId, ExportRunRequest request, Row row, RunCause.Published cause,
                                  Supplier<Vocabulary> units) {
        long tenantId = request.tenantId();
        JsonNode root;
        ExportManifest manifest;
        SnapshotShape shape;
        List<String> keys;
        String address;
        StoredMetric metric;
        try {
            root = parser.readTree(row.yaml());
            manifest = parser.parse(root);
            metric = metrics.find(tenantId, cause.metric()).orElseThrow(() -> new ExportRunFailure(
                ExportFailureCode.DEFINITION, "spec.source.metric: no metric named '" + cause.metric() + "'"));
            shape = switch (MetricSource.resolve(manifest, Optional.of(metric),
                    MetricSource.viewColumns(readonlyDs, metric.name()), formatters, units)) {
                case ExportDefinitionCheck.Problem problem ->
                    throw new ExportRunFailure(ExportFailureCode.DEFINITION, problem.sentence());
                case ExportDefinitionCheck.Holds holds -> holds.shape();
            };
            keys = MetricCompiler.groupKeys(MetricManifestParser.INSTANCE.parse(metric.yaml()));
            address = destinations.addressSha256(destinationTemplate(root));
        } catch (RuntimeException e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            return new Failed(classify(e, ExportFailureCode.DEFINITION), e);
        }
        // the read: what fails here without a sentence of its own is the generation's, as in the entity path — a
        // definition fault would blame a manifest that holds
        MetricSnapshot snapshot;
        try {
            snapshot = snapshots.read(tenantId, metric.name(), metric.definitionVersion(), shape, manifest.order(), keys,
                    manifest.format())
                .orElseThrow(() -> new ExportRunFailure(ExportFailureCode.DEFINITION,
                    "metric " + metric.name() + " has no result: it was withdrawn"));
        } catch (RuntimeException e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            return new Failed(classify(e, ExportFailureCode.GENERATION), e);
        }
        return publish(runId, tenantId, row, manifest.scope(), root, snapshot.bytes(), snapshot.stats(),
            () -> ledger.lastMetricFile(row, address),
            t -> ArtifactName.resolve(t, snapshot.computedAt(), snapshot.generation()),
            sameAs -> new Same(snapshot.generation(), snapshot.computedAt(), snapshot.stats(), sameAs, null),
            artifact -> new Delivered(snapshot.stats(), artifact, snapshot.generation(), snapshot.computedAt(), null));
    }

    /**
     * The open decisions of the Export's Processes in its scope (#2294), by hand or on its cron: the definition
     * re-read, the file rendered whole from one statement, then compared with the last decisions file delivered to the
     * same address — the same bytes write nothing and connect to nothing; other bytes are written under the run's
     * artifact time, which a retry keeps. The Processes are never asked: a decision keeps the scope it was born in.
     * Never throws: every failure comes back as a Failed.
     */
    private Outcome deliverDecisions(UUID runId, ExportRunRequest request, Row row, Instant artifactTime) {
        long tenantId = request.tenantId();
        JsonNode root;
        ExportManifest manifest;
        String address;
        try {
            root = parser.readTree(row.yaml());
            manifest = parser.parse(root);
            address = destinations.addressSha256(destinationTemplate(root));
        } catch (RuntimeException e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            // the parser's refusals are sentences of ours, kept as written
            Throwable failure = e instanceof IllegalArgumentException
                ? new ExportRunFailure(ExportFailureCode.DEFINITION, e.getMessage(), e) : e;
            return new Failed(classify(failure, ExportFailureCode.DEFINITION), failure);
        }
        DecisionSnapshot snapshot;
        try {
            snapshot = decisionReader.read(tenantId, manifest.scope(), manifest.decisions(), manifest.columns(),
                manifest.format(), timeoutSeconds);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            return new Failed(classify(e, ExportFailureCode.GENERATION), e);
        }
        return publish(runId, tenantId, row, manifest.scope(), root, snapshot.bytes(), snapshot.stats(),
            () -> ledger.lastDecisionsFile(row, address),
            t -> ArtifactName.resolve(t, artifactTime),
            sameAs -> new Same(null, artifactTime, snapshot.stats(), sameAs, address),
            artifact -> new Delivered(snapshot.stats(), artifact, null, null, address));
    }

    /**
     * The tail of a metric's file and of a decisions file (#2242, #2294), held whole in {@code bytes}: compared with
     * {@code last}, the last file delivered to the same address — the same bytes write nothing and connect to nothing,
     * and end as {@code same} of that run — then written under {@code name}'s resolution of the destination, ending as
     * {@code delivered}. A failure of the comparison is the generation's, then the transport's. Never throws.
     */
    private Outcome publish(UUID runId, long tenantId, Row row, String scope, JsonNode root, byte[] bytes,
                            SnapshotStats stats, Supplier<Optional<ExportRunLedger.LastFile>> last,
                            UnaryOperator<String> name, Function<UUID, Same> same,
                            Function<PublishedArtifact, Delivered> delivered) {
        try {
            Optional<ExportRunLedger.LastFile> previous = inTenant(tenantId, last);
            if (previous.isPresent() && previous.get().sha256().equals(stats.sha256Hex()))
                return same.apply(previous.get().runId());
        } catch (RuntimeException e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            return new Failed(classify(e, ExportFailureCode.GENERATION), e);
        }

        FileDestination destination = null;
        try {
            Map<String, Object> cfg = destinationConfig(root, name);
            ArtifactName.requireFits(cfg);
            boolean afterLost = inTenant(tenantId, () -> ledger.followsLost(runId));
            FileDestination built = TenantScope.get(tenantId, () -> SecretAudience.get(
                List.of(scope), () -> destination(cfg, afterLost)));
            destination = built;
            try (OutputStream out = built.open()) {
                out.write(bytes);
            }
            beforeCommit.run();
            return delivered.apply(commit(runId, built, stats, afterLost));
        } catch (Exception e) {
            LOG.errorf(e, "Export run %s (%s) failed", runId, row.name());
            abortQuietly(destination, runId);
            return new Failed(classify(e, ExportFailureCode.PUBLICATION), e);
        } finally {
            closeQuietly(destination, runId);
        }
    }

    /**
     * Spec step 3–4: re-parse the stored definition, re-run the apply door's entity checks, and
     * resolve the destination. A definition that no longer holds is an authored ExportRunFailure.
     * An entry run (#2233) reads its document's rows only, and names its file by the encoded key — a
     * name that does not fit is that document's failure.
     */
    private Definition define(long tenantId, Row row, Instant artifactTime, RunCause cause, RunLock lock) {
        JsonNode root;
        ExportManifest manifest;
        try {
            root = parser.readTree(row.yaml());
            manifest = parser.parse(root);
        } catch (IllegalArgumentException e) {
            throw new ExportRunFailure(ExportFailureCode.DEFINITION, e.getMessage(), e);
        }
        EntityManifest entity =
            inTenant(tenantId, () -> registry.findReloadingIfMissing(tenantId, manifest.entity()));
        // its Entity's units and its tenant's (#2541), on the lock's connection; the kinds on the readonly pool: this
        // run's lock holds an admin connection already, a second one would starve the pool
        Supplier<ExportDefinitionCheck.Vocabularies> units = () -> lock.transaction("ExportRunner.units",
            c -> new ExportDefinitionCheck.Vocabularies(EntityUnits.vocabulary(c, entity),
                UnitsStore.vocabulary(c, ManifestOwner.of(tenantId))));
        SnapshotShape shape = switch (ExportDefinitionCheck.resolve(manifest, entity,
                ExportDefinitionCheck.kinds(readonlyDs, manifest, entity), formatters, units)) {
            case ExportDefinitionCheck.Problem problem ->
                throw new ExportRunFailure(ExportFailureCode.DEFINITION, problem.sentence());
            case ExportDefinitionCheck.Holds holds -> holds.shape();
        };
        Map<String, Object> cfg = destinationConfig(root, t -> ArtifactName.resolve(t, artifactTime, cause));
        if (cause instanceof RunCause.Entered entered) {
            shape = shape.bound(entered.docKey());
            ArtifactName.requireFits(cfg);
        }
        return new Definition(manifest, entity, shape, cfg);
    }

    /**
     * Spec step 5: the snapshot, on the readonly datasource under the tenant, into {@code out} — read (#2485) under its
     * Entity's shared definition lock, held to the read's end on the run lock's connection. An Entity's apply after this
     * run was claimed waits for the read, or the read sees what it did: the suspension it wrote, or a definition other
     * than the one this run resolved its columns against — a unit moved, the suspension already lifted by a re-apply of
     * the Export. Either way it delivers nothing.
     *
     * <p>#2516: a metric's apply moving the unit of a column the Entity joins is not held off: it would wait, with the
     * metric-join graph it holds, for the whole snapshot. Its figures in the new unit reach the rows only through a
     * generation of its new definition, published after the apply committed the suspension: the unit's standing is
     * read again once the snapshot is taken, so a snapshot holding them always sees it. Against {@code claimed}, the
     * unit revision of the row this run was claimed against: a suspension lifted since by a re-apply of the Export is
     * the new definition's acknowledgement, never this run's (#2516 review).
     */
    private SnapshotStats generate(long tenantId, Definition definition, OutputStream out, RunLock lock, long claimed) {
        String export = definition.manifest().name();
        return lock.transaction("ExportRunner.generate", held -> {
            boolean asRead = ExportManifestStore.entityAsRead(held, tenantId, definition.entity());   // takes the lock
            Runnable notSuspended = () -> ExportManifestStore.unitStanding(held, tenantId, export, claimed)
                .ifPresent(why -> {
                    throw new ExportRunFailure(ExportFailureCode.DEFINITION, why);
                });
            notSuspended.run();
            if (!asRead)
                throw new ExportRunFailure(ExportFailureCode.DEFINITION, "entity " + definition.entity().name()
                    + " was applied while this run started: run it again");
            return read(held, tenantId, definition, out, notSuspended);
        });
    }

    /**
     * The snapshot; {@code notSuspended} asked once the snapshot of a joined metric's result is taken (#2516). What it asks of
     * the admin pool goes through {@code held}: a second connection, while every one is held by an export, is never had.
     */
    private SnapshotStats read(Connection held, long tenantId, Definition definition, OutputStream out, Runnable notSuspended) {
        ExportManifest manifest = definition.manifest();
        return TenantScope.get(tenantId, () ->
            QuarkusTransaction.requiringNew().timeout(timeoutSeconds).call(() -> {
                try (Connection c = readonlyDs.getConnection()) {
                    // #2288: a joined metric read: whether it has a result and the rows, in one snapshot (first statement)
                    List<String> joined = EntitySnapshotStreamer.metricsRead(definition.entity(), definition.shape());
                    if (!joined.isEmpty()) Jdbc.repeatableRead(c);
                    TenantRlsScope.applyTo(c, tenantId);
                    // a joined metric with no result would leave its columns empty, said by nothing
                    Optional<String> none = EntitySnapshotStreamer.metricWithNoResult(c, tenantId, joined);
                    if (none.isPresent()) throw ExportRunFailure.joinedMetricNotComputed(
                        MetricStore.withoutResult(held, tenantId, none.get()));
                    if (!joined.isEmpty()) notSuspended.run();   // after the snapshot: a result it holds, its suspension
                    return streamer.stream(c, definition.entity(), definition.shape(),
                        manifest.order(), manifest.format(), out);
                }
            }));
    }

    /**
     * The failure code, read from the failure itself: an authored ExportRunFailure carries its
     * own; a destination's exception is a collision or a publication failure wherever it was
     * thrown (a write the destination refused mid-stream is an upload failure, not a read one);
     * a secret the export's scope may not read (#2015), or an address the hub refuses (#2002), is its definition to
     * fix; anything else is
     * {@code otherwise}, the stage it happened in.
     */
    static ExportFailureCode classify(Throwable failure, ExportFailureCode otherwise) {
        List<Throwable> chain = Throwables.causeChain(failure);
        for (Throwable t : chain)
            if (t instanceof ExportRunFailure f) return f.code();
        if (chain.stream().anyMatch(t -> t instanceof SecretNotServedException || t instanceof OutboundRefusedException))
            return ExportFailureCode.DEFINITION;
        if (chain.stream().anyMatch(FileDestinationCollisionException.class::isInstance))
            return ExportFailureCode.COLLISION;
        if (chain.stream().anyMatch(FileDestinationException.class::isInstance))
            return ExportFailureCode.PUBLICATION;
        return otherwise;
    }

    /**
     * The one terminal write, then the EGRESS audit on success. A false from the ledger means the
     * row already left Running (reaped): logged, never retried as an overwrite.
     */
    private void record(UUID runId, ExportRunRequest request, Row row, Outcome outcome) {
        long tenantId = request.tenantId();
        Instant endedAt = Instant.now();
        // a delivery's run — an entry's (#2234) or a metric's (#2242) — moves its Export's queue in the same transaction
        // as its terminal write
        RunCause delivery = switch (request.cause()) {
            case RunCause.Entered e -> e;
            case RunCause.Published p -> p;
            case RunCause.Manual m -> null;
            case RunCause.Scheduled s -> null;
        };
        Delivered delivered;
        switch (outcome) {
            case Failed failed -> {
                String reason = ExportFailureText.of(failed.cause());
                QueueReaction reaction = QueueReaction.after(failed.code(), failed.cause());
                boolean recorded = inTenant(tenantId, () -> delivery == null
                    ? ledger.fail(runId, endedAt, failed.code(), reason)
                    : ledger.fail(runId, endedAt, failed.code(), reason, new ExportRunLedger.DeliveryEnd(tenantId,
                        row.name(), delivery, AuditRecorder.sha256(row.yaml()), reaction)));
                if (!recorded) {
                    LOG.errorf("Export run %s: Failed/%s not recorded — the row is no longer Running",
                        runId, failed.code().sqlValue());
                } else if (delivery != null) {
                    switch (reaction) {
                        case PAUSE -> LOG.warnf("Export %s: %s — its queue is paused, the head is tried again later",
                            row.name(), Throwables.causeChain(failed.cause()).stream()
                                .anyMatch(ExportRunFailure.JoinedMetricNotComputed.class::isInstance)
                                ? "a metric its entity joins has no result" : "its destination cannot be reached");
                        case SUSPEND -> LOG.warnf("Export %s: its destination refuses the configuration — its queue is "
                            + "suspended until a re-apply or lm export resume", row.name());
                        case GO_ON -> { }
                    }
                }
                return;
            }
            case Same same -> {
                boolean recorded;
                try {
                    recorded = inTenant(tenantId, () -> {
                        boolean took = ledger.unchanged(runId, endedAt, same.generation(), same.computedAt(),
                            same.stats(), same.sameAs(), same.address());
                        if (took && delivery != null) store.release(tenantId, row.name());   // the queue goes on
                        return took;
                    });
                } catch (RuntimeException e) {
                    // nothing was written, but a row left Running is not acceptable either: the Delivered case's ending
                    LOG.errorf(e, "Export run %s: its file was the same as run %s's, but that could not be recorded",
                        runId, same.sameAs());
                    String reason = "the file was the same as the last one delivered, but this could not be recorded: "
                        + ExportFailureText.of(e);
                    if (!inTenant(tenantId, () -> ledger.fail(runId, Instant.now(), ExportFailureCode.INTERRUPTED,
                            reason)))
                        LOG.errorf("Export run %s: Failed/interrupted not recorded either", runId);
                    return;
                }
                if (!recorded)
                    LOG.errorf("Export run %s: Unchanged not recorded — the row is no longer Running", runId);
                return;
            }
            case Delivered d -> delivered = d;
        }
        boolean completed;
        try {
            completed = inTenant(tenantId, () -> {
                boolean took = ledger.complete(runId, endedAt, delivered.stats(), delivered.artifact(),
                    delivered.generation(), delivered.computedAt(), delivered.address());
                if (took && delivery != null) store.release(tenantId, row.name());   // the destination answered
                return took;
            });
        } catch (RuntimeException e) {
            // The artifact IS published but the receipt could not be written (the delivered-index
            // backstop, or the database going away). Neither Completed-without-receipt nor a row
            // left Running is acceptable, so fail it as interrupted — the same under-reporting,
            // "may exist" ending the reaper gives a hub that died between commit and complete.
            LOG.errorf(e, "Export run %s: published %s but could not record it", runId,
                delivered.artifact().location());
            String reason = "the artifact was published but its delivery could not be recorded: "
                + ExportFailureText.of(e);
            if (!inTenant(tenantId, () -> ledger.fail(runId, Instant.now(),
                    ExportFailureCode.INTERRUPTED, reason)))
                LOG.errorf("Export run %s: Failed/interrupted not recorded either", runId);
            return;
        }
        if (!completed) {
            LOG.errorf("Export run %s: Completed not recorded — the row is no longer Running,"
                + " though %s was published", runId, delivered.artifact().location());
            return;
        }
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("run_id", runId.toString());
        if (row.entityName() != null) changes.put("entity", row.entityName());
        if (row.sourceMetric() != null) changes.put("metric", row.sourceMetric());
        if (row.sourceDecisions() != null) changes.put("processes", row.sourceDecisions());
        if (delivered.generation() != null) changes.put("generation", delivered.generation());
        changes.put("scope", row.scope());
        changes.put("row_count", delivered.stats().rowCount());
        changes.put("byte_count", delivered.stats().byteCount());
        changes.put("sha256", delivered.stats().sha256Hex());
        changes.put("destination", delivered.artifact().kind());
        changes.put("location", delivered.artifact().location());
        auditRecorder.record(tenantId, request.actorId(), "Export", row.name(), "EGRESS", changes);
    }

    /** {@code spec.destination} as written, its name tokens unresolved: what its address is read from (#2242). */
    public static Map<String, Object> destinationTemplate(JsonNode root) {
        return MAPPER.convertValue(root.path("spec").path("destination"), MAP);
    }

    /** {@code spec.destination} as the factories read it, each artifact name resolved by {@code name}. */
    static Map<String, Object> destinationConfig(JsonNode root, UnaryOperator<String> name) {
        Map<String, Object> cfg = destinationTemplate(root);
        for (String key : ArtifactName.TEMPLATED_FIELDS) {
            if (cfg.get(key) instanceof String template)
                cfg.put(key, name.apply(template));
        }
        return cfg;
    }

    /** A short transaction on the RLS default datasource under a positive tenant. */
    static <T> T inTenant(long tenantId, Supplier<T> work) {
        return TenantScope.get(tenantId, () -> QuarkusTransaction.requiringNew().call(work::get));
    }
}
