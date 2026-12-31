package io.lumnik.hub.search.projection;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.search.ProjectionSink;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.search.mark.SearchProjectionMarkStore;
import io.lumnik.hub.testsupport.TenantPause;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.createTable;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.exec;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.insertIdentity;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.resolutionJoinEntityYaml;
import static io.lumnik.hub.search.projection.SearchProjectionItSupport.matchEntityYaml;
import static io.lumnik.hub.search.projection.SearchProjectionItSupport.searchIndexYaml;
import static io.lumnik.hub.search.projection.SearchProjectionItSupport.unique;
import static io.lumnik.hub.search.projection.SearchProjectionItSupport.yaml;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** #2863: an index with more documents than its entity has rows holds some of a row that is gone; it is marked whole. */
@QuarkusTest
@ExtendWith(ProjectionTickPaused.class)
class SearchProjectionCountCheckIT {

    private static final long TENANT = 2_863_101L;

    @Inject SearchProjectionCountCheck check;
    @Inject SearchProjectionMarkStore markStore;
    @Inject SearchProjectionWorker worker;
    @Inject EntityRegistry registry;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    private final String n = String.valueOf(System.nanoTime());

    @Test
    void a_document_whose_row_was_deleted_by_hand_marks_the_index_whole() throws Exception {
        String index = threeCustomers();
        assertThat(check.check(holding(3), TENANT, index, "counted" + n)).isTrue();
        assertThat(reasons(index)).as("as many documents as rows").isEmpty();

        exec(adminDs, "DELETE FROM connector.t_count_" + n + " WHERE src_code = 'C-3'");
        assertThat(check.check(holding(3), TENANT, index, "counted" + n)).isTrue();

        assertThat(reasons(index)).containsExactly("ALL " + SearchProjectionCountCheck.REASON);
    }

    @Test
    void rows_still_waiting_for_their_document_are_no_stray() throws Exception {
        String index = threeCustomers();
        check.check(holding(1), TENANT, index, "counted" + n);
        assertThat(reasons(index)).isEmpty();
    }

    @Test
    void with_a_change_still_to_project_the_count_judges_nothing() throws Exception {
        String index = threeCustomers();
        markStore.markKeys(TENANT, index, "Counted" + n, List.of("a-key"), "ingestion-run");
        assertThat(check.check(holding(5), TENANT, index, "counted" + n)).as("asked again at the next tick").isFalse();
        assertThat(reasons(index)).containsExactly("KEY ingestion-run");
    }

    /** A row nobody decided on is not searchable: it is not one of the rows counted. */
    @Test
    void a_resolution_entity_counts_its_decided_rows() throws Exception {
        String table = "t_countr_" + n, lookup = "t_countrl_" + n, entity = "CountRes" + n;
        createTable(adminDs, TENANT, table, "pid text, cid text, pname text");
        createTable(adminDs, TENANT, lookup, "cid text, cname text");
        yaml(TENANT).body(resolutionJoinEntityYaml(entity, table, lookup, "category_name")).post("/api/entities/apply")
            .then().statusCode(200);
        String index = index(entity, "product_name");
        exec(adminDs, "INSERT INTO connector." + table + " (tenant_id, pid, cid, pname) VALUES (" + TENANT
            + ", 'P1', 'C1', 'n1'), (" + TENANT + ", 'P2', 'C1', 'n2')");
        insertIdentity(adminDs, TENANT, entity, table, "P1", UUID.randomUUID());

        check.check(holding(1), TENANT, index, entity);
        assertThat(reasons(index)).isEmpty();
        check.check(holding(2), TENANT, index, entity);
        assertThat(reasons(index)).containsExactly("ALL " + SearchProjectionCountCheck.REASON);
    }

    @Test
    void an_index_is_counted_at_the_first_tick_then_once_per_period() throws Exception {
        String index = threeCustomers();
        ProjectionSink sink = holding(3);
        AtomicLong now = new AtomicLong();
        SearchProjectionCountCheck own = new SearchProjectionCountCheck();
        own.markStore = markStore;
        own.registry = registry;
        own.readonlyDs = readonlyDs;
        own.timeoutSeconds = 30;
        own.every = Duration.ofHours(1);
        own.nanoClock = now::get;

        tick(own, sink, index, "ready");
        tick(own, sink, index, "ready");
        verify(sink, times(1)).liveDocumentCount(TENANT, index);
        now.addAndGet(Duration.ofHours(1).toNanos());
        tick(own, sink, index, "ready");
        verify(sink, times(2)).liveDocumentCount(TENANT, index);
        now.addAndGet(Duration.ofHours(1).toNanos());
        tick(own, sink, index, "building");
        own.every = Duration.ZERO;
        tick(own, sink, index, "ready");
        verify(sink, times(2)).liveDocumentCount(TENANT, index);
    }

    /** #2869: paused since the list was read, an index is not counted, and its worker starts nothing; both do on its return. */
    @Test
    void a_tenant_paused_since_the_list_was_read_is_left_alone() throws Exception {
        String index = threeCustomers();
        ProjectionSink sink = holding(5);
        SearchProjectionWorker started = ClientProxy.unwrap(worker);
        TenantPause.pause(adminDs, TENANT);
        try {
            tick(check, sink, index, "ready");
            verify(sink, never()).liveDocumentCount(TENANT, index);
            assertThat(started.paused.test(TENANT)).isTrue();
            TenantPause.resume(adminDs, TENANT);
            tick(check, sink, index, "ready");
            assertThat(reasons(index)).containsExactly("ALL " + SearchProjectionCountCheck.REASON);
            assertThat(started.paused.test(TENANT)).isFalse();
        } finally {
            TenantPause.forget(adminDs, TENANT);
        }
    }

    private void tick(SearchProjectionCountCheck own, ProjectionSink sink, String index, String status) {
        own.tick(sink, Map.of(TENANT, Map.of("counted" + n, List.of(index))),
            Map.of(TENANT, Map.of(index, new SearchProjectionState(TENANT, index, "fake", "1", 0, status, 0, null))));
    }

    private String threeCustomers() throws Exception {
        String table = "t_count_" + n;
        createTable(adminDs, TENANT, table, "src_code text, src_name text");
        yaml(TENANT).body(matchEntityYaml("Counted" + n, table)).post("/api/entities/apply").then().statusCode(200);
        String index = index("Counted" + n, "name");
        exec(adminDs, "INSERT INTO connector." + table + " (tenant_id, src_code, src_name) VALUES (" + TENANT + ", 'C-1', 'a'), ("
            + TENANT + ", 'C-2', 'b'), (" + TENANT + ", 'C-3', 'c')");
        return index;
    }

    /** A new index, its apply's own mark drained as its first build would. */
    private String index(String entity, String field) throws Exception {
        String index = unique("count-check-");
        yaml(TENANT).body(searchIndexYaml(index, entity, field)).post("/api/search-indexes/apply").then().statusCode(200);
        markStore.deleteAllFor(TENANT, index);
        return index;
    }

    private static ProjectionSink holding(long documents) {
        ProjectionSink sink = mock(ProjectionSink.class);
        when(sink.name()).thenReturn("fake");
        when(sink.liveDocumentCount(anyLong(), anyString())).thenReturn(documents);
        return sink;
    }

    private List<String> reasons(String index) {
        return Jdbc.query(adminDs, "reasons", "SELECT mark_kind || ' ' || reason FROM core.search_projection_mark "
            + "WHERE tenant_id = ? AND search_index = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, index);
            }, rs -> rs.getString(1));
    }
}
