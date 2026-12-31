package io.lumnik.hub.search.mark;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.search.ProjectionSink;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.search.ProjectionSinkGate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1195: rows removed from a source table cannot be found to be KEY-marked, so every valid index
 * over an entity observing the table is marked ALL — and only those.
 */
class SearchProjectionRunHookLostRowsTest {

  @Test
  void every_index_over_an_entity_observing_the_table_rebuilds() throws Exception {
    SearchProjectionRunHook hook = new SearchProjectionRunHook();
    hook.ds = mock(AgroalDataSource.class);
    hook.registry = mock(EntityRegistry.class);
    hook.sinkGate = mock(ProjectionSinkGate.class);
    hook.markStore = mock(SearchProjectionMarkStore.class);
    when(hook.sinkGate.resolve()).thenReturn(Optional.of(mock(ProjectionSink.class)));
    when(hook.markStore.validIndexNamesByEntity(any(), eq(1L))).thenReturn(Map.of("customer", List.of("cust-a", "cust-b"),
        "order", List.of("orders"), "client", List.of("clients"), "product", List.of("products"), "gone", List.of("gone")));
    stored(hook, "customer", entity("Customer", "match: [code]", "t_ref", "code", ""));
    stored(hook, "order", entity("Order", "match: [no]", "t_other", "no", ""));
    // #2863: its marks come from decisions, so no scan ever watched its sources
    stored(hook, "client", entity("Client", "", "t_ref", "code",
        "resolution:\n  identity: { t_ref: code }\n  cascade:\n    - { id: by-name, exact: { fields: [name] } }\n"));
    stored(hook, "product", entity("Product", "match: [code]", "t_products", "code",
        "joins:\n  - { table: t_ref, from: name, to: code, map: { label: category } }\n"));

    hook.tableLostRows(1L, "t_ref");

    for (String[] marked : new String[][] {{"cust-a", "Customer"}, {"cust-b", "Customer"}, {"clients", "Client"},
        {"products", "Product"}}) {
      verify(hook.markStore).markAll(1L, marked[0], marked[1], "source-rows-removed");
    }
    verify(hook.markStore, times(4)).markAll(anyLong(), anyString(), anyString(), anyString());
  }

  private static String entity(String name, String match, String table, String key, String more) {
    return "kind: Entity\nname: " + name + "\n" + match + "\nscopes: [s]\nsources:\n  - table: " + table
        + "\n    map: { " + key + ": " + key + ", name: name }\n" + more;
  }

  private static void stored(SearchProjectionRunHook hook, String name, String yaml) {
    when(hook.registry.storedHubwide(name)).thenReturn(Optional.of(new EntityRegistry.Stored(yaml, List.of("s"), null)));
  }

  @Test
  void without_a_search_provider_nothing_is_marked() throws Exception {
    SearchProjectionRunHook hook = new SearchProjectionRunHook();
    hook.sinkGate = mock(ProjectionSinkGate.class);
    hook.markStore = mock(SearchProjectionMarkStore.class);
    when(hook.sinkGate.resolve()).thenReturn(Optional.empty());

    hook.tableLostRows(1L, "t_ref");

    verify(hook.markStore, never()).markAll(anyLong(), anyString(), anyString(), anyString());
  }
}
