package io.lumnik.hub.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.lumnik.common.security.CurrentRolesHolder;
import io.lumnik.common.tenant.CurrentTenantHolder;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.SchemaCardRefresher;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricViewCompiler.MetricOutcome;
import io.lumnik.hub.process.MatchIndexes;
import io.lumnik.hub.search.SearchIndexRevalidator;
import io.lumnik.hub.unit.UnitsStore;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2150: an Entity apply that committed answers as it earned, whatever its list of invalidated metrics costs: the list
 * of the caller's metrics failing is logged, and the answer leaves {@code metricsInvalidated} out.
 */
class EntityApplyMetricListUnitTest {

    private static final String ENTITY = """
        kind: Entity
        name: Customer
        scopes: [clients]
        match: [id]
        sources:
          - table: t_cust_src
            map:
              ROW_ID: id
        """;

    private final MetricStore metrics = mock(MetricStore.class);
    private final EntityApplyResource door = new EntityApplyResource();

    @BeforeEach
    void wired() {
        CurrentTenantHolder.set(1L);
        CurrentRolesHolder.set(Set.of("lm_admin"));
        door.parser = new EntityManifestParser();
        door.registry = mock(EntityRegistry.class);
        when(door.registry.storedHubwide(anyString())).thenReturn(Optional.empty());
        door.compiler = mock(EntityViewCompiler.class);
        when(door.compiler.applyReporting(any(), anyString(), any(), anyLong())).thenReturn(
            new EntityViewCompiler.ApplyReport(new ScopeGuardedUpsert.Applied(),
                List.of(new MetricOutcome.Invalidated("late", "clients", 1L, "column gone", true)), List.of(), List.of(),
                List.of()));
        door.matchIndexes = mock(MatchIndexes.class);
        when(door.matchIndexes.refusalBeforeApply(any())).thenReturn(Optional.empty());
        door.searchIndexes = mock(SearchIndexRevalidator.class);
        door.audit = mock(AuditRecorder.class);
        door.cardRefresher = mock(SchemaCardRefresher.class);
        door.metrics = metrics;
        door.units = mock(UnitsStore.class);   // #2542: its warnings read its owner's units
        when(door.units.vocabulary(any())).thenReturn(Vocabulary.CATALOGUE);
    }

    @AfterEach
    void clear() {
        CurrentTenantHolder.clear();
        CurrentRolesHolder.clear();
    }

    @Test
    void aFailedMetricListKeepsTheAnswerTheApplyEarned() {
        when(metrics.listed(anyLong(), any(), any())).thenThrow(new IllegalStateException("MetricStore.listed: SQLSTATE 08006"));

        EntityApplyResource.ApplyResult r = door.apply(ENTITY);

        assertThat(r.name()).isEqualTo("Customer");
        assertThat(r.metricsInvalidated()).isEmpty();
    }
}
