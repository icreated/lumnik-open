package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowManifestStore;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.awaitDecided;
import static io.lumnik.hub.export.ExportOnEntryFixture.ENTITY_NAME;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TWO_ENTRIES;
import static io.lumnik.hub.export.ExportOnEntryFixture.entity;
import static io.lumnik.hub.export.ExportOnEntryFixture.export;
import static io.lumnik.hub.export.ExportOnEntryFixture.on;
import static io.lumnik.hub.export.ExportOnEntryFixture.workflow;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2233: the consumer {@code export-entries} reserves one delivery per subscribed Export and {@code workflow.entered}
 * fact (spec 2026-11-30 §10) — a replay reserves nothing more, a fact before the subscription is not owed (by its
 * position, never a clock), a subscription that no longer holds fails at reservation, one Export's failure is its own.
 */
@QuarkusTest
class ExportEntryConsumerIT {

    private static final String A = "carrier-a";
    private static final String B = "carrier-b";

    @Inject ExportEntryConsumer consumer;
    @Inject WorkflowManifestStore workflows;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** One hand tick, once every event written so far is decided: another consumer's sweep may hold them back. */
    private void tick() {
        awaitDecided(adminDs);
        consumer.tick();
    }

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TENANT, "t_eoe_parcels", "v_exportonentryparcel",
            "parcel_no", "loading_no", "weight_kg");
        applyEntity("logistics, sales");
        String yaml = workflow(TWO_ENTRIES);
        workflows.upsert(TENANT, new WorkflowManifestParser().parse(yaml), yaml, null);
        tick();            // whatever an earlier class left behind is read past
    }

    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean trigger", "DROP TRIGGER IF EXISTS it2233_refuse ON connector.export_obligation",
            ps -> {});
        Jdbc.update(adminDs, "clean function", "DROP FUNCTION IF EXISTS connector.it2233_refuse()", ps -> {});
        Jdbc.update(adminDs, "clean letters", "DELETE FROM core.event_dead_letter WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "clean obligations", "DELETE FROM connector.export_obligation WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "clean runs", "DELETE FROM connector.export_run WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "clean exports", "DELETE FROM connector.export_manifest WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "clean workflows", "DELETE FROM core.workflow_manifest WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
    }

    private static void applyEntity(String scopes) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml").body(entity(scopes))
            .post("/api/entities/apply").then().statusCode(200);
    }

    private static void subscribe(String name, String entry) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(export(name, "logistics",
                on("loading", entry)))
            .post("/api/exports/apply").then().statusCode(200);
    }

    private static String insertSql() {
        return "INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, dedup_key, "
            + "occurred_at, created_at) VALUES (?, 'workflow.entered.loading.ready-to-ship', 'workflow:loading', "
            + "'connector.t_eoe_loadings', ?, ?::jsonb, ?, now(), now()) RETURNING id";
    }

    private static String payload(String key, long seq, Instant observedAt) {
        return "{\"workflow\":\"loading\",\"entry\":\"ready-to-ship\",\"doc_key\":\"" + key + "\",\"entry_seq\":" + seq
            + ",\"state\":\"READY\",\"from_state\":\"PREPARING\",\"definition\":\"d\",\"observed_at\":\""
            + observedAt + "\",\"source_event\":0}";
    }

    /** A {@code workflow.entered} fact of loading {@code key}, as {@code EntryEvaluator.emit} writes it. */
    private long emit(String key, long seq) {
        return Jdbc.queryOne(adminDs, "emit", insertSql(), ps -> bind(ps, key, seq, Instant.now()),
            rs -> rs.getLong(1)).orElseThrow();
    }

    private static void bind(PreparedStatement ps, String key, long seq, Instant observedAt) throws SQLException {
        ps.setLong(1, TENANT);
        ps.setString(2, key);
        ps.setString(3, payload(key, seq, observedAt));
        ps.setString(4, "it2233:" + UUID.randomUUID());
    }

    private EventOutboxRow event(long id) {
        return Jdbc.queryOne(adminDs, "event", "SELECT to_jsonb(o)::text FROM core.event_outbox o WHERE id = ?",
            ps -> ps.setLong(1, id), rs -> EventOutboxRow.restored(rs.getString(1))).orElseThrow();
    }

    private List<Map<String, Object>> obligations() {
        return Jdbc.query(adminDs, "obligations", "SELECT export_name, status, event_id, event_xact, doc_key, "
                + "entry_seq, workflow, entry, entity_name, scope, run_id FROM connector.export_obligation "
                + "WHERE tenant_id = ? ORDER BY export_name", ps -> ps.setLong(1, TENANT),
            rs -> {
                Map<String, Object> m = new HashMap<>();
                m.put("export", rs.getString(1));
                m.put("status", rs.getString(2));
                m.put("event", rs.getLong(3));
                m.put("xact", rs.getLong(4));
                m.put("doc", rs.getString(5));
                m.put("seq", rs.getLong(6));
                m.put("workflow", rs.getString(7));
                m.put("entry", rs.getString(8));
                m.put("entity", rs.getString(9));
                m.put("scope", rs.getString(10));
                m.put("run", rs.getObject(11, UUID.class));
                return m;
            });
    }

    @Test
    void one_fact_is_one_delivery_per_subscribed_export() {
        subscribe(A, "ready-to-ship");
        subscribe(B, "ready-to-ship");
        long id = emit("L-42", 1);

        tick();

        List<Map<String, Object>> owed = obligations();
        assertThat(owed).extracting(o -> o.get("export")).containsExactly(A, B);
        assertThat(owed).allSatisfy(o -> assertThat(o)
            .containsEntry("status", "Pending").containsEntry("event", id)
            .containsEntry("xact", event(id).getXactId()).containsEntry("doc", "L-42").containsEntry("seq", 1L)
            .containsEntry("workflow", "loading").containsEntry("entry", "ready-to-ship")
            .containsEntry("entity", ENTITY_NAME).containsEntry("scope", "logistics"));
    }

    @Test
    void a_replay_reserves_nothing_more() {
        subscribe(A, "ready-to-ship");
        long id = emit("L-42", 1);
        tick();

        consumer.batchProcessor().accept(event(id));
        consumer.replay(event(id), ExportEntryConsumer.TARGET_PREFIX + A);
        consumer.replay(event(id), "");

        assertThat(obligations()).hasSize(1);
    }

    @Test
    void an_export_on_another_entry_is_owed_nothing() {
        subscribe(A, "shipped");
        emit("L-42", 1);

        tick();

        assertThat(obligations()).isEmpty();
    }

    /** Review Focus 5: owed by position against the apply's, in both directions, whatever the clock says. */
    @Test
    void a_fact_is_owed_by_its_position_never_by_a_clock() throws Exception {
        try (Connection early = adminDs.getConnection(); Connection late = adminDs.getConnection()) {
            early.setAutoCommit(false);
            late.setAutoCommit(false);
            try (PreparedStatement begin = late.prepareStatement("SELECT 1")) {
                begin.execute();   // `late` is open, without an xid yet
            }
            // `early` takes its xid before the apply, with an observed_at an hour after it
            try (PreparedStatement ps = early.prepareStatement(insertSql())) {
                bind(ps, "L-EARLY", 1, Instant.now().plus(1, ChronoUnit.HOURS));
                ps.executeQuery().close();
            }
            subscribe(A, "ready-to-ship");
            // `late` writes, and so takes its xid, after the apply
            try (PreparedStatement ps = late.prepareStatement(insertSql())) {
                bind(ps, "L-LATE", 1, Instant.now().minus(1, ChronoUnit.HOURS));
                ps.executeQuery().close();
            }
            early.commit();
            late.commit();
        }

        tick();

        assertThat(obligations()).extracting(o -> o.get("doc"))
            .as("L-EARLY committed after the apply but took its xid before it; L-LATE's clock is an hour early")
            .containsExactly("L-LATE");
    }

    @Test
    void a_subscription_that_no_longer_holds_fails_at_reservation() {
        subscribe(A, "ready-to-ship");
        applyEntity("sales");   // 13b: the entity no longer declares the Export's scope
        long id = emit("L-42", 3);

        tick();

        Map<String, Object> owed = obligations().getFirst();
        assertThat(owed).containsEntry("status", "Taken");
        Map<String, Object> run = Jdbc.queryOne(adminDs, "run", "SELECT status, trigger, failure_code, "
                + "failure_reason, started_at = ended_at, event_id, doc_key, entry_seq FROM connector.export_run "
                + "WHERE id = ?", ps -> ps.setObject(1, owed.get("run")),
            rs -> Map.<String, Object>of("status", rs.getString(1), "trigger", rs.getString(2),
                "code", rs.getString(3), "reason", rs.getString(4), "zero", rs.getBoolean(5),
                "event", rs.getLong(6), "doc", rs.getString(7), "seq", rs.getLong(8))).orElseThrow();
        assertThat(run).containsEntry("status", "Failed").containsEntry("trigger", "entry")
            .containsEntry("code", "definition").containsEntry("zero", true).containsEntry("event", id)
            .containsEntry("doc", "L-42").containsEntry("seq", 3L)
            .containsEntry("reason", "scope logistics is not declared by entity " + ENTITY_NAME);
    }

    @Test
    void one_exports_failure_is_its_own() {
        subscribe(A, "ready-to-ship");
        subscribe(B, "ready-to-ship");
        Jdbc.update(adminDs, "refusing function", "CREATE FUNCTION connector.it2233_refuse() RETURNS trigger "
            + "LANGUAGE plpgsql AS $$ BEGIN IF NEW.export_name = '" + A + "' THEN RAISE EXCEPTION 'it2233'; END IF; "
            + "RETURN NEW; END $$", ps -> {});
        Jdbc.update(adminDs, "refusing trigger", "CREATE TRIGGER it2233_refuse BEFORE INSERT ON "
            + "connector.export_obligation FOR EACH ROW EXECUTE FUNCTION connector.it2233_refuse()", ps -> {});
        long id = emit("L-42", 1);

        tick();

        assertThat(obligations()).extracting(o -> o.get("export")).containsExactly(B);
        assertThat(Jdbc.queryOne(adminDs, "letter", "SELECT target_key FROM core.event_dead_letter "
                + "WHERE consumer_name = ? AND event_id = ?", ps -> {
                    ps.setString(1, ExportEntryConsumer.CONSUMER_NAME);
                    ps.setLong(2, id);
                }, rs -> rs.getString(1)))
            .contains(ExportEntryConsumer.TARGET_PREFIX + A);
    }
}
