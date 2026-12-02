package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.workflow.entry.EntryBaseline;
import io.lumnik.hub.workflow.entry.EntryTestTicks;
import io.lumnik.hub.workflow.entry.WorkflowEntryConsumer;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.lumnik.hub.testsupport.EventItSupport.awaitDecided;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2233 case 12, end to end: ten loadings enter in one write — the writer carries their versions, the Workflow's
 * consumer writes ten facts, the Export's consumer reserves ten deliveries, and the drainer delivers ten files, one
 * after another, in the order the loadings were written.
 */
@QuarkusTest
class ExportOnEntryEndToEndIT extends ExportEntryITSupport {

    private static final String NAME = "t_eoe_loadings";
    private static final MappingTarget.Table LOADINGS = new MappingTarget.Table("connector", NAME, true,
        MappingTarget.OnConflict.SKIP, List.of(), false, List.of("loading_no"));

    @Inject DynamicTableWriter dynamic;
    @Inject UserTransaction utx;
    @Inject EntryBaseline baseline;
    @Inject WorkflowEntryConsumer entries;

    @AfterEach
    void dropTheLoadings() {
        for (String sql : List.of("DELETE FROM core.workflow_entry_watch WHERE tenant_id = ?",
                "DELETE FROM core.workflow_entry_doc WHERE tenant_id = ?",
                "DELETE FROM core.workflow_entry_counter WHERE tenant_id = ?",
                "DELETE FROM connector.dynamic_table WHERE tenant_id = ?"))
            Jdbc.update(adminDs, "clean", sql, ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "drop", "DROP TABLE IF EXISTS connector." + NAME, ps -> {});
    }

    /** One write of every loading of {@code keys} at {@code status}, in that order. */
    private void write(List<String> keys, String status) {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> sys = new ArrayList<>();
        UUID run = UUID.randomUUID();
        for (String key : keys) {
            Map<String, Object> row = Map.of("loading_no", key, "status", status);
            rows.add(row);
            sys.add(Map.of("_row_hash", "h_" + UUID.nameUUIDFromBytes(
                    new TreeMap<>(row).toString().getBytes(StandardCharsets.UTF_8)),
                "_tenant", TENANT, "_mapping", "entry_" + NAME, "_run_id", run, "_mapping_version", 1,
                "_source", "test"));
        }
        runInTxAsSystem(utx, () -> dynamic.write(LOADINGS, rows, sys, TENANT));
    }

    /** Sweeps until the entry observes: its epoch starts, waits for no run, takes its baseline. */
    private void observing() {
        for (int i = 0; i < 5; i++) {
            EntryTestTicks.sweep(baseline);
            String state = Jdbc.queryOne(adminDs, "watch", "SELECT state FROM core.workflow_entry_watch "
                    + "WHERE tenant_id = ? AND workflow_name = 'loading' AND entry_name = 'ready-to-ship'",
                ps -> ps.setLong(1, TENANT), rs -> rs.getString(1)).orElse(null);
            if ("OBSERVING".equals(state)) return;
        }
        throw new AssertionError("the entry never observed");
    }

    @Test
    void ten_loadings_entering_in_one_write_leave_one_after_another_in_order() throws Exception {
        List<String> keys = IntStream.rangeClosed(1, 10).mapToObj(i -> String.format("L%02d", i)).toList();
        write(keys, "PREPARING");
        observing();   // the entry observes from here
        for (String k : keys) parcel(k, "P" + k, "1");

        write(keys, "READY");
        awaitDecided(adminDs);
        EntryTestTicks.tick(entries);
        awaitDecided(adminDs);
        consumer.tick();
        drainAll();

        List<String> reserved = Jdbc.query(adminDs, "reserved", "SELECT doc_key FROM connector.export_obligation "
            + "WHERE tenant_id = ? ORDER BY event_xact, event_id", ps -> ps.setLong(1, TENANT), rs -> rs.getString(1));
        assertThat(reserved).as("one delivery per loading, in the order they were written").isEqualTo(keys);
        List<ExportRunView> runs = runs();
        assertThat(runs).extracting(ExportRunView::docKey).as("delivered in that order").isEqualTo(keys);
        assertThat(runs).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(r.entrySeq()).as("each loading's first entry").isEqualTo(1L);
        });
        for (int i = 1; i < runs.size(); i++)
            assertThat(runs.get(i).startedAt()).as("one after another").isAfterOrEqualTo(runs.get(i - 1).endedAt());
        for (String k : keys) assertThat(remote(path("loading-" + k + "-1.csv"))).as(k).isNotNull();
    }
}
