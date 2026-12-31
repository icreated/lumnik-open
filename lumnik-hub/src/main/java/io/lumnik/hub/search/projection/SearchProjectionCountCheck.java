package io.lumnik.hub.search.projection;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.search.ProjectionSink;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.search.mark.SearchProjectionMarkStore;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The net under the marks (#2863). A mark is made by what changed: a row deleted by hand in the database, or any write
 * nobody marked, leaves its document findable for good, the status {@code ready}, lag 0. Each index is therefore counted
 * against its entity's view, at the first tick after a start and then every {@code count-check-every}: with more documents
 * than rows, some have no row left, and the index is marked whole.
 *
 * <p>Fewer documents than rows is not judged: a row just written waits for its mark. For the same reason a source that
 * never stops growing can hide a document too many until it rests. Nor is a document's content: one that kept a joined
 * value it no longer has counts for its row, and only a rebuild corrects it.
 */
@ApplicationScoped
public class SearchProjectionCountCheck {

    private static final Logger LOG = Logger.getLogger(SearchProjectionCountCheck.class);
    static final String REASON = "documents-without-row";

    @Inject SearchProjectionMarkStore markStore;
    @Inject SearchProjectionStateStore stateStore;
    @Inject EntityRegistry registry;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    @ConfigProperty(name = "lumnik.search.projection.count-check-every", defaultValue = "1h")
    Duration every;

    @ConfigProperty(name = "lumnik.search.projection.rebuild-scan-timeout-seconds", defaultValue = "1800")
    int timeoutSeconds;

    LongSupplier nanoClock = System::nanoTime;

    private record Pair(long tenantId, String index) {}

    /** When each index was last counted, by this hub instance; only the tick reads it, one at a time. */
    private final Map<Pair, Long> counted = new HashMap<>();

    @PostConstruct
    void validate() {
        if (every.isNegative()) {
            throw new IllegalStateException("lumnik.search.projection.count-check-every must be zero (never) or positive, was " + every);
        }
    }

    /** Counts each index that is due, one after the other; one that fails is logged and waits for its next turn. */
    public void tick(ProjectionSink sink) {
        if (!every.isZero()) tick(sink, markStore.validIndexNamesByEntityAndTenantAdmin(), stateStore.findAllAdmin());
    }

    void tick(ProjectionSink sink, Map<Long, Map<String, List<String>>> indexesByEntityByTenant,
              Map<Long, Map<String, SearchProjectionState>> states) {
        if (every.isZero()) return;
        Map<Pair, String> ready = new HashMap<>();
        indexesByEntityByTenant.forEach((tenantId, byEntity) -> byEntity.forEach((entity, indexes) -> {
            for (String index : indexes) {
                SearchProjectionState state = states.getOrDefault(tenantId, Map.of()).get(index);
                if (state != null && "ready".equals(state.status()) && sink.name().equals(state.providerName())) {
                    ready.put(new Pair(tenantId, index), entity);
                }
            }
        }));
        counted.keySet().retainAll(ready.keySet());
        ready.forEach((pair, entity) -> {
            Long last = counted.get(pair);
            long now = nanoClock.getAsLong();
            if (last != null && now - last < every.toNanos()) return;
            counted.put(pair, now);
            try {
                if (markStore.tenantPausedAdmin(pair.tenantId())) {   // since the list was read (#2869)
                    counted.remove(pair);
                    return;
                }
                if (!check(sink, pair.tenantId(), pair.index(), entity)) counted.remove(pair);
            } catch (RuntimeException e) {
                LOG.warnf(e, "SearchProjectionCountCheck: (%d, %s) could not be counted — will be at its next turn",
                    pair.tenantId(), pair.index());
            }
        });
    }

    /** Whether the count could be judged: false while a change waits to be projected, which it would take for a stray. */
    boolean check(ProjectionSink sink, long tenantId, String index, String entity) {
        if (markStore.hasPendingMarkAdmin(tenantId, index)) return false;
        // The documents first: a row that comes between the two counts can only hide a stray, never make one.
        long documents = sink.liveDocumentCount(tenantId, index);
        long rows = rows(tenantId, entity);
        if (documents <= rows) return true;
        if (markStore.hasPendingMarkAdmin(tenantId, index)) return false;
        LOG.infof("Search index %s of tenant %d holds %d documents for %d rows: it is rebuilt", index, tenantId, documents, rows);
        markStore.markAll(tenantId, index, entity, REASON);
        return true;
    }

    /** The rows a rebuild would project, under the tenant as it reads them. */
    private long rows(long tenantId, String entity) {
        EntityManifest m = registry.findReloadingIfMissingHubwide(entity);
        if (m == null) throw new IllegalStateException("entity '" + entity + "' is not stored any more");
        String sql = "SELECT count(*) FROM " + EntityViewCompiler.viewName(m.name())
            + SearchProjectionWorker.projectedRows(m.resolution() != null);
        return TenantScope.get(tenantId, () -> QuarkusTransaction.requiringNew().timeout(timeoutSeconds).call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenantId);
                return Jdbc.queryOne(c, "SearchProjectionCountCheck.rows", sql, ps -> ps.setQueryTimeout(timeoutSeconds),
                    rs -> rs.getLong(1)).orElseThrow();
            }
        }));
    }
}
