package io.lumnik.hub.workflow.entry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.OutboxKey;
import io.lumnik.hub.testsupport.ScopeMove;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowManifestStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static io.lumnik.hub.testsupport.EventItSupport.awaitDecided;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: the consumer {@code workflow-entries} turns every version the hub wrote into the entries it makes, in order,
 * however late it reads them (export-on-workflow-entry spec §6, §7, §9, §14).
 */
@QuarkusTest
class WorkflowEntryConsumerIT {

    private static final long TENANT = 7321;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject WorkflowEntryConsumer consumer;
    @Inject WorkflowManifestStore store;
    @Inject DynamicTableWriter dynamic;
    @Inject DynamicTableRegistry registry;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final WorkflowManifestParser parser = new WorkflowManifestParser();
    private final List<String> made = new ArrayList<>();

    /** One hand tick, once every event written so far is decided: another consumer's sweep may hold them back. */
    private void tick() {
        awaitDecided(adminDs);
        consumer.tick();
    }

    @BeforeEach
    void clean() {
        cleanup();
        // the consumer reads from now on: what other tests left in the outbox is not this test's business
        execSql(adminDs, "UPDATE core.event_consumer c SET last_xact_id = d.xact_id, last_event_id = d.id "
            + "FROM (SELECT xact_id, id FROM core.event_outbox WHERE xact_id < "
            + "pg_snapshot_xmin(pg_current_snapshot())::text::bigint ORDER BY xact_id DESC, id DESC LIMIT 1) d "
            + "WHERE c.consumer_name = 'workflow-entries'");
    }

    @AfterEach
    void cleanup() {
        execSql(adminDs, "DELETE FROM core.workflow_entry_watch WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM core.workflow_entry_counter WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id = " + TENANT);
        for (String table : made) execSql(adminDs, "DROP TABLE IF EXISTS " + table);
        made.clear();
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

    private static String manifest(String name, String table, String key, String column, String entry,
                                   String states) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: %s }
            spec:
              scope: logistics
              provenance: declared
              on: { table: %s, column: %s, key: %s }
              states:
                - { code: PREPARING, initial: true }
                - { code: READY, aliases: [Prêt] }
                - { code: SHIPPED, terminal: true }
                - { code: OPEN }
                - { code: DONE }
              entries:
                - { name: %s, states: %s }
            """.formatted(name, table, column, key, entry, states);
    }

    /** A Workflow with one entry, already observing: its baseline is an empty table, taken now. */
    private void watch(String name, String table, String key, String column, String entry, String states) {
        String yaml = manifest(name, table, key, column, entry, states);
        WorkflowManifest m = parser.parse(yaml);
        store.upsert(TENANT, m, yaml, null);
        WorkflowGraph g = WorkflowGraph.from(m);
        Jdbc.transaction(adminDs, "watch", c -> {
            EntryStore.start(c, TENANT, name, entry, EntryFingerprint.of(g, m.entries().get(0)), "a new entry");
            String snapshot = Jdbc.queryOne(c, "snapshot", "SELECT pg_current_snapshot()::text", ps -> { },
                rs -> rs.getString(1)).orElseThrow();
            EntryStore.baselined(c, TENANT, name, entry, snapshot);
            EntryStore.observe(c, TENANT, name, entry);
        });
    }

    private MappingTarget.Table table(String key) {
        String name = "t_entry_" + System.nanoTime();
        made.add("connector." + name);
        return new MappingTarget.Table("connector", name, true, MappingTarget.OnConflict.SKIP, List.of(), false,
            List.of(key));
    }

    private static String fqn(MappingTarget.Table t) {
        return t.schema() + "." + t.name();
    }

    private void write(MappingTarget.Table spec, Map<String, Object> row) {
        // a hash of the content, as the reader computes one: the same content, the same hash, whatever the key's length
        String hash = "h_" + UUID.nameUUIDFromBytes(new TreeMap<>(row).toString().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> sys = Map.of("_row_hash", hash, "_tenant", TENANT, "_mapping", "entry_" + spec.name(),
            "_run_id", UUID.randomUUID(), "_mapping_version", 1, "_source", "test");
        runInTxAsSystem(utx, () -> dynamic.write(spec, List.of(row), List.of(sys), TENANT));
    }

    private void write(MappingTarget.Table spec, Object key, String status) {
        write(spec, Map.of("loading_no", key, "status", status));
    }

    /** The entries written for the tenant, in the order they were: each payload, with its envelope beside it. */
    private List<Map<String, Object>> entered() {
        return Jdbc.query(adminDs, "entered", "SELECT payload::text, event_type, dedup_key, entity, entity_key, source "
            + "FROM core.event_outbox WHERE tenant_id = ? AND event_type LIKE 'workflow.entered.%' ORDER BY id",
            ps -> ps.setLong(1, TENANT), rs -> {
                Map<String, Object> e = new HashMap<>(parse(rs.getString(1)));
                e.put("_type", rs.getString(2));
                e.put("_dedup", rs.getString(3));
                e.put("_entity", rs.getString(4));
                e.put("_entity_key", rs.getString(5));
                e.put("_source", rs.getString(6));
                return e;
            });
    }

    private static Map<String, Object> parse(String json) {
        try {
            return JSON.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ── the stories ──────────────────────────────────────────────────────────────────────────────

    @Test
    void preparing_then_ready_is_one_entry() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "PREPARING");
        tick();
        write(t, 42L, "READY");
        tick();

        assertThat(entered()).hasSize(1).first().satisfies(e -> {
            assertThat(e).containsEntry("entry_seq", 1).containsEntry("from_state", "PREPARING")
                .containsEntry("state", "READY").containsEntry("doc_key", "42");
        });
    }

    @Test
    void preparing_then_shipped_enters() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "PREPARING");
        write(t, 42L, "SHIPPED");
        tick();

        assertThat(entered()).singleElement().satisfies(e -> assertThat(e).containsEntry("state", "SHIPPED"));
    }

    @Test
    void ready_then_shipped_is_nothing_more() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "READY");
        write(t, 42L, "SHIPPED");
        tick();

        assertThat(entered()).singleElement().satisfies(e -> assertThat(e).containsEntry("state", "READY"));
    }

    @Test
    void first_seen_ready_after_the_baseline_enters() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 43L, "READY");
        tick();

        assertThat(entered()).singleElement().satisfies(e -> {
            assertThat(e).containsEntry("entry_seq", 1).containsEntry("state", "READY");
            assertThat(e.get("from_state")).isNull();
        });
    }

    @Test
    void a_return_enters_again() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "READY");
        write(t, 42L, "PREPARING");
        write(t, 42L, "READY");
        tick();

        assertThat(entered()).extracting(e -> e.get("entry_seq")).containsExactly(1, 2);
    }

    @Test
    void both_runs_read_late_still_enter_once() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "READY");      // a keyed table: this version is replaced by the next before anyone reads it
        write(t, 42L, "PREPARING");
        tick();

        assertThat(entered()).singleElement().satisfies(e -> assertThat(e).containsEntry("entry_seq", 1));
    }

    @Test
    void a_replayed_letter_after_a_newer_version_is_nothing() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "READY");
        write(t, 42L, "PREPARING");
        tick();
        String first = Jdbc.queryOne(adminDs, "first", "SELECT to_jsonb(o)::text FROM core.event_outbox o "
                + "WHERE tenant_id = ? AND event_type = 'data.row.changed' ORDER BY xact_id, id LIMIT 1",
            ps -> ps.setLong(1, TENANT), rs -> rs.getString(1)).orElseThrow();

        consumer.replay(EventOutboxRow.restored(parse(first)), "workflow:loading");

        assertThat(entered()).hasSize(1);
    }

    @Test
    void ten_loadings_ten_events() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        for (long k = 1; k <= 10; k++) write(t, k, "READY");
        tick();

        assertThat(entered()).extracting(e -> e.get("doc_key"))
            .containsExactlyInAnyOrder("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
    }

    @Test
    void a_dirty_spelling_between_two_readys_is_nothing() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "READY");
        write(t, 42L, "Prët");
        write(t, 42L, "READY");
        tick();

        assertThat(entered()).hasSize(1);
    }

    @Test
    void the_event_survives_a_late_consumer() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "PREPARING");
        write(t, 42L, "READY");
        write(t, 44L, "READY");
        tick();               // the first read happens after every write: nothing was lost meanwhile

        assertThat(entered()).extracting(e -> e.get("doc_key")).containsExactly("42", "44");
    }

    /**
     * Another consumer's sweep, open while the versions are written, holds them undecided: the hand tick waits for it
     * rather than reading nothing (the release proof read an empty list here).
     */
    @Test
    void a_sweep_open_elsewhere_delays_the_read_and_loses_nothing() throws Exception {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        Connection sweep = adminDs.getConnection();
        sweep.setAutoCommit(false);
        try (Statement st = sweep.createStatement()) {
            st.execute("SELECT txid_current()");   // it holds an xid, as a sweep that wrote does
        }
        CompletableFuture<Void> ends = CompletableFuture.runAsync(() -> {
            try (sweep) {
                Thread.sleep(1500);
                sweep.rollback();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, TestThreads.OWN);
        write(t, 42L, "READY");
        write(t, 44L, "READY");
        tick();
        ends.get();

        assertThat(entered()).extracting(e -> e.get("doc_key")).containsExactly("42", "44");
    }

    @Test
    void two_workflows_on_one_table_read_their_own_columns() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        watch("loading-ref", fqn(t), "ref", "state", "closed", "[DONE]");
        write(t, Map.of("loading_no", 42L, "status", "PREPARING", "ref", "R-1", "state", "OPEN"));
        write(t, Map.of("loading_no", 42L, "status", "PREPARING", "ref", "R-1", "state", "DONE"));
        tick();

        assertThat(entered()).singleElement().satisfies(e -> {
            assertThat(e).containsEntry("_type", "workflow.entered.loading-ref.closed").containsEntry("doc_key", "R-1");
        });
    }

    @Test
    void a_long_key_is_bounded_in_entity_key_and_whole_in_the_payload() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        String key = "L-" + "x".repeat(248);
        write(t, key, "READY");
        tick();

        assertThat(entered()).singleElement().satisfies(e -> {
            assertThat(e).containsEntry("doc_key", key).containsEntry("_entity_key", OutboxKey.bounded(key));
        });
    }

    @Test
    void a_blank_key_is_not_watched() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, "   ", "READY");
        tick();

        assertThat(entered()).isEmpty();
    }

    @Test
    void the_event_shape() {
        MappingTarget.Table t = table("loading_no");
        watch("loading", fqn(t), "loading_no", "status", "ready-to-ship", "[READY, SHIPPED]");
        write(t, 42L, "READY");
        tick();

        Map<String, Object> e = entered().get(0);
        assertThat(e.keySet()).filteredOn(k -> !k.startsWith("_")).containsExactlyInAnyOrder("workflow", "entry",
            "doc_key", "entry_seq", "state", "from_state", "definition", "observed_at", "source_event");
        assertThat(e).containsEntry("_type", "workflow.entered.loading.ready-to-ship")
            .containsEntry("_entity", fqn(t)).containsEntry("_source", "workflow:loading")
            .containsEntry("workflow", "loading").containsEntry("entry", "ready-to-ship");
        assertThat((String) e.get("_dedup")).matches("workflow-entered:" + TENANT
            + ":loading:ready-to-ship:[0-9a-f]{64}:1");
        assertThat((String) e.get("definition")).matches("sha256:[0-9a-f]{64}");
    }

    /** #2761 review: a connector of another scope starts writing the table while an entry is published: it waits. */
    @Test
    void a_writer_out_of_the_scope_waits_for_the_entry_being_published() throws Exception {
        MappingTarget.Table spec = table("loading_no");
        watch("loading", fqn(spec), "loading_no", "status", "ready", "[READY]");
        write(spec, "L-1", "PREPARING");
        tick();
        write(spec, "L-1", "READY");
        UUID stranger = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, org_id, name, type_id, config, tags) VALUES ('" + stranger
            + "', " + TENANT + ", 0, 'stranger', 'csv-file', '{}', '{lab}')");
        try {
            assertThat(ScopeMove.waits(adminDs, "SELECT 1 FROM core.workflow_entry_watch WHERE tenant_id = " + TENANT
                + " FOR UPDATE", this::tick, c -> registry.register(c, TENANT, "stranger", spec.schema(), spec.name(),
                    Map.of("status", "TEXT"), stranger))).isTrue();
            assertThat(entered()).as("published before the move").hasSize(1);
        } finally {
            execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE connector_id = '" + stranger + "'");
            execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + stranger + "'");
        }
    }
}
