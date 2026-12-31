package io.lumnik.hub.search.mark;

import io.agroal.api.AgroalDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** #2869: the sweep reads its tenants once, then scans one after the other: one paused meanwhile is not scanned. */
class SearchProjectionReconcilerPauseTest {

    private final SearchProjectionReconciler reconciler = new SearchProjectionReconciler();

    @BeforeEach
    void threeTenants() throws Exception {
        reconciler.ds = mock(AgroalDataSource.class);
        when(reconciler.ds.getConnection()).thenReturn(mock(Connection.class));
        reconciler.markStore = mock(SearchProjectionMarkStore.class);
        when(reconciler.markStore.tenantsWithValidIndex(any())).thenReturn(List.of(1L, 2L, 3L));
        reconciler.runHook = mock(SearchProjectionRunHook.class);
        when(reconciler.runHook.targetsByTable(anyLong())).thenReturn(Map.of());
    }

    @Test
    void a_tenant_paused_since_the_list_was_read_is_not_scanned() throws Exception {
        when(reconciler.markStore.tenantPausedAdmin(2L)).thenReturn(true);
        onlyTheOthersAreScanned();
    }

    /** The question fails for one tenant: the others are swept. */
    @Test
    void a_question_that_fails_stops_its_own_tenant_only() throws Exception {
        when(reconciler.markStore.tenantPausedAdmin(2L)).thenThrow(new IllegalStateException("no connection"));
        onlyTheOthersAreScanned();
    }

    private void onlyTheOthersAreScanned() throws Exception {
        reconciler.sweep();
        verify(reconciler.runHook).targetsByTable(1L);
        verify(reconciler.runHook, never()).targetsByTable(2L);
        verify(reconciler.runHook).targetsByTable(3L);
    }
}
