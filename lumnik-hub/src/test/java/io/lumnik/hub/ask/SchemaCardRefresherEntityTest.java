package io.lumnik.hub.ask;

import io.lumnik.hub.metric.MetricViewCompiler.MetricOutcome;
import io.lumnik.hub.tenant.DeploymentTenancy;
import jakarta.enterprise.event.Event;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An entity apply waits for the caller's cards only. Another tenant's card can need its own source to
 * be read again, and that source being slow or down must not hold the caller's `lm entity apply`:
 * those cards are rebuilt after the request, by an async observer.
 */
class SchemaCardRefresherEntityTest {

    @SuppressWarnings("unchecked")
    private final Event<SchemaCardRefresher.EntityCardsStale> later = mock(Event.class);
    private final DiscoveryService discovery = mock(DiscoveryService.class);
    private final SchemaCardStore store = mock(SchemaCardStore.class);
    private final SchemaCardRefresher refresher = new SchemaCardRefresher();

    SchemaCardRefresherEntityTest() {
        refresher.discovery = discovery;
        refresher.store = store;
        refresher.entityCardsStale = later;
    }

    @Test
    void the_callers_cards_are_rebuilt_now_and_the_other_tenants_cards_after_the_request() {
        when(store.cardsListingAnyOrIn(List.of("connector.v_customer"), List.of("ventes"), List.of())).thenReturn(List.of(
            new SchemaCardStore.Held(7L, "clients"),     // the caller's card of the scope it left
            new SchemaCardStore.Held(8L, "clients")));   // another tenant's

        refresher.afterEntitiesChanged(List.of("Customer"), 7L, List.of("ventes"), List.of());

        verify(discovery).rediscover(7L, "ventes");
        verify(discovery).rediscover(7L, "clients");
        verify(discovery, never()).rediscover(eq(8L), anyString());
        ArgumentCaptor<SchemaCardRefresher.EntityCardsStale> sent =
            ArgumentCaptor.forClass(SchemaCardRefresher.EntityCardsStale.class);
        verify(later).fireAsync(sent.capture());
        assertThat(sent.getValue().cards()).containsExactly(new SchemaCardStore.Held(8L, "clients"));
    }

    @Test
    void the_async_observer_rebuilds_the_cards_it_was_handed() {
        refresher.onEntityCardsStale(new SchemaCardRefresher.EntityCardsStale("Customer",
            Set.of(new SchemaCardStore.Held(8L, "clients"))));

        verify(discovery).rediscover(8L, "clients");
    }

    @Test
    void nothing_is_sent_when_no_other_tenant_holds_a_card() {
        when(store.cardsListingAnyOrIn(List.of("connector.v_customer"), List.of("clients"), List.of()))
            .thenReturn(List.of(new SchemaCardStore.Held(7L, "clients")));

        refresher.afterEntitiesChanged(List.of("Customer"), 7L, List.of("clients"), List.of());

        verify(discovery).rediscover(7L, "clients");
        verify(later, never()).fireAsync(any());
        verify(discovery, never()).rediscover(eq(8L), anyString());
        verify(discovery, never()).rediscover(anyLong(), eq("ventes"));
    }

    /**
     * A metric the caller owns: its scopes are the caller's cards only, rebuilt now; the listing asks only for the cards
     * listing its views (another tenant's among them is rebuilt after the request). Each card is rebuilt once.
     */
    @Test
    void metrics_of_overlapping_scopes_make_one_listing_and_rebuild_each_card_once() {
        List<String> tables = List.of("connector.metric_open", "connector.metric_late");
        List<String> scopes = List.of("ventes", "clients");
        when(store.cardsListingAnyOrIn(tables, List.of(), List.of())).thenReturn(List.of(
            new SchemaCardStore.Held(7L, "clients"),
            new SchemaCardStore.Held(7L, "ventes"),
            new SchemaCardStore.Held(8L, "ventes")));   // another tenant's card listing the view: after the request

        refresher.afterMetricsChanged(List.of("open", "late"), 7L, new LinkedHashSet<>(scopes));

        verify(store, times(1)).cardsListingAnyOrIn(any(), any(), any());
        verify(discovery, times(1)).rediscover(7L, "ventes");
        verify(discovery, times(1)).rediscover(7L, "clients");
        verify(discovery, never()).rediscover(eq(8L), anyString());
        ArgumentCaptor<SchemaCardRefresher.EntityCardsStale> sent =
            ArgumentCaptor.forClass(SchemaCardRefresher.EntityCardsStale.class);
        verify(later, times(1)).fireAsync(sent.capture());
        assertThat(sent.getValue().cards()).containsExactly(new SchemaCardStore.Held(8L, "ventes"));
    }

    /**
     * #2150: an entity event and its metrics in one pass — one listing over the entity's view and the metrics', the
     * entity's scopes in every tenant, and each metric's scope in its owner's card only (one the entity just left):
     * another tenant's card of that scope reads nothing of the event. Each card is rebuilt once.
     */
    @Test
    void an_entity_and_its_metrics_make_one_listing_and_rebuild_each_card_once() {
        List<String> tables = List.of("connector.v_customer", "connector.metric_open", "connector.metric_late");
        List<SchemaCardStore.Held> owned = List.of(new SchemaCardStore.Held(7L, "ventes"),
            new SchemaCardStore.Held(7L, "clients"));
        when(store.cardsListingAnyOrIn(tables, List.of("ventes"), owned)).thenReturn(List.of(
            new SchemaCardStore.Held(7L, "ventes"),
            new SchemaCardStore.Held(7L, "clients")));

        refresher.afterEntitiesChanged(List.of("Customer"), 7L, List.of("ventes"), List.of(
            new MetricOutcome.Recompiled("open", "ventes", 7L),
            new MetricOutcome.Invalidated("late", "clients", 7L, "spec.scope 'clients' is not a scope of Customer",
                true)));

        verify(store, times(1)).cardsListingAnyOrIn(any(), any(), any());
        verify(discovery, times(1)).rediscover(7L, "ventes");
        verify(discovery, times(1)).rediscover(7L, "clients");
        verify(later, never()).fireAsync(any());
    }

    /** A shared metric is every tenant's: its scope is listed in every tenant, as the entity's are. */
    @Test
    void a_shared_metrics_scope_is_listed_in_every_tenant() {
        List<String> tables = List.of("connector.v_customer", "connector.metric_late");
        when(store.cardsListingAnyOrIn(tables, List.of("ventes", "clients"), List.of())).thenReturn(List.of());

        refresher.afterEntitiesChanged(List.of("Customer"), null, List.of("ventes"), List.of(
            new MetricOutcome.Invalidated("late", "clients", null, "entity deleted", true)));

        verify(store).cardsListingAnyOrIn(tables, List.of("ventes", "clients"), List.of());
    }

    /** A shared metric, applied from the hub's own tenant, is every tenant's: its scopes are listed in every tenant. */
    @Test
    void a_shared_metric_door_lists_its_scopes_in_every_tenant() {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        when(store.cardsListingAnyOrIn(List.of("connector.metric_open"), List.of("ventes"), List.of()))
            .thenReturn(List.of(new SchemaCardStore.Held(hub, "ventes"), new SchemaCardStore.Held(8L, "ventes")));

        refresher.afterMetricsChanged(List.of("open"), hub, Set.of("ventes"));

        verify(store).cardsListingAnyOrIn(List.of("connector.metric_open"), List.of("ventes"), List.of());
        verify(discovery).rediscover(hub, "ventes");
        verify(later).fireAsync(new SchemaCardRefresher.EntityCardsStale("metrics [open]",
            Set.of(new SchemaCardStore.Held(8L, "ventes"))));
    }

    @Test
    void a_metric_refresh_never_fails_the_change() {
        when(store.cardsListingAnyOrIn(any(), any(), any())).thenThrow(new IllegalStateException("down"));
        doThrow(new IllegalStateException("down")).when(discovery).rediscover(anyLong(), anyString());

        refresher.afterMetricsChanged(List.of("open"), 7L, Set.of("ventes"));

        verify(discovery).rediscover(7L, "ventes");   // the caller's card was still tried
    }
}
