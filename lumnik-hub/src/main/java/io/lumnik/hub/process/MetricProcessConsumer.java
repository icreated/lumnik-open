package io.lumnik.hub.process;

import io.lumnik.hub.tenant.PausedTenants;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.DeadLetterReplayer;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.consumer.BatchProcessor;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.metric.MetricPublishedEvent;
import io.lumnik.hub.process.ProcessManifestStore.MetricTarget;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Outbox consumer {@code process-metric} (#2212, spec §9, §13): each {@code metric.published} evaluates the tenant's
 * enabled Processes on that metric, each in a transaction of its own ({@link MetricWatchEvaluator}). Its own cursor, so a
 * slow metric never holds {@code ProcessConsumer}'s row events. A Process that fails is kept as the dead letter
 * {@code process:<name>} and the others go on; the publication stays done. The event is a signal, not the data: the
 * evaluation reads the generation available now, so an older event is a no-op and intermediate ones coalesce.
 *
 * <p>Its sweep takes the recheck obligations no door ended (spec §8): a hub that stopped after an apply's commit, a
 * recheck that failed, a metric change that published nothing.
 */
@ApplicationScoped
public class MetricProcessConsumer implements DeadLetterReplayer {

    static final String CONSUMER_NAME = "process-metric";

    /** The dead letter of a publication's metric joins (#2288), beside each Process's. */
    static final String JOINS_TARGET = "metric-joins";
    private static final Logger LOG = Logger.getLogger(MetricProcessConsumer.class);

    /** What the sweep takes at a time. */
    private static final int SWEEP_BATCH = 50;

    @Inject OutboxSweeper sweeper;
    @Inject ProcessManifestStore store;
    @Inject MetricWatchEvaluator evaluator;
    @Inject MetricJoinWatch joins;
    @Inject EventDeadLetters deadLetters;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Scheduled(every = "${lumnik.process.metric.every:5s}", concurrentExecution = SKIP)
    void tick() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER_NAME, 100, this::batchProcessor));
    }

    /**
     * The processor of one outbox batch: a publication's Processes, found by their columns, each on its own. It wants
     * the publications only: the row events around them pass without a transaction.
     */
    public BatchProcessor batchProcessor() {
        return new BatchProcessor() {
            @Override
            public boolean waitsForAPausedTenant() {
                return true;
            }

            @Override
            public boolean wants(EventOutboxRow row) {
                return MetricPublishedEvent.TYPE.equals(row.getEventType());
            }

            @Override
            public void accept(EventOutboxRow row) {
                if (!wants(row)) return;
                for (MetricTarget target : store.enabledOnMetric(row.getTenantId(), row.getEntityKey())) {
                    try {
                        evaluator.evaluate(row.getTenantId(), target.id());
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "process '%s' failed on event %d — kept as a dead letter", target.name(),
                            row.getId());
                        deadLetters.record(CONSUMER_NAME, row.getId(), ProcessConsumer.TARGET_PREFIX + target.name(), e);
                    }
                }
                // the row Processes on the Entities that join the metric (#2288)
                try {
                    joins.onPublished(row.getTenantId(), row.getEntityKey(), row.getId());
                } catch (RuntimeException e) {
                    LOG.errorf(e, "the joins of metric '%s' failed on event %d — kept as a dead letter", row.getEntityKey(),
                        row.getId());
                    deadLetters.record(CONSUMER_NAME, row.getId(), JOINS_TARGET, e);
                }
            }
        };
    }

    @Override
    public String consumer() {
        return CONSUMER_NAME;
    }

    /**
     * Redoes the event for the Process the letter names, or for all of them; safe to repeat, as an evaluation of a
     * generation already evaluated is nothing. A failure, and nothing left to evaluate, come out to the caller.
     */
    @Override
    public void replay(EventOutboxRow event, String targetKey) {
        if (!MetricPublishedEvent.TYPE.equals(event.getEventType())) return;
        if (JOINS_TARGET.equals(targetKey)) {
            joins.onPublished(event.getTenantId(), event.getEntityKey(), event.getId());
            return;
        }
        String name = targetKey.startsWith(ProcessConsumer.TARGET_PREFIX)
            ? targetKey.substring(ProcessConsumer.TARGET_PREFIX.length()) : null;
        List<MetricTarget> targets = store.enabledOnMetric(event.getTenantId(), event.getEntityKey()).stream()
            .filter(t -> name == null || t.name().equals(name)).toList();
        if (targets.isEmpty()) throw new IllegalStateException(name == null
            ? "no process watches the metric any more" : "process '" + name + "' no longer watches the metric");
        for (MetricTarget t : targets) evaluator.evaluate(event.getTenantId(), t.id());
    }

    @Scheduled(every = "${lumnik.process.metric.recheck-every:30s}", concurrentExecution = SKIP)
    void recheckSweep() {
        sweep(Duration.ofSeconds(30));
    }

    /** An open obligation of an enabled Process: whose, and under which name. */
    private record Owed(long tenant, UUID process, String name) {}

    /**
     * Evaluates the obligations due for longer than {@code grace} (the door runs its own recheck first). A failure is
     * said and waits: no event to keep a dead letter of, so the obligation is due again five minutes later.
     */
    void sweep(Duration grace) {
        List<Owed> owed = Jdbc.query(adminDs, "MetricProcessConsumer.sweep", "SELECT w.tenant_id, w.process_id, m.name "
                + "FROM core.process_watch w JOIN core.process_manifest m "
                + "ON m.id = w.process_id AND m.tenant_id = w.tenant_id AND m.enabled AND m.on_metric IS NOT NULL "
                + "WHERE w.recheck_due_at <= now() - ? * interval '1 millisecond' AND " + PausedTenants.active("w.tenant_id") + " "
                + "ORDER BY w.recheck_due_at LIMIT " + SWEEP_BATCH,
            ps -> ps.setLong(1, grace.toMillis()),
            rs -> new Owed(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3)));
        for (Owed o : owed) {
            try {
                if (PausedTenants.pausedNow(adminDs, o.tenant())) continue;   // since the list was read (#2869)
                evaluator.evaluate(o.tenant(), o.process());
            } catch (RuntimeException e) {
                LOG.errorf(e, "the recheck of process '%s' failed — due again in 5 minutes", o.name());
                Jdbc.transaction(adminDs, "MetricProcessConsumer.defer", c -> {
                    ProcessWatchStore.deferRecheck(c, o.tenant(), o.process());
                });
            }
        }
    }
}
