package io.lumnik.hub.connector.delivery;

import io.lumnik.hub.connector.event.ConnectorRunCompleted;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.time.Instant;

/**
 * A run that ended judges its connector's expected deliveries (#2359): a deadline is judged by the first Completed run
 * that starts after it, or credited by a Partial one that read the file (#2374), so the decision, the observation and
 * {@code lm connector get} say so once that run has ended, not at the next sweep. After the run's commit, like
 * {@code MetricMaterializeRunHook}: a failure is logged and swallowed, the run stays as it ended, and the sweep, the
 * guarantee, judges again. Whoever judges first, a streak publishes one decision ({@link DeliveryJudgment}).
 */
@ApplicationScoped
public class DeliveryRunHook {

    private static final Logger LOG = Logger.getLogger(DeliveryRunHook.class);

    @Inject DeliveryJudgment judgment;

    /**
     * Ahead of the run's other observers, which are notified one after the other: a judgment is a few statements, and
     * never waits behind a resolution pass or a card rebuild. A connector that expects nothing costs one reconcile that
     * finds nothing to keep.
     */
    void onRunCompleted(@ObservesAsync @Priority(Interceptor.Priority.APPLICATION) ConnectorRunCompleted ev) {
        try {
            judgment.bringUpToDate(ev.tenantId(), ev.connectorId(), Instant.now());
        } catch (RuntimeException e) {
            LOG.warnf(e, "expected delivery: connector %s not judged at the end of run %s — the next sweep will",
                ev.connectorId(), ev.runId());
        }
    }
}
