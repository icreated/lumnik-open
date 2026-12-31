package io.lumnik.hub.workflow.entry;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.event.DeadLetterReplayer;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.event.consumer.BatchProcessor;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;
import io.lumnik.hub.workflow.WorkflowRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Outbox consumer {@code workflow-entries} (#2232, export-on-workflow-entry spec §9): each {@code data.row.changed} that
 * carries a version is evaluated for every enabled Workflow with entries on its table, in the order the consumer reads
 * events, {@code (xact_id, id)}. Its own cursor, so a slow Workflow never holds the Processes' row events. A Workflow
 * that fails is the dead letter {@code workflow:<name>} and the others go on; a replay is safe, an older event being
 * nothing for a document already read past it.
 *
 * <p>Whether a table can still see a document come back is not decided here: it must be decided with no event at all
 * ({@code EntryEpochs.reconcileWriters}).
 */
@ApplicationScoped
public class WorkflowEntryConsumer implements DeadLetterReplayer {

    static final String CONSUMER_NAME = "workflow-entries";
    static final String TARGET_PREFIX = "workflow:";
    private static final Logger LOG = Logger.getLogger(WorkflowEntryConsumer.class);

    @Inject OutboxSweeper sweeper;
    @Inject WorkflowRegistry registry;
    @Inject EntryEvaluator evaluator;
    @Inject EventDeadLetters deadLetters;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Scheduled(every = "${lumnik.workflow.entries.every:5s}", concurrentExecution = SKIP)
    void tick() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER_NAME, 100, this::batchProcessor));
    }

    /** One batch: the Workflows with entries of a tenant's table are looked up once (the registry re-parses YAML). */
    BatchProcessor batchProcessor() {
        Map<String, List<WorkflowGraph>> watching = new HashMap<>();
        return new BatchProcessor() {
            @Override
            public boolean waitsForAPausedTenant() {
                return true;
            }

            @Override
            public boolean wants(EventOutboxRow row) {
                return RowEventGate.DATA_ROW_CHANGED.equals(row.getEventType()) && row.getCarried() != null;
            }

            @Override
            public void accept(EventOutboxRow row) {
                if (!wants(row)) return;
                List<WorkflowGraph> graphs = watching.computeIfAbsent(row.getTenantId() + "|" + row.getEntity(),
                    k -> watchersOf(row.getTenantId(), row.getEntity()));
                for (WorkflowGraph g : graphs) {
                    try {
                        evaluate(row, g);
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "workflow '%s' failed on event %d — kept as a dead letter", g.name(), row.getId());
                        deadLetters.record(CONSUMER_NAME, row.getId(), TARGET_PREFIX + g.name(), e);
                    }
                }
            }
        };
    }

    private List<WorkflowGraph> watchersOf(long tenant, String table) {
        return registry.withEntries(tenant, table::equalsIgnoreCase);
    }

    private void evaluate(EventOutboxRow row, WorkflowGraph g) {
        for (EntryDef e : g.entries()) evaluator.evaluate(row.getTenantId(), g, e, row, false);
    }

    @Override
    public String consumer() {
        return CONSUMER_NAME;
    }

    /** Redoes the event for the Workflow the letter names, or for all of them; safe to repeat. */
    @Override
    public void replay(EventOutboxRow event, String targetKey) {
        if (event.getCarried() == null) return;
        String name = targetKey.startsWith(TARGET_PREFIX) ? targetKey.substring(TARGET_PREFIX.length()) : null;
        List<WorkflowGraph> graphs = watchersOf(event.getTenantId(), event.getEntity()).stream()
            .filter(g -> name == null || g.name().equals(name)).toList();
        if (graphs.isEmpty()) throw new IllegalStateException(name == null
            ? "no workflow with entries watches the table any more" : "workflow '" + name + "' has no entries any more");
        for (WorkflowGraph g : graphs) {
            evaluate(event, g);
            if (!Jdbc.transaction(adminDs, "WorkflowEntryConsumer.replay", (Jdbc.TxFunction<Boolean>) c ->
                    TableScope.carried(c, event.getTenantId(), g.scope(), g.table())))
                throw new IllegalStateException("workflow '" + g.name() + "' decides nothing: its table is not in its scope");
        }
    }
}
