package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2287: a Process on rows decides when its row ENTERS the condition, stays silent while it stays inside, and is
 * re-armed once it is seen outside. Two Processes on one orders table: one on the Entity fused over it (its subject is
 * the order number), one on the table itself (its subject is the row's id).
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowEntryIT {

    private static final String ON_ENTITY = "decision.ree-entity";
    private static final String ON_TABLE = "decision.ree-table";
    private static final String VIEW = "connector.v_reeorder";
    private static final FusedRowReader.FusedView FUSED = new FusedRowReader.FusedView(VIEW, List.of("num"), List.of("text"));

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowSubjectSweep sweep;
    @Inject FusedRowReader fused;
    @Inject ProcessConsumer consumer;

    private static final String ENTITY = """
        kind: Entity
        name: ReeOrder
        match: [num]
        scopes: [ree]
        sources:
          - table: t_ree_orders
            map: { num: num, status: status, amount: amount }
        """;

    private static String process(String name, String table, String type) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: ree
              on: { event: data.row.changed, table: %s }
              when: [ "status=ACCEPTEE", "amount>100" ]
              emit: { type: %s, message: "{num} accepted over 100", key: num }
            """.formatted(name, table, type);
    }

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @BeforeEach
    void seed() {
        exec("DELETE FROM core.process_manifest WHERE name IN ('ree-entity', 'ree-table', 'ree-other', 'ree-broken', 'ree-z', 'reea')");
        exec("DELETE FROM core.event_dead_letter WHERE target_key IN ('process:ree-entity', 'process:ree-broken')");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-ree' OR event_type IN ('" + ON_ENTITY + "', '" + ON_TABLE + "')");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id = 'ree-orders'");
        exec("DROP VIEW IF EXISTS connector.\"v_reeorder\"");
        TestTables.dropHeld(adminDs, "connector", "t_ree_orders");
        // as a dynamic table is: its own id, its hash; amount numeric so the condition compares a number
        exec("CREATE TABLE connector.t_ree_orders (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
           + "num text, status text, amount numeric)");
        exec("ALTER TABLE connector.t_ree_orders ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector.t_ree_orders"
           + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector.t_ree_orders TO lumnik_app, lumnik_readonly");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (1, 'ree-orders', 'connector', 't_ree_orders', '{}'::jsonb)");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply").then().statusCode(200);
        manifest("ree-entity", "connector.v_reeorder", ON_ENTITY);
        manifest("ree-table", "connector.t_ree_orders", ON_TABLE);
    }

    private void manifest(String name, String table, String type) {
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, '"
           + name + "', '" + process(name, table, type).replace("'", "''") + "', 'ree', '" + table + "', '" + type + "')");
        RowWatchFixture.observing(adminDs, 1, name);
    }

    /** A row written, and its event: what an ingestion run does. */
    private void write(String sql, String hash) {
        exec(sql);
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (1, 'data.row.changed', 'it-ree', 'connector.t_ree_orders', '" + hash + "', "
           + "'{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
        awaitSwept();
    }

    private void insert(String num, String status, String amount, String hash) {
        write("INSERT INTO connector.t_ree_orders (tenant_id, _row_hash, num, status, amount) VALUES (1, '" + hash + "', '"
            + num + "', '" + status + "', " + amount + ")", hash);
    }

    /** A keyed table's upsert: the same row, its id kept, its content and hash changed. */
    private void update(String num, String status, String amount, String hash) {
        write("UPDATE connector.t_ree_orders SET _row_hash = '" + hash + "', status = '" + status + "', amount = " + amount
            + " WHERE num = '" + num + "'", hash);
    }

    /** A keyless table's new version: a new row, the old one gone. */
    private void replace(String num, String status, String amount, String hash) {
        exec("DELETE FROM connector.t_ree_orders WHERE num = '" + num + "'");
        insert(num, status, amount, hash);
    }

    private void awaitSwept() {
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private long scalar(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private List<String> decisions(String type) {
        List<String> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT entity_key FROM core.event_outbox WHERE tenant_id = 1 "
                 + "AND event_type = ? ORDER BY id")) {
            ps.setString(1, type);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (Exception e) { throw new RuntimeException(e); }
        return out;
    }

    @Test
    void aNewRowInsideDecidesOnce() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
        assertThat(decisions(ON_TABLE)).containsExactly("O-1");
    }

    @Test
    void aChangeThatKeepsItInsideDecidesNothing() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        update("O-1", "ACCEPTEE", "600", "h2");
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
        assertThat(decisions(ON_TABLE)).as("a keyed row changed in place is one subject").containsExactly("O-1");
    }

    @Test
    void outsideThenInsideDecidesAgain() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        update("O-1", "LIVREE", "500", "h2");
        update("O-1", "ACCEPTEE", "500", "h3");
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1", "O-1");
        assertThat(decisions(ON_TABLE)).containsExactly("O-1", "O-1");
    }

    @Test
    void aNullColumnNeitherRearmsNorDecides() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        update("O-1", "ACCEPTEE", "NULL", "h2");   // unknown: not outside
        update("O-1", "ACCEPTEE", "500", "h3");
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
    }

    @Test
    void aRowUnknownThenInsideDecidesOnce() {
        insert("O-1", "ACCEPTEE", "NULL", "h1");   // never seen outside, never seen inside: no state
        update("O-1", "ACCEPTEE", "500", "h2");
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
    }

    @Test
    void aReplayedEventDecidesNothingTwice() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        exec("UPDATE core.event_consumer SET last_xact_id = 0, last_event_id = 0 WHERE consumer_name = 'process'");
        awaitSwept();
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
        assertThat(decisions(ON_TABLE)).containsExactly("O-1");
    }

    @Test
    void aKeylessRowsNewVersionIsANewSubjectOnTheTableButNotOnTheEntity() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        replace("O-1", "ACCEPTEE", "600", "h2");
        assertThat(decisions(ON_TABLE)).as("a new row: a new id, a new subject").containsExactly("O-1", "O-1");
        assertThat(decisions(ON_ENTITY)).as("the order number stays").containsExactly("O-1");
    }

    /**
     * Two evaluations of one subject at once: this test holds the subject as an evaluation in flight does, writes the
     * entry and its decision, and lets go only once the consumer's evaluation of the same subject is waiting on it. The
     * consumer then finds the subject inside: one decision. Without the hold, both read it absent: two.
     */
    @Test
    void aConcurrentEvaluationOfTheSameSubjectWaitsAndFindsItInside() throws Exception {
        String process = text("SELECT id::text FROM core.process_manifest WHERE tenant_id = 1 AND name = 'ree-entity'");
        RowSubject subject = RowSubject.ofMatch(List.of("O-1"));
        exec("INSERT INTO connector.t_ree_orders (tenant_id, _row_hash, num, status, amount) VALUES (1, 'h1', 'O-1', 'ACCEPTEE', 500)");
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            try (Statement st = held.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(hashtextextended('process_row_subject:" + process + ":" + subject.digest() + "', 0))");
                exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
                   + "created_at) VALUES (1, 'data.row.changed', 'it-ree', 'connector.t_ree_orders', 'h1', "
                   + "'{\"op\":\"insert\"}'::jsonb, NOW(), NOW())");
                // the consumer's evaluation waits on the hold (or, without it, has already decided)
                await().atMost(25, SECONDS).until(() ->
                    scalar("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted") > 0
                    || !decisions(ON_ENTITY).isEmpty());
                st.execute("INSERT INTO core.process_row_subject (process_id, tenant_id, subject_digest, subject, state) "
                    + "VALUES ('" + process + "', 1, '" + subject.digest() + "', '" + subject.json() + "'::jsonb, 'INSIDE') ON CONFLICT DO NOTHING");
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, "
                    + "visible_scopes, occurred_at, created_at) VALUES (1, '" + ON_ENTITY + "', 'process:ree-entity', "
                    + "'connector.v_reeorder', 'O-1', '{}'::jsonb, '{}', NOW(), NOW())");
            }
            held.commit();
        }
        awaitSwept();
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
    }

    private String text(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private UUID process(String name) {
        return UUID.fromString(text("SELECT id::text FROM core.process_manifest WHERE tenant_id = 1 AND name = '" + name + "'"));
    }

    private long subjects(String name) {
        return scalar("SELECT count(*) FROM core.process_row_subject s JOIN core.process_manifest m ON m.id = s.process_id "
            + "WHERE m.name = '" + name + "'");
    }

    /** #2287: a row a refresh removed is outside — no event says so, the sweep does; back inside, it is an entry. */
    @Test
    void aRemovedRowReCreatedInsideDecidesAgain() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        exec("DELETE FROM connector.t_ree_orders WHERE num = 'O-1'");   // a snapshot run removed it: no event
        sweep.sweepFor(process("ree-entity"));
        assertThat(subjects("ree-entity")).isZero();

        insert("O-1", "ACCEPTEE", "500", "h2");
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1", "O-1");
    }

    @Test
    void aRowStillThereIsNotSwept() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        sweep.sweepFor(process("ree-entity"));
        sweep.sweepFor(process("ree-table"));
        assertThat(subjects("ree-entity")).isEqualTo(1);
        assertThat(subjects("ree-table")).isEqualTo(1);
    }

    @Test
    void aBaseliningWatchIsNotSwept() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        RowWatchFixture.baselining(adminDs, 1, "ree-entity");
        exec("DELETE FROM connector.t_ree_orders WHERE num = 'O-1'");
        sweep.sweepFor(process("ree-entity"));
        assertThat(subjects("ree-entity")).as("a baseline owns its subjects until it flips").isEqualTo(1);
    }

    @Test
    void aRemovedRowOfATableIsSwept() {
        insert("O-1", "ACCEPTEE", "500", "h1");
        exec("DELETE FROM connector.t_ree_orders WHERE num = 'O-1'");
        sweep.sweepFor(process("ree-table"));
        assertThat(subjects("ree-table")).isZero();
    }

    /**
     * #2287 code review: an evaluation reads the row once its subject is held. Here the subject is held while the row
     * leaves the condition; the consumer's evaluation of the event that saw it inside waits, then reads it outside.
     */
    @Test
    void aRowIsReadOnlyOnceItsSubjectIsHeld() throws Exception {
        String process = text("SELECT id::text FROM core.process_manifest WHERE tenant_id = 1 AND name = 'ree-entity'");
        RowSubject subject = RowSubject.ofMatch(List.of("O-1"));
        exec("INSERT INTO connector.t_ree_orders (tenant_id, _row_hash, num, status, amount) VALUES (1, 'h1', 'O-1', 'ACCEPTEE', 500)");
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            try (Statement st = held.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(hashtextextended('process_row_subject:" + process + ":" + subject.digest() + "', 0))");
                exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
                   + "created_at) VALUES (1, 'data.row.changed', 'it-ree', 'connector.t_ree_orders', 'h1', "
                   + "'{\"op\":\"insert\"}'::jsonb, NOW(), NOW())");
                await().atMost(25, SECONDS).until(() ->
                    scalar("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted") > 0);
                exec("UPDATE connector.t_ree_orders SET status = 'LIVREE' WHERE num = 'O-1'");   // left while the event waited
            }
            held.commit();
        }
        awaitSwept();
        assertThat(decisions(ON_ENTITY)).as("read once held: outside").isEmpty();
    }

    /** #2287 code review: a rule older than the one stored now (a batch's cache) decides with the stored one. */
    @Test
    void aStaleRuleDecidesWithTheStoredOne() throws Exception {
        exec("INSERT INTO connector.t_ree_orders (tenant_id, _row_hash, num, status, amount) VALUES (1, 'h1', 'O-1', 'ACCEPTEE', 500)");
        // the batch held « amount>1000 » at an older revision; the stored rule is « amount>100 »
        ProcessManifestStore.StoredProcess stale = new ProcessManifestStore.StoredProcess("ree-entity", "ree",
            "connector.v_reeorder", List.of("status=ACCEPTEE", "amount>1000"), ON_ENTITY, "{num} accepted over 100",
            List.of(), "num", true, null, -1);
        FusedRowReader.FusedKey key = new FusedRowReader.FusedKey(List.of("O-1"));
        Jdbc.transaction(adminDs, "RowEntryIT.stale", c -> {
            RowEntryWriter.evaluate(c, new ObjectMapper(), Instant::now, 1,
                List.of(RowEntryWriter.Evaluation.onFused(ProcessConsumer.Rule.of(stale), key, 4242, VIEW)),
                fused.rows(FUSED, 1));
        });
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
    }

    /** #2287 code review: a row Process found without a watch takes a baseline, the subject parked for it. */
    @Test
    void aMissingWatchStartsABaseline() {
        exec("DELETE FROM core.process_row_watch WHERE process_id = (SELECT id FROM core.process_manifest WHERE tenant_id = 1 "
           + "AND name = 'ree-entity')");
        insert("O-1", "ACCEPTEE", "500", "h1");
        assertThat(text("SELECT w.phase FROM core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id "
            + "WHERE m.name = 'ree-entity'")).isEqualTo("BASELINING");
        assertThat(scalar("SELECT count(*) FROM core.process_row_parked p JOIN core.process_manifest m ON m.id = p.process_id "
            + "WHERE m.name = 'ree-entity'")).isEqualTo(1);
        assertThat(decisions(ON_ENTITY)).isEmpty();
    }

    @Test
    void aBaseliningProcessParksAndDecidesNothing() {
        RowWatchFixture.baselining(adminDs, 1, "ree-entity");
        insert("O-1", "ACCEPTEE", "500", "h1");
        update("O-1", "ACCEPTEE", "600", "h2");
        assertThat(decisions(ON_ENTITY)).isEmpty();
        assertThat(scalar("SELECT count(*) FROM core.process_row_parked p JOIN core.process_manifest m ON m.id = p.process_id "
            + "WHERE m.name = 'ree-entity'")).as("one subject, parked once").isEqualTo(1);
        assertThat(decisions(ON_TABLE)).containsExactly("O-1");
    }

    // ── #2292: one read per batch of held subjects ──────────────────────────────────────────────────────────────────

    /** A rule a batch holds at an older revision: the stored one decides (as {@link #aStaleRuleDecidesWithTheStoredOne}). */
    private static ProcessConsumer.Rule held(String name) {
        return ProcessConsumer.Rule.of(new ProcessManifestStore.StoredProcess(name, "ree", VIEW,
            List.of("status=ACCEPTEE", "amount>100"), ON_ENTITY, "{num} accepted over 100", List.of(), "num", true, null, -1));
    }

    private void row(String num) {
        exec("INSERT INTO connector.t_ree_orders (tenant_id, _row_hash, num, status, amount) VALUES (1, 'h-" + num + "', '"
            + num + "', 'ACCEPTEE', 500)");
    }

    /** What a batch read: the subjects of each read, and how many subjects this transaction held at that moment. */
    private record Read(List<RowSubject> subjects, long held) {}

    private RowEntryWriter.Rows counting(List<Read> reads) {
        RowEntryWriter.Rows rows = fused.rows(FUSED, 1);
        return (c, subjects) -> {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_locks "
                    + "WHERE locktype = 'advisory' AND granted AND pid = pg_backend_pid()")) {
                rs.next();
                reads.add(new Read(List.copyOf(subjects), rs.getLong(1)));
            }
            return rows.read(c, subjects);
        };
    }

    private void evaluate(List<RowEntryWriter.Evaluation> es, RowEntryWriter.Rows rows) {
        Jdbc.transaction(adminDs, "RowEntryIT.batch", c -> {
            RowEntryWriter.evaluate(c, new ObjectMapper(), Instant::now, 1, es, rows);
        });
    }

    private static RowEntryWriter.Evaluation on(String process, String num) {
        return RowEntryWriter.Evaluation.onFused(held(process), new FusedRowReader.FusedKey(List.of(num)), 4242, VIEW);
    }

    /** A page of a fan-out: its rows read once, after every subject is held, then each decided. */
    @Test
    void aBatchReadsOnceAfterEverySubjectIsHeld() {
        row("O-1");
        row("O-2");
        row("O-3");
        List<Read> reads = new ArrayList<>();
        evaluate(List.of(on("ree-entity", "O-2"), on("ree-entity", "O-3"), on("ree-entity", "O-1")), counting(reads));
        assertThat(reads).hasSize(1);
        assertThat(reads.get(0).subjects()).hasSize(3);
        assertThat(reads.get(0).held()).as("every subject held before the read").isEqualTo(3);
        assertThat(decisions(ON_ENTITY)).containsExactlyInAnyOrder("O-1", "O-2", "O-3");
    }

    /** Two Processes on one event: two subjects held, the row read once, each Process decides. */
    @Test
    void twoProcessesOnOneRowReadItOnce() {
        manifest("ree-other", VIEW, ON_ENTITY);
        row("O-1");
        List<Read> reads = new ArrayList<>();
        evaluate(List.of(on("ree-entity", "O-1"), on("ree-other", "O-1")), counting(reads));
        assertThat(reads).hasSize(1);
        assertThat(reads.get(0).subjects()).hasSize(1);
        assertThat(reads.get(0).held()).isEqualTo(2);
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1", "O-1");
    }

    /** A Process baselining in the batch parks its subject; the other is held, read and decides. */
    @Test
    void aBatchWithABaseliningProcessParksItAndDecidesTheOther() {
        manifest("ree-other", VIEW, ON_ENTITY);
        exec("UPDATE core.process_row_watch SET phase = 'BASELINING' WHERE process_id = '" + process("ree-other") + "'");
        row("O-1");
        List<Read> reads = new ArrayList<>();
        evaluate(List.of(on("ree-entity", "O-1"), on("ree-other", "O-1")), counting(reads));
        assertThat(reads).hasSize(1);
        assertThat(reads.get(0).held()).isEqualTo(1);
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
        assertThat(scalar("SELECT count(*) FROM core.process_row_parked WHERE process_id = '" + process("ree-other") + "'"))
            .isEqualTo(1);
    }

    /** The consumer's event on an Entity with two Processes reads the fused row once. */
    @Test
    void anEventOnAnEntityWithTwoProcessesReadsItsRowOnce() {
        manifest("ree-other", VIEW, ON_ENTITY);
        ProcessConsumer consumer = (ProcessConsumer) ClientProxy.unwrap(this.consumer);
        FusedRowReader real = consumer.fused;
        FusedRowReader target = (FusedRowReader) ClientProxy.unwrap(real);
        List<Integer> reads = new ArrayList<>();
        FusedRowReader counted = new FusedRowReader() {
            @Override
            Map<String, Map<String, Object>> readAll(FusedView v, List<RowSubject> subjects, long tenant) {
                synchronized (reads) { reads.add(subjects.size()); }
                return real.readAll(v, subjects, tenant);
            }
        };
        counted.adminDs = target.adminDs;
        counted.readonlyDs = target.readonlyDs;
        consumer.fused = counted;
        try {
            insert("O-1", "ACCEPTEE", "500", "h1");
        } finally {
            consumer.fused = real;
        }
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1", "O-1");
        assertThat(reads).containsExactly(1);
    }

    /** One Process that fails in the batch: the batch rolls back, each Process alone; the other still decides. */
    @Test
    void aFailingProcessInABatchIsItsOwnDeadLetter() {
        // an event type longer than the outbox keeps (VARCHAR(120)): its decision cannot be written
        manifest("ree-broken", VIEW, "decision." + "x".repeat(130));
        insert("O-1", "ACCEPTEE", "500", "h1");
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
        assertThat(scalar("SELECT count(*) FROM core.event_dead_letter WHERE consumer_name = 'process' "
            + "AND target_key = 'process:ree-broken'")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM core.event_dead_letter WHERE target_key = 'process:ree-entity'")).isZero();
    }

    /**
     * #2292 code review: a batch shares several watches; a reset of every row Process on a view locks them for update.
     * Both take them in Process-name order, so neither waits on the other in a circle. Here the reset holds the first
     * name and the batch, given its evaluations in the other order, waits for it holding nothing; the reset then takes
     * the second — no deadlock.
     */
    @Test
    void aBatchAndAResetOfTheViewNeverWaitOnEachOtherInACircle() throws Exception {
        manifest("ree-other", VIEW, ON_ENTITY);
        row("O-1");
        try (Connection reset = adminDs.getConnection()) {
            reset.setAutoCommit(false);
            try (Statement st = reset.createStatement()) {
                st.execute("SET LOCAL lock_timeout = '20s'");
                st.execute("SELECT 1 FROM core.process_row_watch WHERE process_id = '" + process("ree-entity") + "' FOR UPDATE");
                long holder = pid(st);
                CompletableFuture<Void> batch = CompletableFuture.runAsync(() ->
                    evaluate(List.of(on("ree-other", "O-1"), on("ree-entity", "O-1")), fused.rows(FUSED, 1)),
                        TestThreads.OWN);
                awaitBlockedBy(holder);
                RowWatchStore.resetAllOn(reset, 1L, VIEW, "it");   // takes ree-entity (held), then ree-other
                reset.commit();
                batch.get(30, SECONDS);
            }
        }
        assertThat(decisions(ON_ENTITY)).as("both reset to baselining before the batch resolved them: parked").isEmpty();
    }

    /** #2292 code review: a replay that names no Process keeps each Process's decision, and still says it failed. */
    @Test
    void aReplayedEventKeepsTheOtherProcessesDecisionsWhenOneFails() {
        manifest("ree-broken", VIEW, "decision." + "x".repeat(130));
        row("O-1");
        ProcessConsumer consumer = (ProcessConsumer) ClientProxy.unwrap(this.consumer);
        assertThatThrownBy(() -> consumer.decideOnFused(consumer.replayOutbox, 1, 4243,
            List.of(held("ree-entity"), held("ree-broken")), FUSED, List.of(new FusedRowReader.FusedKey(List.of("O-1")))))
            .isInstanceOf(RuntimeException.class);
        assertThat(decisions(ON_ENTITY)).containsExactly("O-1");
    }

    /**
     * #2292 code review: a subject parked under another match key (an Entity applied again meanwhile) is no row of the
     * view: it reads outside, never a failure at every lease.
     */
    @Test
    void aSubjectOfAnotherMatchKeyReadsOutside() {
        row("O-1");
        evaluate(List.of(RowEntryWriter.Evaluation.onFused(held("ree-entity"),
            new FusedRowReader.FusedKey(List.of("O-1", "ACCEPTEE")), 4244, VIEW)), fused.rows(FUSED, 1));
        assertThat(decisions(ON_ENTITY)).isEmpty();
    }

    /**
     * #2292 code review: a reset of a view's row Processes locks their watches in the batch's order — the names' bytes,
     * whatever the database's collation. Names where the two differ ('-' is ignored at a collation's first level): the
     * reset waits on the second only once it holds the first.
     */
    @Test
    void aResetLocksTheWatchesInTheBatchesOrder() throws Exception {
        manifest("ree-z", VIEW, ON_ENTITY);
        manifest("reea", VIEW, ON_ENTITY);
        try (Connection second = adminDs.getConnection()) {
            second.setAutoCommit(false);
            try (Statement st = second.createStatement()) {
                st.execute("SELECT 1 FROM core.process_row_watch WHERE process_id = '" + process("reea") + "' FOR UPDATE");
                long holder = pid(st);
                CompletableFuture<Void> reset = CompletableFuture.runAsync(() ->
                    Jdbc.transaction(adminDs, "RowEntryIT.reset", c -> {
                        RowWatchStore.resetAllOn(c, 1L, VIEW, "it");
                    }), TestThreads.OWN);
                awaitBlockedBy(holder);
                assertThat(scalar("SELECT count(*) FROM (SELECT 1 FROM core.process_row_watch WHERE process_id = '"
                    + process("ree-z") + "' FOR UPDATE SKIP LOCKED) free")).as("'ree-z' comes first in bytes: held").isZero();
                second.commit();
                reset.get(30, SECONDS);
            }
        }
    }

    private static long pid(Statement st) throws Exception {
        try (ResultSet rs = st.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** Until a session waits on {@code holder}'s locks: the one the test started, nothing else holds them. */
    private void awaitBlockedBy(long holder) {
        await().atMost(25, SECONDS).until(() ->
            scalar("SELECT count(*) FROM pg_stat_activity WHERE " + holder + " = ANY (pg_blocking_pids(pid))") > 0);
    }
}
