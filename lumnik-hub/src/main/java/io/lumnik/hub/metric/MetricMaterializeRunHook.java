package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.event.ConnectorRunCompleted;
import io.lumnik.hub.metric.MetricFreshness.Live;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A landed run judges the materialised metrics over its tables (#2156, #2168), in one admin transaction: each one it
 * changed is owed a build (one obligation), each one it did not only moves its date ({@link MetricFreshness#judge}). A
 * computation that failed is tried again now when the run changed what it reads (#2897).
 * Best effort like {@code EntityResolutionRunHook}: the event fires only for Completed/Partial endings, so the
 * periodic sweep owes a Failed or Cancelled run's mutations, and a failure is logged and swallowed, the sweep being the
 * safety net that finds a metric no obligation covers.
 */
@ApplicationScoped
public class MetricMaterializeRunHook {

    private static final Logger LOG = Logger.getLogger(MetricMaterializeRunHook.class);

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject MetricRefreshStore refreshes;

    void onRunCompleted(@ObservesAsync ConnectorRunCompleted ev) {
        try {
            Jdbc.transaction(adminDs, "MetricMaterializeRunHook", c -> {
                Map<String, Optional<Live>> lives = new HashMap<>();
                // tablesWritten names the t_* and the REST tables alike (#2164); null is unknown: every source is owed
                Set<String> tables = ev.tablesWritten();
                for (MetricRefreshStore.Materialised m : refreshes.materialisedOver(c, ev.tenantId(), tables)) {
                    // a metric whose entity this tenant does not read is owed, as before this decision
                    boolean owed = lives.computeIfAbsent(m.entity(), e -> MetricFreshness.live(c, ev.tenantId(), e))
                        .map(live -> switch (MetricFreshness.judge(c, ev.tenantId(), m.metric(), m.definitionVersion(), live)) {
                            case OWED -> true;
                            case ADVANCED -> false;
                            case NOTHING -> {
                                refreshes.retryNowIfChangedBy(c, ev.tenantId(), m.metric(), m.definitionVersion(), ev.runId(),
                                    live.mutations().counts().keySet());
                                yield false;
                            }
                        }).orElse(true);
                    if (owed) {
                        refreshes.request(c, ev.tenantId(), m.metric(), m.definitionVersion(), "run", ev.runId());
                    }
                }
            });
        } catch (Exception e) {
            LOG.warnf(e, "MetricMaterializeRunHook: no obligation written for tenant %s run %s; the sweep will find it",
                ev.tenantId(), ev.runId());
        }
    }
}
