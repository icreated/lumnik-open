package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.common.tx.SuspendedTransaction;
import io.lumnik.hub.connector.event.ConnectorRunCompleted;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.metric.MetricViewCompiler.MetricOutcome;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.tenant.ManifestOwner;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.jboss.logging.Logger;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Auto-refreshes the ask-to-SQL SchemaCard after a connector run that changed the hub schema.
 * Probe: connector.dynamic_table rows touched since the run started (the writer updates the registry
 * at table creation AND column evolution). The common incremental run costs one SELECT and returns.
 * Failures are logged and swallowed — the run is already terminal; {@code lm source rediscover} remains the
 * manual fallback. Runs on a CDI worker thread, so DB access establishes system mode; rediscover
 * holds no transaction across its reads of the source (#938).
 */
@ApplicationScoped
public class SchemaCardRefresher {

    private static final Logger LOG = Logger.getLogger(SchemaCardRefresher.class);
    // Slack covers app-server vs DB clock skew (runStartedAt is a JVM Instant,
    // dynamic_table.updated_at is DB now()). On separate hosts a real schema change can land just
    // before runStartedAt and be MISSED with ZERO slack. Erring toward a rare, harmless, idempotent
    // extra rediscover is correct; MISSING a real schema change is not.
    private static final Duration CLOCK_SLACK = Duration.ofSeconds(2);

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject DiscoveryService discovery;
    @Inject DynamicTableRegistry dynamicTables;
    @Inject SchemaCardStore store;
    @Inject TransactionSynchronizationRegistry txSync;
    @Inject TransactionManager transactionManager;
    @Inject Event<EntityCardsStale> entityCardsStale;

    /** Other tenants' cards an entity or metric change left stale, rebuilt after the request; {@code what} labels the log ("entity x", "metrics [x]"). */
    public record EntityCardsStale(String what, Set<SchemaCardStore.Held> cards) {}

    void onRunCompleted(@ObservesAsync ConnectorRunCompleted ev) {
        try {
            if (!schemaChangedDuring(ev)) return;
            // every writer of its tables, not only itself: a second writer changes the first one's card (#1186)
            for (String tag : dynamicTables.scopesOfTablesWrittenBy(ev.tenantId(), ev.connectorId())) {
                LOG.infof("SchemaCardRefresher: schema changed during run %s — rediscovering scope '%s' (tenant %d)",
                    ev.runId(), tag, ev.tenantId());
                TenantContext.callAsSystem(() -> discovery.rediscover(ev.tenantId(), tag));
            }
        } catch (Exception e) {
            LOG.warnf(e, "SchemaCardRefresher failed for run %s — manual `lm source rediscover` remains available",
                ev.runId());
        }
    }

    /**
     * A connector delete changes which writers its shared tables have, and a card shows a table only
     * while every writer carries its scope (#1186): rebuild these scopes' cards once the delete has
     * committed, so the remaining writers' scopes see the table again. Best-effort, as after a run.
     */
    public void afterCommit(long tenantId, List<String> scopes) {
        if (scopes.isEmpty()) return;
        txSync.registerInterposedSynchronization(new Synchronization() {
            @Override public void beforeCompletion() { /* nothing to flush */ }
            @Override public void afterCompletion(int status) {
                if (status != Status.STATUS_COMMITTED) return;
                for (String scope : scopes) {
                    try {
                        // The committed transaction is still associated with the thread here, and the
                        // credential resolver cannot join it: suspend it, as the one-shot CSV ingest does (#938).
                        TenantContext.callAsSystem(() ->
                            SuspendedTransaction.call(transactionManager, () -> discovery.rediscover(tenantId, scope)));
                    } catch (RuntimeException e) {
                        LOG.warnf(e, "SchemaCardRefresher: card refresh failed for scope %s — manual `lm source rediscover` remains available", scope);
                    }
                }
            }
        });
    }

    /**
     * A connector's scopes changed: its tables leave the cards of the scopes it left and join the
     * cards of those it entered, once the write has committed (#1194). A scope it kept is untouched —
     * a card holds a table while every writer carries its scope, and that answer did not move there.
     */
    public void afterRetag(long tenantId, List<String> before, List<String> after) {
        List<String> was = before != null ? before : List.of();   // a connector's tags may be null
        Set<String> changed = new LinkedHashSet<>(was);
        changed.addAll(after);
        changed.removeIf(s -> was.contains(s) && after.contains(s));
        afterCommit(tenantId, List.copyOf(changed));
    }

    /**
     * Entities were applied, deleted or rebuilt, with what the event did to the metrics over them (#2150), in ONE
     * listing and one rebuild per card. An entity's view is one on the hub, so it may change the cards of every tenant
     * that lists it, not only the caller's (#1538) — another tenant's card then leaves out an entity it does not read
     * (#2050), at the cost of the rebuild: the caller's cards of the entities' scopes (created when absent), and every
     * stored card, in any tenant, that lists one of the entities' or the metrics' views or describes one of the
     * entities' scopes — the scope a re-apply left included. An entity event never moves a metric's scope, so a card
     * a re-apply left behind (its scope dropped, the metric of that scope invalid) is found by the metric's scope as
     * well: its owner's card of that scope only, or every tenant's for a shared metric, never another tenant's card
     * that reads nothing of the event. Each rebuild runs as the card's own tenant, so its credentials resolve under its
     * own RLS. Best-effort: the entities are committed, a failure is logged.
     *
     * <p>The caller's cards are rebuilt before the request answers, so Ask sees the entity at once. Another tenant's
     * are handed to {@link #onEntityCardsStale}, after the request: rebuilding one can read that tenant's source again,
     * and its source being slow or down must not hold the caller's apply.
     *
     * @param callerTenant the tenant of the request, or null for a system caller (no card created)
     * @param scopes       the entities' scopes now, or before their delete
     */
    public void afterEntitiesChanged(List<String> entityNames, Long callerTenant, Collection<String> scopes,
                                     List<MetricOutcome> metrics) {
        List<String> tables = new ArrayList<>();
        entityNames.forEach(e -> tables.add(EntitySchemaBuilder.cardTableName(e)));
        Set<String> everyTenant = new LinkedHashSet<>(scopes);
        Set<SchemaCardStore.Held> owners = new LinkedHashSet<>();
        for (MetricOutcome metric : metrics) {
            tables.add(MetricSchemaBuilder.cardTableName(metric.name()));
            if (metric.owner() == null) everyTenant.add(metric.scope());
            else owners.add(new SchemaCardStore.Held(metric.owner(), metric.scope()));
        }
        refresh("entity " + String.join(", ", entityNames), tables, callerTenant, List.copyOf(everyTenant),
            List.copyOf(everyTenant), List.copyOf(owners));
    }

    /**
     * Metrics were applied or deleted: the twin of {@link #afterEntitiesChanged}, over the metrics' views, one listing
     * and one rebuild per card however many metrics there are. {@code scopes} is every scope they had and have, named
     * by the caller, so a card they left is rebuilt even though the listed relations would also find it: the caller's
     * cards of those scopes (created when absent), and every stored card that lists one of the views. A metric the
     * caller owns is read by its owner only, and its owner is the caller (the metric doors apply and delete only the
     * row {@link ManifestOwner#of} the caller owns), whose cards of its scopes are those rebuilt now: another tenant's
     * card of those scopes reads nothing of it and is not listed by its scope. A shared one, applied from the hub's own
     * tenant, is every tenant's, so its scopes are listed in every tenant. The caller's cards are rebuilt before the
     * request answers, another tenant's after it. Best-effort: the change is committed, nothing here fails it.
     */
    public void afterMetricsChanged(Collection<String> metrics, Long callerTenant, Set<String> scopes) {
        boolean shared = callerTenant == null || ManifestOwner.fromTheHub(callerTenant);
        try {
            refresh("metrics " + metrics, metrics.stream().map(MetricSchemaBuilder::cardTableName).toList(),
                callerTenant, List.copyOf(scopes), shared ? List.copyOf(scopes) : List.of(), List.of());
        } catch (RuntimeException e) {
            LOG.warnf(e, "metrics %s: their cards could not be refreshed", metrics);
        }
    }

    /**
     * {@code created}: the caller's scopes whose cards are rebuilt now, created when absent. {@code cards}: listed when
     * stored, beside the cards of {@code scopes} in every tenant and those listing one of {@code tables}.
     */
    private void refresh(String what, List<String> tables, Long callerTenant, List<String> created, List<String> scopes,
                         List<SchemaCardStore.Held> cards) {
        Set<SchemaCardStore.Held> now = new LinkedHashSet<>();
        Set<SchemaCardStore.Held> later = new LinkedHashSet<>();
        if (callerTenant != null) created.forEach(s -> now.add(new SchemaCardStore.Held(callerTenant, s)));
        try {
            for (SchemaCardStore.Held card : store.cardsListingAnyOrIn(tables, scopes, cards)) {
                (callerTenant != null && card.tenantId() == callerTenant ? now : later).add(card);
            }
        } catch (RuntimeException e) {
            LOG.warnf(e, "%s: listing the cards to refresh failed", what);
        }
        rebuild(what, now);
        if (!later.isEmpty()) entityCardsStale.fireAsync(new EntityCardsStale(what, Set.copyOf(later)));
    }

    void onEntityCardsStale(@ObservesAsync EntityCardsStale ev) {
        rebuild(ev.what(), ev.cards());
    }

    private void rebuild(String what, Set<SchemaCardStore.Held> cards) {
        for (SchemaCardStore.Held card : cards) {
            try {
                TenantScope.get(card.tenantId(), () -> discovery.rediscover(card.tenantId(), card.scope()));
            } catch (RuntimeException e) {
                LOG.warnf(e, "%s: card refresh failed for scope %s (tenant %d)", what, card.scope(), card.tenantId());
            }
        }
    }

    private boolean schemaChangedDuring(ConnectorRunCompleted ev) {
        Instant since = ev.runStartedAt().minus(CLOCK_SLACK);
        return Jdbc.exists(adminDs, "SchemaCardRefresher.schemaChangedDuring",
            // tenant_id is redundant with a UUID connector id, and stays: this runs on the admin
            // datasource, where nothing else scopes a read, and the guard over that datasource
            // asks every query naming a tenanted table to say whose rows it means.
            "SELECT 1 FROM connector.dynamic_table WHERE tenant_id = ? AND connector_id = ? "
            + "AND updated_at >= ? LIMIT 1",
            ps -> { ps.setLong(1, ev.tenantId()); ps.setObject(2, ev.connectorId());
                    ps.setTimestamp(3, Timestamp.from(since)); });
    }
}
