package io.lumnik.hub.workflow.entry;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.consumer.BatchProcessor;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.awaitDecided;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: an entry's epoch — a silent baseline after the runs in flight at the apply, then a catch-up of what its snapshot
 * did not see — and what restarts one (export-on-workflow-entry spec §5, §8, §14).
 */
@QuarkusTest
class WorkflowEntryBaselineIT {

    private static final long TENANT = 7331;
    private static final String NAME = "t_entry_baseline_it";
    private static final String TABLE = "connector." + NAME;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000000007331");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000000007332");
    private static final UUID GLOB_CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000000007333");
    private static final UUID GLOB_ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000000007334");
    private static final MappingTarget.Table SPEC = new MappingTarget.Table("connector", NAME, true,
        MappingTarget.OnConflict.SKIP, List.of(), false, List.of("loading_no"));

    private static final String YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Workflow
        metadata: { name: loading }
        spec:
          scope: logistics
          provenance: declared
          on: { table: %s, column: status, key: loading_no }
          states:
            - { code: PREPARING, initial: true }
            - { code: READY, aliases: [Prêt] }
            - { code: SHIPPED, terminal: true }
          entries:
            - { name: ready-to-ship, states: [READY, SHIPPED] }
        """.formatted(TABLE);

    @Inject EntryBaseline baseline;
    @Inject WorkflowEntryConsumer consumer;
    @Inject WorkflowRegistry registry;
    @Inject SchemaCardStore cards;
    @Inject DynamicTableWriter dynamic;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** One hand tick, once every event written so far is decided: another consumer's sweep may hold them back. */
    private void tick() {
        awaitDecided(adminDs);
        consumer.tick();
    }

    @BeforeEach
    void clean() {
        cleanup();
        cards.save(TENANT, "registry", new SchemaCard("logistics", List.of()));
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
        execSql(adminDs, "DELETE FROM connector.connector_run WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.connector_endpoint WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.connector WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DROP TABLE IF EXISTS " + TABLE);
        execSql(adminDs, "DROP TRIGGER IF EXISTS it2232_boom ON core.workflow_entry_doc");
        execSql(adminDs, "DROP FUNCTION IF EXISTS core.it2232_boom()");
        execSql(adminDs, "DELETE FROM core.event_dead_letter WHERE tenant_id = " + TENANT);
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

    private RequestSpecification asIntegrator() {
        return given().config(YamlBody.CONFIG).header("X-Tenant-ID", String.valueOf(TENANT)).header("X-User-ID", "1");
    }

    private void apply(String yaml) {
        asIntegrator().contentType("application/yaml").body(yaml).when().post("/api/workflows/apply")
            .then().statusCode(200);
    }

    private void enabled(boolean on) {
        asIntegrator().contentType("application/json").body("{\"enabled\":" + on + "}")
            .when().put("/api/workflows/loading/enabled").then().statusCode(200);
    }

    private void write(Object key, String status) {
        Map<String, Object> row = Map.of("loading_no", key, "status", status);
        String hash = "h_" + UUID.nameUUIDFromBytes(new TreeMap<>(row).toString().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> sys = Map.of("_row_hash", hash, "_tenant", TENANT, "_mapping", "entry_" + NAME,
            "_run_id", UUID.randomUUID(), "_mapping_version", 1, "_source", "test");
        runInTxAsSystem(utx, () -> dynamic.write(SPEC, List.of(row), List.of(sys), TENANT));
    }

    private String watch(String column) {
        return Jdbc.queryOne(adminDs, "watch", "SELECT " + column + "::text FROM core.workflow_entry_watch "
                + "WHERE tenant_id = ? AND workflow_name = 'loading' AND entry_name = 'ready-to-ship'",
            ps -> ps.setLong(1, TENANT), rs -> rs.getString(1)).orElse(null);
    }

    private List<String> docs() {
        return Jdbc.query(adminDs, "docs", "SELECT doc_key || ':' || state || ':' || coalesce(last_state, '-') "
            + "FROM core.workflow_entry_doc WHERE tenant_id = ? ORDER BY doc_key", ps -> ps.setLong(1, TENANT),
            rs -> rs.getString(1));
    }

    /** {@code doc_key:entry_seq:from_state} of each entry written, in order. */
    private List<String> entered() {
        return Jdbc.query(adminDs, "entered", "SELECT (payload->>'doc_key') || ':' || (payload->>'entry_seq') || ':' "
            + "|| coalesce(payload->>'from_state', '-') FROM core.event_outbox WHERE tenant_id = ? "
            + "AND event_type LIKE 'workflow.entered.%' ORDER BY id", ps -> ps.setLong(1, TENANT),
            rs -> rs.getString(1));
    }

    private WorkflowGraph graph() {
        return registry.withEntries(TENANT, TABLE::equals).get(0);
    }

    // ── the stories ──────────────────────────────────────────────────────────────────────────────

    @Test
    void the_baseline_writes_one_row_per_document() {
        write(1L, "READY");
        write(2L, "PREPARING");
        write(3L, "Prët");
        apply(YAML);
        baseline.sweep();

        assertThat(watch("state")).isEqualTo("OBSERVING");
        assertThat(docs()).containsExactly("1:INSIDE:READY", "2:OUTSIDE:PREPARING", "3:UNKNOWN:-");
    }

    @Test
    void already_ready_at_apply_is_silent() {
        write(42L, "READY");
        apply(YAML);
        baseline.sweep();
        tick();

        assertThat(entered()).isEmpty();
    }

    @Test
    void preparing_at_baseline_then_ready_cites_preparing() {
        write(42L, "PREPARING");
        apply(YAML);
        baseline.sweep();
        write(42L, "READY");
        tick();

        assertThat(entered()).containsExactly("42:1:PREPARING");
    }

    @Test
    void undeclared_at_baseline_then_ready_is_silent_first_seen_later_enters() {
        write(42L, "Prët");
        apply(YAML);
        baseline.sweep();
        write(42L, "READY");          // unknown since the baseline: it may have been ready all along (§15.2)
        write(43L, "Prët");           // first seen after the baseline: never observed inside
        write(43L, "READY");
        tick();

        assertThat(entered()).containsExactly("43:1:-");
    }

    @Test
    void a_write_after_the_snapshot_is_caught_up_a_write_before_is_not() {
        write(42L, "PREPARING");
        apply(YAML);
        write(44L, "READY");          // before the snapshot: the baseline holds it
        tick();                       // the watch is unknown: the consumer passes both events
        WorkflowGraph g = graph();
        String snapshot = baseline.takeBaseline(TENANT, g, g.entries().get(0)).orElseThrow();
        write(42L, "READY");          // after the snapshot, before the catch-up
        tick();                       // passed while unknown
        baseline.catchUp(TENANT, g, g.entries().get(0), snapshot);

        assertThat(watch("state")).isEqualTo("OBSERVING");
        assertThat(entered()).containsExactly("42:1:PREPARING");
    }

    @Test
    void a_run_in_flight_at_apply_is_awaited() {
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) VALUES ('" + CONNECTOR
            + "', " + TENANT + ", 'erp', 'jdbc-generic', '{}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + ENDPOINT + "', '" + CONNECTOR + "', " + TENANT + ", 'loading', '/', '{\"name\":\""
            + NAME.substring(2) + "\",\"pk_columns\":[\"loading_no\"]}'::jsonb)");
        UUID run = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at) VALUES ('" + run + "', " + TENANT + ", '" + CONNECTOR + "', '"
            + ENDPOINT + "', 'Running', 'Full', 'test', now())");
        apply(YAML);
        // the runs to wait for are asked by the sweep, after the apply committed: a run starting before the commit
        // read the gate without the entry, and must be awaited (code review)
        assertThat(watch("awaited_runs")).isNull();

        baseline.sweep();
        assertThat(watch("awaited_runs")).contains(run.toString());
        assertThat(watch("state")).isEqualTo("UNKNOWN");
        assertThat(watch("baseline_snapshot")).isNull();

        execSql(adminDs, "UPDATE connector.connector_run SET status = 'Completed', ended_at = now() WHERE id = '"
            + run + "'");
        baseline.sweep();
        assertThat(watch("state")).isEqualTo("OBSERVING");
    }

    @Test
    void a_purge_then_reingest_is_nothing() {
        write(42L, "READY");
        apply(YAML);
        baseline.sweep();
        execSql(adminDs, "DELETE FROM " + TABLE + " WHERE tenant_id = " + TENANT);
        write(42L, "READY");
        tick();

        assertThat(entered()).isEmpty();
    }

    @Test
    void enable_starts_an_epoch() {
        apply(YAML);
        baseline.sweep();
        enabled(false);
        write(42L, "READY");          // not observed while disabled
        enabled(true);
        assertThat(watch("state")).isEqualTo("UNKNOWN");
        assertThat(watch("baseline_cause")).isEqualTo("the workflow was enabled");
        baseline.sweep();
        tick();

        assertThat(entered()).isEmpty();
        assertThat(docs()).containsExactly("42:INSIDE:READY");
    }

    @Test
    void rm_keeps_the_counter_and_readd_continues() {
        apply(YAML);
        baseline.sweep();
        write(42L, "READY");
        tick();
        asIntegrator().when().delete("/api/workflows/loading").then().statusCode(204);
        assertThat(watch("state")).isNull();

        apply(YAML);
        baseline.sweep();
        write(42L, "PREPARING");
        write(42L, "READY");
        tick();

        assertThat(entered()).containsExactly("42:1:-", "42:2:PREPARING");
    }

    @Test
    void a_glob_writer_added_later_suspends_without_any_event_then_the_fix_starts_an_epoch() {
        apply(YAML);
        baseline.sweep();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) VALUES ('"
            + GLOB_CONNECTOR + "', " + TENANT + ", 'drops', 'csv-file', "
            + "'{\"transport\":{\"kind\":\"local\",\"path\":\"in/*.csv\"}}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + GLOB_ENDPOINT + "', '" + GLOB_CONNECTOR + "', " + TENANT + ", 'default', '/', "
            + "'{\"name\":\"" + NAME.substring(2) + "\"}'::jsonb)");
        baseline.sweep();
        assertThat(watch("state")).isEqualTo("SUSPENDED");
        assertThat(watch("reason")).isEqualTo("spec.entries: endpoint 'drops/default' writes " + TABLE
            + " without seeing a document come back (reads several files, or a remote one not declared a snapshot, without a key)"
            + " — declare a key on it, read one local file, or declare one remote file refresh.snapshot (a full refresh)");

        execSql(adminDs, "DELETE FROM connector.connector_endpoint WHERE id = '" + GLOB_ENDPOINT + "'");
        baseline.sweep();
        assertThat(watch("state")).isEqualTo("OBSERVING");
        assertThat(watch("baseline_cause")).isEqualTo("the table sees a document come back again");
        assertThat(entered()).isEmpty();
    }

    /** A table whose name the source spelled with capitals: the baseline still reads it (to_regclass would not). */
    @Test
    void a_mixed_case_table_is_read_by_the_baseline() {
        execSql(adminDs, "CREATE TABLE connector.\"t_Entry_Mixed\" (id BIGSERIAL PRIMARY KEY, tenant_id BIGINT NOT NULL, "
            + "_ingested_at TIMESTAMPTZ NOT NULL DEFAULT now(), loading_no TEXT, status TEXT)");
        try {
            execSql(adminDs, "INSERT INTO connector.\"t_Entry_Mixed\" (tenant_id, loading_no, status) VALUES ("
                + TENANT + ", '42', 'READY')");
            apply(YAML.replace(TABLE, "connector.t_Entry_Mixed"));
            baseline.sweep();

            assertThat(watch("state")).isEqualTo("OBSERVING");
            assertThat(docs()).containsExactly("42:INSIDE:READY");
        } finally {
            execSql(adminDs, "DROP TABLE IF EXISTS connector.\"t_Entry_Mixed\"");
        }
    }

    /** An enable sent to an enabled Workflow changes nothing: its entries keep observing (code review). */
    @Test
    void enabling_an_enabled_workflow_keeps_its_epoch() {
        apply(YAML);
        baseline.sweep();
        enabled(true);

        assertThat(watch("state")).isEqualTo("OBSERVING");
    }

    // ── the final review's findings ──────────────────────────────────────────────────────────────

    /** A sweep holding a graph read before an apply reconciles the manifest as it is now, never the old one. */
    @Test
    void a_sweep_reads_the_manifest_as_it_is_now() {
        apply(YAML);
        baseline.sweep();
        WorkflowGraph stale = graph();
        apply(YAML.replace("{ code: PREPARING, initial: true }", "{ code: PREPARING, initial: true, aliases: [Prep] }"));
        baseline.sweep(TENANT, stale);

        assertThat(watch("fingerprint")).contains("prep");
    }

    /** #2869: a sweep holding the graph of a tenant paused since takes no starting point; it is taken at the return. */
    @Test
    void a_sweep_leaves_a_tenant_paused_since_it_was_listed() {
        apply(YAML);
        WorkflowGraph listed = graph();
        TenantPause.pause(adminDs, TENANT);
        try {
            baseline.sweep(TENANT, listed);
            assertThat(watch("state")).isNotEqualTo("OBSERVING");

            TenantPause.resume(adminDs, TENANT);
            baseline.sweep(TENANT, listed);
            assertThat(watch("state")).isEqualTo("OBSERVING");
        } finally {
            TenantPause.forget(adminDs, TENANT);
        }
    }

    /** A sweep holding the graph of a Workflow removed since never brings its watch back. */
    @Test
    void a_sweep_never_brings_back_a_removed_workflow() {
        apply(YAML);
        baseline.sweep();
        WorkflowGraph stale = graph();
        asIntegrator().when().delete("/api/workflows/loading").then().statusCode(204);
        baseline.sweep(TENANT, stale);

        assertThat(watch("state")).isNull();
    }

    /** The consumer never waits for a baseline holding an entry's watch: an unknown entry is skipped, unlocked. */
    @Test
    void the_consumer_does_not_wait_for_a_baseline() throws Exception {
        apply(YAML);
        write(42L, "READY");
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            try (Statement st = held.createStatement()) {
                st.execute("SELECT 1 FROM core.workflow_entry_watch WHERE tenant_id = " + TENANT + " FOR UPDATE");
                CompletableFuture.runAsync(consumer::tick, TestThreads.OWN).get(20, TimeUnit.SECONDS);
            } finally {
                held.rollback();
            }
        }
        assertThat(entered()).isEmpty();
    }

    /** An event the catch-up cannot evaluate is a dead letter; the others are evaluated and the entry observes. */
    @Test
    void a_failing_event_in_the_catch_up_is_a_dead_letter() {
        execSql(adminDs, "CREATE FUNCTION core.it2232_boom() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            + "IF NEW.doc_key = 'BOOM' THEN RAISE EXCEPTION 'refused by the test'; END IF; RETURN NEW; END $$");
        execSql(adminDs, "CREATE TRIGGER it2232_boom BEFORE INSERT OR UPDATE ON core.workflow_entry_doc "
            + "FOR EACH ROW EXECUTE FUNCTION core.it2232_boom()");
        write("42", "PREPARING");     // a text key: BOOM must fit the column
        apply(YAML);
        WorkflowGraph g = graph();
        String snapshot = baseline.takeBaseline(TENANT, g, g.entries().get(0)).orElseThrow();
        write("BOOM", "READY");
        write("42", "READY");
        tick();
        baseline.catchUp(TENANT, g, g.entries().get(0), snapshot);

        assertThat(watch("state")).isEqualTo("OBSERVING");
        assertThat(entered()).containsExactly("42:1:PREPARING");
        assertThat(Jdbc.exists(adminDs, "letter", "SELECT 1 FROM core.event_dead_letter WHERE tenant_id = ? "
            + "AND consumer_name = 'workflow-entries' AND target_key = 'workflow:loading'",
            ps -> ps.setLong(1, TENANT))).isTrue();
    }

    /**
     * A batch that read the Workflow's graph before it was disabled publishes nothing after: the disable closes the
     * entries in its own transaction, whoever holds the graph (another replica, this batch's cache).
     */
    @Test
    void a_disabled_workflow_publishes_nothing_even_from_a_batch_that_read_it_before() {
        apply(YAML);
        baseline.sweep();
        write(42L, "PREPARING");
        write(42L, "READY");          // both carried: the Workflow is still enabled when they are written
        List<EventOutboxRow> events = Jdbc.query(adminDs, "events", "SELECT to_jsonb(o)::text FROM core.event_outbox o "
                + "WHERE tenant_id = ? AND event_type = 'data.row.changed' ORDER BY xact_id, id",
            ps -> ps.setLong(1, TENANT), rs -> EventOutboxRow.restored(rs.getString(1)));
        BatchProcessor batch = consumer.batchProcessor();
        batch.accept(events.get(0));  // the batch now holds the graph
        enabled(false);
        batch.accept(events.get(1));

        assertThat(entered()).isEmpty();
        assertThat(watch("state")).isEqualTo("SUSPENDED");
        assertThat(watch("reason")).isEqualTo("the workflow is disabled");
    }
}
