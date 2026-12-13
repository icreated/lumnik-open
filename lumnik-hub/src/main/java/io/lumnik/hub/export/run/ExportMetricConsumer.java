package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.event.DeadLetterReplayer;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.consumer.BatchProcessor;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.MetricSource;
import io.lumnik.hub.export.run.ExportObligations.MetricSubscriber;
import io.lumnik.hub.export.run.ExportRunLedger.NewRun;
import io.lumnik.hub.metric.MetricPublishedEvent;
import io.lumnik.hub.metric.MetricStore;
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
 * Outbox consumer {@code export-metrics} (#2243, spec 2026-12-01 §6 Reserving): each {@code metric.published} reserves,
 * for every Export subscribed to that metric, one delivery of its newest result — unless one already waits, since the
 * event is a signal, not the data: the run reads the result current when it takes the delivery, so publications
 * coalesce while no transfer has started. The {@link ExportEntryDrainer} delivers it; it is woken either way.
 *
 * <p>A publication is owed when its event comes after the Export's apply in the order every consumer reads,
 * {@code (xact_id, id)}. The scope is checked when the delivery is reserved, as the drainer checks it again when it takes
 * it: a metric of another scope ends the delivery at once as a {@code Failed}/{@code definition} run, so it shows in
 * {@code lm export runs}. One Export's failure is the dead letter {@code export:<name>}, and the others go on; a replay
 * reserves nothing more.
 */
@ApplicationScoped
public class ExportMetricConsumer implements DeadLetterReplayer {

    public static final String CONSUMER_NAME = "export-metrics";
    public static final String TARGET_PREFIX = ExportEntryConsumer.TARGET_PREFIX;
    private static final Logger LOG = Logger.getLogger(ExportMetricConsumer.class);

    @Inject OutboxSweeper sweeper;
    @Inject EventDeadLetters deadLetters;
    @Inject MetricStore metrics;
    @Inject ExportEntryDrainer drainer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Before each subscriber's reservation: where one Export can fail alone (a test seam). */
    private volatile Consumer<MetricSubscriber> beforeReserve = s -> {};

    /** Test seam. A method on purpose: this bean is application-scoped, so a field set from outside lands on its proxy. */
    void beforeReserve(Consumer<MetricSubscriber> hook) {
        this.beforeReserve = hook;
    }

    /** One {@code metric.published} event, as {@code MetricPublishedEvent.write} wrote it. */
    record Publication(long tenant, long eventId, long eventXact, String metric) {

        static Publication of(EventOutboxRow row) {
            return new Publication(row.getTenantId(), row.getId(), row.getXactId(), row.getEntityKey());
        }
    }

    @Scheduled(every = "${lumnik.export.metrics.every:5s}", concurrentExecution = SKIP)
    void tick() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER_NAME, 100, this::batchProcessor));
    }

    /** One batch; the drainer is woken once it has committed, when a publication had a subscriber. */
    BatchProcessor batchProcessor() {
        Map<String, List<MetricSubscriber>> subscribers = new HashMap<>();
        return new BatchProcessor() {
            private boolean subscribed;

            @Override
            public boolean wants(EventOutboxRow row) {
                return isPublication(row);
            }

            @Override
            public void accept(EventOutboxRow row) {
                if (!wants(row)) return;
                Publication p = Publication.of(row);
                List<MetricSubscriber> owed = subscribers.computeIfAbsent(p.tenant() + "|" + p.metric(),
                    k -> subscribers(p));
                subscribed |= !owed.isEmpty();
                for (MetricSubscriber s : owed) {
                    try {
                        reserve(p, s);
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "export '%s' failed on event %d — kept as a dead letter", s.name(), row.getId());
                        deadLetters.record(CONSUMER_NAME, row.getId(), TARGET_PREFIX + s.name(), e);
                    }
                }
            }

            @Override
            public void afterCommit() {
                if (subscribed) drainer.wake();
            }
        };
    }

    private static boolean isPublication(EventOutboxRow row) {
        return MetricPublishedEvent.TYPE.equals(row.getEventType()) && row.getXactId() != null;
    }

    private List<MetricSubscriber> subscribers(Publication p) {
        return Jdbc.transaction(adminDs, "ExportMetricConsumer.subscribers",
            (Jdbc.TxFunction<List<MetricSubscriber>>) c -> ExportObligations.metricSubscribers(c, p.tenant(), p.metric()));
    }

    /**
     * Reserves {@code p}'s delivery for {@code s}, unless one already waits. A publication at or before the Export's
     * apply is not owed. A metric gone or of another scope ends the delivery at once, as a failed run. An Export removed
     * since the subscribers were read owes nothing and gets nothing written (#2394).
     */
    private void reserve(Publication p, MetricSubscriber s) {
        beforeReserve.accept(s);
        if (p.eventXact() <= s.onXact()) return;
        Jdbc.transaction(adminDs, "ExportMetricConsumer.reserve", (Jdbc.TxBody) c -> {
            // the Export read with the subscribers is still the one stored (#2394): else nothing is owed, nor written
            if (!ExportManifestStore.lockId(c, p.tenant(), s.name()).equals(Optional.of(s.exportId()))) return;
            Optional<UUID> id = ExportObligations.reservePublished(c, p.tenant(), s.name(), s.exportId(), s.metric(),
                s.scope(), p.eventId(), p.eventXact());
            if (id.isEmpty()) return;
            Optional<String> problem = MetricSource.scopeProblem(s.metric(), s.scope(),
                metrics.find(c, p.tenant(), s.metric()));
            if (problem.isEmpty()) return;
            UUID run = ExportRunLedger.insertFailed(c, new NewRun(p.tenant(), s.exportId(), s.name(), s.scope(), null,
                    s.destinationKind(), AuditRecorder.sha256(s.yaml()), new RunCause.Published(s.metric()), null,
                    Instant.now(), 1, null, null),
                ExportFailureCode.DEFINITION, problem.get());
            ExportObligations.take(c, p.tenant(), id.get(), run);
            LOG.warnf("a delivery of export %s (metric %s) failed when it was reserved: %s", s.name(), s.metric(),
                problem.get());
        });
    }

    @Override
    public String consumer() {
        return CONSUMER_NAME;
    }

    /** Reserves the publication again for the Export the letter names, or for all of them; safe to repeat. */
    @Override
    public void replay(EventOutboxRow event, String targetKey) {
        if (!isPublication(event)) return;
        Publication p = Publication.of(event);
        String name = targetKey.startsWith(TARGET_PREFIX) ? targetKey.substring(TARGET_PREFIX.length()) : null;
        List<MetricSubscriber> owed = subscribers(p).stream().filter(s -> name == null || s.name().equals(name)).toList();
        if (name != null && owed.isEmpty())
            throw new IllegalStateException("export '" + name + "' no longer subscribes to metric " + p.metric());
        for (MetricSubscriber s : owed) reserve(p, s);
        if (!owed.isEmpty()) drainer.wake();
    }
}
