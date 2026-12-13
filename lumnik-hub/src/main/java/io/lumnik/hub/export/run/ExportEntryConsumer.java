package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.event.DeadLetterReplayer;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.consumer.BatchProcessor;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.export.ExportManifest;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.ExportSubscription;
import io.lumnik.hub.export.run.ExportObligations.Obligation;
import io.lumnik.hub.export.run.ExportObligations.Subscriber;
import io.lumnik.hub.export.run.ExportRunLedger.NewRun;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Outbox consumer {@code export-entries} (#2233, spec 2026-11-30 §10): each {@code workflow.entered.*} fact reserves
 * one delivery per Export subscribed to that entry — a row of {@code connector.export_obligation}, never a run, since
 * an Export has at most one run in flight and ten trucks may enter in one ingestion. The {@link ExportEntryDrainer}
 * delivers them, one at a time per Export, in the order of their facts.
 *
 * <p>A fact is owed when its event comes after the Export's apply in the order every consumer reads,
 * {@code (xact_id, id)}: the apply's transaction id is the boundary, never a clock. The subscription is checked when it
 * is reserved; one that no longer holds is a {@code Failed}/{@code definition} run at once, so it shows in
 * {@code lm export runs} and {@code lm export retry} covers it. One Export's failure is the dead letter
 * {@code export:<name>}, and the others go on; a replay reserves nothing more.
 */
@ApplicationScoped
public class ExportEntryConsumer implements DeadLetterReplayer {

    public static final String CONSUMER_NAME = "export-entries";
    public static final String TARGET_PREFIX = "export:";
    private static final Logger LOG = Logger.getLogger(ExportEntryConsumer.class);

    @Inject OutboxSweeper sweeper;
    @Inject EventDeadLetters deadLetters;
    @Inject WorkflowRegistry workflows;
    @Inject EntityRegistry entities;
    @Inject ExportEntryDrainer drainer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Before each subscriber's reservation: where an Export may be removed after the subscribers were read (a test seam). */
    private volatile Consumer<Subscriber> beforeReserve = s -> {};

    /** Test seam. A method on purpose: this bean is application-scoped, so a field set from outside lands on its proxy. */
    void beforeReserve(Consumer<Subscriber> hook) {
        this.beforeReserve = hook;
    }

    /** One {@code workflow.entered} fact, as {@code EntryEvaluator.emit} wrote it. */
    record Fact(long tenant, long eventId, long eventXact, String workflow, String entry, String docKey,
                long entrySeq, Instant observedAt) {

        static Fact of(EventOutboxRow row) {
            Map<String, Object> p = row.getPayload();
            return new Fact(row.getTenantId(), row.getId(), row.getXactId(), (String) p.get("workflow"),
                (String) p.get("entry"), (String) p.get("doc_key"), ((Number) p.get("entry_seq")).longValue(),
                Instant.parse((String) p.get("observed_at")));
        }

        RunCause.Entered cause() {
            return new RunCause.Entered(eventId, docKey, entrySeq, observedAt);
        }
    }

    @Scheduled(every = "${lumnik.export.entries.every:5s}", concurrentExecution = SKIP)
    void tick() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER_NAME, 100, this::batchProcessor));
    }

    /**
     * One batch; the drainer is woken once it has committed, when it reserved anything. A batch reads each tenant's
     * subscribers of an entry, each Workflow and each entity once, however many facts it carries.
     */
    BatchProcessor batchProcessor() {
        Lookups lookups = new Lookups();
        return new BatchProcessor() {
            private boolean reserved;

            @Override
            public boolean wants(EventOutboxRow row) {
                return isEntry(row);
            }

            @Override
            public void accept(EventOutboxRow row) {
                if (!wants(row)) return;
                Fact fact = Fact.of(row);
                for (Subscriber s : lookups.subscribers(fact)) {
                    try {
                        reserved |= reserve(fact, s, lookups);
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "export '%s' failed on event %d — kept as a dead letter", s.name(), row.getId());
                        deadLetters.record(CONSUMER_NAME, row.getId(), TARGET_PREFIX + s.name(), e);
                    }
                }
            }

            @Override
            public void afterCommit() {
                if (reserved) drainer.wake();
            }
        };
    }

    private static boolean isEntry(EventOutboxRow row) {
        return row.getEventType() != null && row.getEventType().startsWith(WorkflowManifestParser.ENTERED_PREFIX)
            && row.getXactId() != null;
    }

    /** What one batch reads once: subscribers by tenant and entry, Workflows by tenant, entities by tenant. */
    private final class Lookups {
        private final Map<String, List<Subscriber>> subscribers = new HashMap<>();
        private final Map<String, Optional<WorkflowGraph>> workflows = new HashMap<>();
        private final Map<String, Optional<EntityManifest>> entities = new HashMap<>();

        List<Subscriber> subscribers(Fact fact) {
            return subscribers.computeIfAbsent(fact.tenant() + "|" + fact.workflow() + "|" + fact.entry(),
                k -> Jdbc.transaction(adminDs, "ExportEntryConsumer.subscribers", c -> {
                    return ExportObligations.subscribers(c, fact.tenant(), fact.workflow(), fact.entry());
                }));
        }

        Optional<WorkflowGraph> workflow(long tenant, String name) {
            return workflows.computeIfAbsent(tenant + "|" + name,
                k -> ExportSubscription.workflow(ExportEntryConsumer.this.workflows, tenant, name));
        }

        EntityManifest entity(long tenant, String name) {
            return entities.computeIfAbsent(tenant + "|" + name, k -> Optional.ofNullable(ExportRunner.inTenant(tenant,
                () -> ExportEntryConsumer.this.entities.findReloadingIfMissing(tenant, name)))).orElse(null);
        }
    }

    /**
     * Reserves {@code fact}'s delivery for {@code s}; true when it now waits to be delivered. A fact at or before the
     * Export's apply is not owed. A subscription that no longer holds ends the delivery at once, as a failed run. An
     * Export removed since the subscribers were read owes nothing and gets nothing written, not even a failed run
     * (#2394): its stored id is asked under the share lock a removal waits on.
     */
    private boolean reserve(Fact fact, Subscriber s, Lookups lookups) {
        beforeReserve.accept(s);
        if (fact.eventXact() <= s.onXact()) return false;
        Optional<String> problem = ExportSubscription.problem(new ExportManifest.On(fact.workflow(), fact.entry()),
            s.scope(), lookups.workflow(fact.tenant(), fact.workflow()), lookups.entity(fact.tenant(), s.entityName()));
        return Jdbc.transaction(adminDs, "ExportEntryConsumer.reserve", c -> {
            // the Export read with the subscribers is still the one stored (#2394): else nothing is owed, nor written
            if (!ExportManifestStore.lockId(c, fact.tenant(), s.name()).equals(Optional.of(s.exportId()))) return false;
            Optional<UUID> id = ExportObligations.reserve(c, new Obligation(null, fact.tenant(), s.name(),
                fact.eventId(), fact.eventXact(), fact.docKey(), fact.entrySeq(), fact.observedAt(), fact.workflow(),
                fact.entry(), s.entityName(), s.scope(), 0, null, s.exportId()));
            if (id.isEmpty()) return false;
            if (problem.isEmpty()) return true;
            UUID run = ExportRunLedger.insertFailed(c, new NewRun(fact.tenant(), s.exportId(), s.name(), s.scope(),
                    s.entityName(), s.destinationKind(), AuditRecorder.sha256(s.yaml()), fact.cause(), null,
                    fact.observedAt(), 1, null, null),
                ExportFailureCode.DEFINITION, problem.get());
            ExportObligations.take(c, fact.tenant(), id.get(), run);
            return false;
        });
    }

    @Override
    public String consumer() {
        return CONSUMER_NAME;
    }

    /** Reserves the fact again for the Export the letter names, or for all of them; safe to repeat. */
    @Override
    public void replay(EventOutboxRow event, String targetKey) {
        if (!isEntry(event)) return;
        Fact fact = Fact.of(event);
        String name = targetKey.startsWith(TARGET_PREFIX) ? targetKey.substring(TARGET_PREFIX.length()) : null;
        Lookups lookups = new Lookups();
        List<Subscriber> subscribers = lookups.subscribers(fact).stream()
            .filter(s -> name == null || s.name().equals(name)).toList();
        if (name != null && subscribers.isEmpty())
            throw new IllegalStateException("export '" + name + "' no longer subscribes to this entry");
        boolean reserved = false;
        for (Subscriber s : subscribers) reserved |= reserve(fact, s, lookups);
        if (reserved) drainer.wake();
    }
}
