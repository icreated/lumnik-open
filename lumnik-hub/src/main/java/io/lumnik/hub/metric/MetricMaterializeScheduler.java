package io.lumnik.hub.metric;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricFreshness.Live;
import io.lumnik.hub.metric.MetricFreshness.Verdict;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.tenant.PausedTenants;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The two clocks of materialised metrics (#2156). {@link #drain} serves the obligations that are due, a bounded batch
 * every few seconds, one {@code (tenant, metric)} at a time (a build holds two connections of the default pool, never
 * in parallel). {@link #sweep} reconciles, every minute: for each materialised, valid metric and each tenant of its
 * universe with no obligation pending, it takes the run hook's decision ({@link MetricFreshness#judge}): an
 * obligation when the tenant has no current generation at the manifest's version or a run changed what it reads, a
 * date moved forward when runs only landed. It catches a lost run event, a Failed or Cancelled run's mutations (no
 * event fires for them), a tenant created after a shared metric's apply, and a tenant with no connector (its first,
 * empty generation). It is idempotent: replicas sweeping at once write one obligation, and an advance is guarded on
 * the generation it moves. Its write never replaces an obligation another path committed after the judge's read
 * ({@link MetricRefreshStore#requestUnlessPending}, #2172): that one is newer, and keeps its token, version, cause,
 * run and schedule. Both are off in {@code %test}, whose ITs call them directly.
 */
@ApplicationScoped
public class MetricMaterializeScheduler {

    private static final Logger LOG = Logger.getLogger(MetricMaterializeScheduler.class);

    /** One drain serves at most this many obligations: the rest wait for the next one. */
    static final int BATCH = 32;

    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Run between an owed tenant's judge and the sweep's write, on the sweep's connection; tests only. */
    private volatile Jdbc.TxBody beforeWrite;

    /** The drain, then the sweep. */
    public void tick() {
        drain();
        sweep();
    }

    /** Serves the due obligations; one that throws is logged and never stops the batch. */
    @Scheduled(every = "${lumnik.metric.materialize.drain-every:5s}", concurrentExecution = SKIP)
    public void drain() {
        for (Due due : refreshes.due(BATCH)) {
            try {
                if (PausedTenants.pausedNow(adminDs, due.tenant())) continue;   // since the batch was read (#2869)
                materializer.materialize(due);
            } catch (RuntimeException e) {
                LOG.warnf("metric %s tenant %d: the build failed: %s", due.metric(), due.tenant(),
                    Jdbc.failureText("MetricMaterializeScheduler.drain", e));
            }
        }
    }

    /**
     * The reconciliation, in two phases on the admin pool, the tenant filtered by hand in every statement. First the
     * reads, each its own statement (autocommit): per metric its universe and its pending obligations, read once each;
     * per tenant and entity, what the entity reads, then {@link Live} over it, once in a sweep however many metrics
     * read that entity. A tenant whose reads fail is logged and skipped, the others go on. Then the decisions, a short
     * transaction per metric: no row lock is held while the live state is read, and one metric's failure rolls back its
     * own only. Each tenant is judged by {@link MetricFreshness#judge} in that transaction on purpose, even when nothing
     * changed: a pre-filter in the read phase would be a second copy of the comparison, and must not be added. Skipping
     * a tenant with an obligation pending is not one: the build reads the live state itself, and the judge checks again.
     */
    @Scheduled(every = "${lumnik.metric.materialize.sweep-every:1m}", concurrentExecution = SKIP)
    public void sweep() {
        Map<String, List<Judged>> judged = new LinkedHashMap<>();
        try (Connection c = adminDs.getConnection()) {
            Map<String, Optional<Live>> lives = new HashMap<>();
            for (Materialised m : materialised(c)) {
                try {
                    judged.put(m.name(), stale(c, m, lives));
                } catch (RuntimeException e) {
                    LOG.warnf("metric %s: the sweep failed: %s", m.name(),
                        Jdbc.failureText("MetricMaterializeScheduler.sweep", e));
                }
            }
        } catch (SQLException e) {
            LOG.warnf("the metric sweep found no connection: %s", Jdbc.failureText("MetricMaterializeScheduler.sweep", e));
            return;
        }
        judged.forEach((metric, rows) -> {
            if (rows.isEmpty()) return;
            try {
                Jdbc.transaction(adminDs, "MetricMaterializeScheduler.sweep judge", c -> {
                    for (Judged j : rows) {
                        if (MetricFreshness.judge(c, j.tenant(), metric, j.version(), j.live()) == Verdict.OWED) {
                            Jdbc.TxBody hook = beforeWrite;
                            if (hook != null) hook.run(c);
                            // never over one that arrived since the judge read none: it is the newer decision (#2172)
                            refreshes.requestUnlessPending(c, j.tenant(), metric, j.version(), "sweep");
                        }
                    }
                });
            } catch (RuntimeException e) {
                LOG.warnf("metric %s: the sweep's decision rolled back: %s", metric,
                    Jdbc.failureText("MetricMaterializeScheduler.sweep", e));
            }
        });
    }

    /** Runs {@code hook} between each owed tenant's judge and the sweep's write from now on; {@code null} removes it. */
    void hookForTest(Jdbc.TxBody hook) {
        beforeWrite = hook;
    }

    private record Materialised(String name, String entity, int version, Long owner) {}

    /** A tenant the sweep judges, at the manifest's version, with what its metric's tables say now. */
    private record Judged(long tenant, int version, Live live) {}

    private static List<Materialised> materialised(Connection c) {
        return Jdbc.query(c, "MetricMaterializeScheduler.materialised", "SELECT name, entity, definition_version, "
            + "owner_tenant_id FROM core.metric_manifest WHERE materialize AND status = 'valid' ORDER BY name", ps -> {},
            rs -> new Materialised(rs.getString(1), rs.getString(2), rs.getInt(3), (Long) rs.getObject(4)));
    }

    /**
     * The tenants of {@code m}'s universe to judge, each with its {@link Live}: those with no obligation pending (the
     * build reads the live state itself), never one without an entity to build from, whose own lifecycle answers.
     * Tenants that left the universe lose their rows first, in a transaction of their own.
     */
    private List<Judged> stale(Connection c, Materialised m, Map<String, Optional<Live>> lives) {
        List<Long> universe = refreshes.universe(c, m.owner());
        if (refreshes.anyOutside(c, m.name(), universe)) {
            Jdbc.transaction(c, "MetricMaterializeScheduler.forgetOutside", tx -> {
                refreshes.forgetOutside(tx, m.name(), universe);
                return null;
            });
        }
        Set<Long> pending = new HashSet<>(Jdbc.query(c, "MetricMaterializeScheduler.pending", "SELECT tenant_id FROM "
            + "core.metric_refresh WHERE metric = ?", ps -> ps.setString(1, m.name()), rs -> rs.getLong(1)));
        List<Judged> judged = new ArrayList<>();
        for (long tenant : universe) {
            if (pending.contains(tenant)) continue;
            try {
                String key = tenant + ":" + m.entity().toLowerCase(Locale.ROOT);
                lives.computeIfAbsent(key, k -> MetricFreshness.live(c, tenant, m.entity()))
                    .ifPresent(live -> judged.add(new Judged(tenant, m.version(), live)));
            } catch (RuntimeException e) {
                LOG.warnf("metric %s tenant %d: the sweep skipped it: %s", m.name(), tenant,
                    Jdbc.failureText("MetricMaterializeScheduler.sweep", e));
            }
        }
        return judged;
    }
}
