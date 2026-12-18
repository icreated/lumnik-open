package io.lumnik.hub.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.delivery.DeliveryJudgment;
import io.lumnik.hub.connector.delivery.DeliveryJudgment.Judged;
import io.lumnik.hub.connector.mapping.writer.RelationWriters;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2284: a due or dormancy decision carries the verdict on the sources feeding its table at the moment of judging —
 * judged up to date by the Workflow sweep itself, said from the judgment's own snapshot, never an absence that would
 * read as healthy.
 */
@QuarkusTest
class WorkflowSourceHealthIT {

    private static final Instant NOW = Instant.parse("2026-12-04T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject WorkflowDueSweep dueSweep;
    @Inject WorkflowDormancySweep dormancySweep;
    @Inject WorkflowManifestStore manifests;
    @Inject RelationWriters realWriters;
    @Inject DeliveryJudgment realJudgment;
    @Inject @DataSource("admin") AgroalDataSource admin;

    private final List<String> made = new ArrayList<>();
    private String ledger;
    private UUID ledgerId;
    private UUID ledgerEndpoint;
    private String table;
    private String wf;

    @BeforeEach
    void aLedgerExpectedEveryMorningWritesTheDocuments() {
        long n = System.nanoTime();
        ledger = "wsh-ledger-" + n;
        ledgerId = connector(ledger, 1, "expects: { every: day, by: '07:00' }");
        ledgerEndpoint = endpointOf(ledgerId);
        table = "t_wsh_" + n;
        wf = "wsh-" + n;
        table(table);
        writes(ledgerId, 1, table);
        doc(table, "FAC-1", "2026-12-02");
        declareDue("connector." + table);
    }

    @AfterEach
    void clean() {
        for (String t : made) {
            sql("DROP VIEW IF EXISTS connector.v_" + t.replace("t_", "") + "doc");
            sql("DELETE FROM connector.dynamic_table WHERE table_name = '" + t + "'");
            sql("DROP TABLE IF EXISTS connector." + t + " CASCADE");
        }
        sql("DELETE FROM core.workflow_manifest WHERE name = '" + wf + "'");
        sql("DELETE FROM connector.entity_manifest WHERE name LIKE 'wsh_other_%'");
    }

    // ---- the verdicts

    @Test
    void a_missed_ledger_is_said_on_the_decision_even_before_the_delivery_sweep() throws Exception {
        run(ledgerId, ledgerEndpoint, "2026-12-01T07:10", null);   // looked after Tuesday's 07:00: no file

        dueSweep.sweepAt(NOW);

        assertThat(health("FAC-1")).isEqualTo(JSON.readTree("""
            {"status":"unhealthy","sources":[{"connector":"%s","endpoint":"default","state":"MISSED",
             "since":"2026-12-01T07:00:00Z","zone":"UTC"}]}""".formatted(ledger)));
        assertThat(freshnessDecisions(ledger)).as("judged by the Workflow sweep, published once").isEqualTo(1);
    }

    @Test
    void every_source_delivered_is_healthy() throws Exception {
        // a file before each deadline since Monday, each looked at by a run after it
        run(ledgerId, ledgerEndpoint, "2026-12-01T07:10", "2026-12-01T06:00");
        run(ledgerId, ledgerEndpoint, "2026-12-02T07:10", "2026-12-02T06:00");
        run(ledgerId, ledgerEndpoint, "2026-12-03T07:10", "2026-12-03T06:00");

        dueSweep.sweepAt(NOW);

        assertThat(health("FAC-1")).isEqualTo(JSON.readTree("{\"status\":\"healthy\"}"));
    }

    /** #2284 review: a deadline no completed run has judged yet is not « delivered »: the hub cannot say yet. */
    @Test
    void a_deadline_no_run_has_looked_at_is_unchecked_never_healthy() throws Exception {
        dueSweep.sweepAt(NOW);   // no run since the baseline: Tuesday's deadline passed, no completed run judged it

        assertThat(health("FAC-1")).isEqualTo(JSON.readTree("""
            {"status":"unhealthy","sources":[{"connector":"%s","endpoint":"default","state":"UNCHECKED",
             "since":"2026-12-01T07:00:00Z","zone":"UTC"}]}""".formatted(ledger)));
    }

    @Test
    void no_writer_declaring_a_delivery_is_undeclared() throws Exception {
        String plainTable = "t_wsh_plain_" + System.nanoTime();
        table(plainTable);
        writes(connector("wsh-plain-" + System.nanoTime(), 1, ""), 1, plainTable);
        doc(plainTable, "FAC-1", "2026-12-02");
        declareDue("connector." + plainTable);
        dueSweep.sweepAt(NOW);
        assertThat(health("FAC-1")).isEqualTo(JSON.readTree("{\"status\":\"undeclared\"}"));

        String nobody = "t_wsh_nobody_" + System.nanoTime();
        table(nobody);
        doc(nobody, "FAC-2", "2026-12-02");
        declareDue("connector." + nobody);
        dueSweep.sweepAt(NOW);
        assertThat(health("FAC-2")).isEqualTo(JSON.readTree("{\"status\":\"undeclared\"}"));
    }

    /** Review Focus 1: a fused view whose other writer declares nothing takes its verdict from the one that does. */
    @Test
    void a_writer_without_expects_beside_one_with_it_takes_the_one_that_declares() throws Exception {
        String other = "t_wsh_other_" + System.nanoTime();
        table(other);
        writes(connector("wsh-other-" + System.nanoTime(), 1, ""), 1, other);
        doc(other, "FAC-1", "2026-12-02");
        String view = other.replace("t_", "") + "doc";
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body("""
                kind: Entity
                name: %s
                match: [doc]
                scopes: [wsh]
                sources:
                  - { table: %s, map: { doc: doc, stage: stage, due_on: due_on } }
                  - { table: %s, map: { doc: doc, stage: stage, due_on: due_on } }
                """.formatted(view, table, other))
            .post("/api/entities/apply").then().statusCode(200);
        declareDue("connector.v_" + view);
        run(ledgerId, ledgerEndpoint, "2026-12-01T07:10", null);

        dueSweep.sweepAt(NOW);

        JsonNode h = health("FAC-1");
        assertThat(h.get("status").asText()).isEqualTo("unhealthy");
        assertThat(h.get("sources")).singleElement().satisfies(s -> assertThat(s.get("connector").asText()).isEqualTo(ledger));
    }

    @Test
    void a_paused_writer_is_listed_with_its_reason() throws Exception {
        given().headers(TestIdentity.tenantAndUser(1))
            .when().post("/api/platform/connectors/" + ledgerId + "/pause").then().statusCode(200);

        dueSweep.sweepAt(NOW);

        assertThat(health("FAC-1")).isEqualTo(JSON.readTree("""
            {"status":"unhealthy","sources":[{"connector":"%s","endpoint":"default","state":"SUSPENDED",
             "reason":"the connector is disabled"}]}""".formatted(ledger)));
    }

    @Test
    void a_walk_that_cannot_be_read_is_unavailable_and_the_decision_still_raised() throws Exception {
        QuarkusMock.installMockForType(new FailingWriters(new AtomicBoolean(true), ClientProxy.unwrap(realWriters)), RelationWriters.class);

        dueSweep.sweepAt(NOW);

        assertThat(health("FAC-1")).isEqualTo(JSON.readTree("{\"status\":\"unavailable\"}"));
    }

    /** One episode, one warning; its end, one line; the next episode, a warning again — each tick a new decision. */
    @Test
    void an_unavailable_episode_warns_once_and_its_end_is_said() {
        AtomicBoolean failing = new AtomicBoolean(true);
        QuarkusMock.installMockForType(new FailingWriters(failing, ClientProxy.unwrap(realWriters)), RelationWriters.class);
        List<String> said = new ArrayList<>();
        Handler capture = new Handler() {
            @Override public void publish(LogRecord r) {
                String m = r instanceof ExtLogRecord ext ? ext.getFormattedMessage()
                    : String.valueOf(r.getMessage());
                if (m.contains(wf) && m.contains("sources")) said.add(r.getLevel() + " " + m);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger log = Logger.getLogger(WorkflowDueSweep.class.getName());
        log.addHandler(capture);
        try {
            dueSweep.sweepAt(NOW);                 // FAC-1: unavailable — a warning
            doc(table, "FAC-2", "2026-12-02");
            dueSweep.sweepAt(NOW);                 // FAC-2: unavailable still — nothing
            failing.set(false);
            doc(table, "FAC-3", "2026-12-02");
            dueSweep.sweepAt(NOW);                 // FAC-3: healthy — its end, one line
            failing.set(true);
            doc(table, "FAC-4", "2026-12-02");
            dueSweep.sweepAt(NOW);                 // FAC-4: unavailable again — a new warning
        } finally {
            log.removeHandler(capture);
        }
        assertThat(said).hasSize(3);
        assertThat(said.get(0)).startsWith("WARN").contains("could not be read");
        assertThat(said.get(1)).startsWith("INFO").contains("reads again");
        assertThat(said.get(2)).startsWith("WARN").contains("could not be read");
    }

    /** Review Focus 5: one connector, two endpoints, one missed — the missed one only. */
    @Test
    void two_endpoints_one_missed_list_the_missed_one_only() throws Exception {
        UUID second = secondEndpoint(ledgerId, "north");
        run(ledgerId, ledgerEndpoint, "2026-12-01T07:10", null);
        // north delivered before each deadline, and was looked at after it
        run(ledgerId, second, "2026-12-01T07:10", "2026-12-01T06:00");
        run(ledgerId, second, "2026-12-02T07:10", "2026-12-02T06:00");
        run(ledgerId, second, "2026-12-03T07:10", "2026-12-03T06:00");

        dueSweep.sweepAt(NOW);

        JsonNode h = health("FAC-1");
        assertThat(h.get("sources")).singleElement().satisfies(s -> assertThat(s.get("endpoint").asText()).isEqualTo("default"));
    }

    /** Review Focus 4: fifty decisions in one tick judge each writer once. */
    @Test
    void fifty_decisions_judge_each_writer_once() {
        for (int i = 2; i <= 50; i++) doc(table, "FAC-" + i, "2026-12-02");
        AtomicInteger judged = new AtomicInteger();
        DeliveryJudgment real = ClientProxy.unwrap(realJudgment);   // the bean itself: the proxy would call the mock
        QuarkusMock.installMockForType(new DeliveryJudgment() {
            @Override public Judged bringUpToDate(long tenant, UUID connector, Instant now) {
                // this test's writer only: a run another test ended is judged too, after its commit (DeliveryRunHook)
                if (connector.equals(ledgerId)) judged.incrementAndGet();
                return real.bringUpToDate(tenant, connector, now);
            }
        }, DeliveryJudgment.class);

        dueSweep.sweepAt(NOW);

        assertThat(overdue()).isEqualTo(50);
        assertThat(judged.get()).isEqualTo(1);
    }

    @Test
    void another_tenants_observation_never_reaches_a_decision() throws Exception {
        UUID elsewhere = connector("wsh-elsewhere-" + System.nanoTime(), 2, "expects: { every: day, by: '07:00' }");
        writes(elsewhere, 2, table);
        run(elsewhere, endpointOf(elsewhere), "2026-12-01T07:10", null);
        run(ledgerId, ledgerEndpoint, "2026-12-03T07:10", "2026-12-03T06:00");   // ours delivered, and was looked at
        run(ledgerId, ledgerEndpoint, "2026-12-01T07:10", "2026-12-01T06:00");
        run(ledgerId, ledgerEndpoint, "2026-12-02T07:10", "2026-12-02T06:00");

        dueSweep.sweepAt(NOW);

        assertThat(health("FAC-1")).isEqualTo(JSON.readTree("{\"status\":\"healthy\"}"));
    }

    @Test
    void a_dormancy_decision_carries_it_too() throws Exception {
        run(ledgerId, ledgerEndpoint, "2026-12-01T07:10", null);
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: %s }
            spec:
              scope: wsh
              provenance: declared
              on: { table: connector.%s, column: stage, key: doc }
              dormancy: { after: 1m }
              states:
                - { code: OPEN, initial: true }
                - { code: DONE, terminal: true }
            """.formatted(wf, table);
        manifests.upsert(1L, new WorkflowManifestParser().parse(yaml), yaml, null);
        dormancySweep.sweepNow();
        sql("UPDATE core.workflow_observation SET since = since - interval '1 hour', "
            + "first_observed_at = first_observed_at - interval '1 hour' WHERE workflow_name = '" + wf + "'");
        dormancySweep.sweepNow();

        JsonNode h = Jdbc.queryOne(admin, "it", "SELECT payload->'evidence'->'source_health' FROM core.event_outbox "
                + "WHERE tenant_id = 1 AND event_type = ? AND entity_key = 'FAC-1'",
            ps -> ps.setString(1, "decision.dormant." + wf), rs -> JSON.readTree(rs.getString(1))).orElseThrow();
        assertThat(h.get("status").asText()).isEqualTo("unhealthy");
        assertThat(h.get("sources").get(0).get("state").asText()).isEqualTo("MISSED");
    }

    // ---- helpers

    /** A RelationWriters that throws while {@code failing}, else asks the real one. */
    static class FailingWriters extends RelationWriters {
        private final AtomicBoolean failing;
        private final RelationWriters real;

        FailingWriters(AtomicBoolean failing, RelationWriters real) {
            this.failing = failing;
            this.real = real;
        }

        @Override public List<Writer> of(long tenant, Collection<String> relations) {
            if (failing.get()) throw new IllegalStateException("the test refuses the walk");
            return real.of(tenant, relations);
        }
    }

    private UUID connector(String name, long tenant, String expects) {
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: %s
              connector_type: csv-file
              tenant: %d
              scopes: [wsh]
            spec:
              transport:
                kind: local
                path: export/ledger.csv
              %s
              after_process: none
            """.formatted(name, tenant, expects);
        UUID id = UUID.fromString(given().config(YamlBody.CONFIG)
            .headers(TestIdentity.tenantAndUser(tenant))
            .contentType("application/yaml").body(yaml)
        .when().post("/api/platform/connectors/apply")
        .then().statusCode(200).extract().path("connectorId"));
        // observed since Monday morning: Monday judged, nothing credited
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET baseline_at = '2026-11-30T06:00Z', "
            + "last_judged = '2026-11-30T07:00Z', replayed_started_at = NULL, replayed_id = NULL, consumed_at = NULL "
            + "WHERE connector_id = ?", ps -> ps.setObject(1, id));
        return id;
    }

    private UUID endpointOf(UUID connector) {
        return Jdbc.queryOne(admin, "it", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** A second endpoint of the same connector, observed since Monday like the first. */
    private UUID secondEndpoint(UUID connector, String name) {
        UUID id = UUID.randomUUID();
        sql("INSERT INTO connector.connector_endpoint (id, tenant_id, connector_id, name, path, enabled, config) "
            + "SELECT '" + id + "', tenant_id, connector_id, '" + name + "', path, enabled, config "
            + "FROM connector.connector_endpoint WHERE connector_id = '" + connector + "'");
        sql("INSERT INTO connector.delivery_observation SELECT tenant_id, connector_id, '" + id + "', fingerprint, state, "
            + "reason, baseline_at, last_judged, replayed_started_at, replayed_id, consumed_at, streak_since, "
            + "streak_floor, decision_key, connector_epoch, endpoint_epoch FROM connector.delivery_observation "
            + "WHERE endpoint_id = '" + ledgerEndpoint + "'");
        return id;
    }

    private void table(String name) {
        made.add(name);
        sql("CREATE TABLE connector." + name + " (id BIGSERIAL PRIMARY KEY, tenant_id bigint NOT NULL, doc text, "
            + "stage text, due_on date, _ingested_at timestamptz NOT NULL DEFAULT now())");
        // the readers' roles exist only where the profile made them
        sql("DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN "
            + "GRANT SELECT ON connector." + name + " TO lumnik_app, lumnik_readonly; END IF; END $$");
    }

    private void writes(UUID connector, long tenant, String name) {
        sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (" + tenant + ", '" + name + "', 'connector', '" + name + "', "
            + "'{\"doc\":\"TEXT\",\"stage\":\"TEXT\",\"due_on\":\"DATE\"}'::jsonb, '" + connector + "')");
    }

    private void doc(String name, String key, String due) {
        sql("INSERT INTO connector." + name + " (tenant_id, doc, stage, due_on) VALUES (1, '" + key + "', 'OPEN', '"
            + due + "')");
    }

    private void declareDue(String relation) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: %s }
            spec:
              scope: wsh
              provenance: declared
              on: { table: %s, column: stage, key: doc }
              due: { column: due_on, states: [OPEN] }
              states:
                - { code: OPEN, initial: true }
                - { code: DONE, terminal: true }
            """.formatted(wf, relation);
        manifests.upsert(1L, new WorkflowManifestParser().parse(yaml), yaml, null);
        sql("DELETE FROM core.workflow_due_alert WHERE workflow_name = '" + wf + "'");
        sql("DELETE FROM core.event_outbox WHERE event_type = 'decision.overdue." + wf + "'");
    }

    private void run(UUID connector, UUID endpoint, String started, String coverage) {
        Instant s = Instant.parse(started + ":00Z");
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at, source_coverage_at, files_unchanged) "
            + "SELECT ?, tenant_id, ?, ?, 'Completed', 'Incremental', 'test', ?, ?, ?, ? FROM connector.connector "
            + "WHERE id = ?", ps -> {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, connector);
                ps.setObject(3, endpoint);
                ps.setTimestamp(4, Timestamp.from(s));
                ps.setTimestamp(5, Timestamp.from(s.plusSeconds(60)));
                ps.setTimestamp(6, coverage == null ? null : Timestamp.from(Instant.parse(coverage + ":00Z")));
                ps.setLong(7, coverage == null ? 1 : 0);
                ps.setObject(8, connector);
            });
    }

    private JsonNode health(String key) {
        return Jdbc.queryOne(admin, "it", "SELECT payload->'evidence'->'source_health' FROM core.event_outbox "
                + "WHERE tenant_id = 1 AND event_type = ? AND entity_key = ? ORDER BY id DESC LIMIT 1",
            ps -> {
                ps.setString(1, "decision.overdue." + wf);
                ps.setString(2, key);
            }, rs -> JSON.readTree(rs.getString(1))).orElseThrow();
    }

    private long overdue() {
        return Jdbc.queryOne(admin, "it", "SELECT count(*) FROM core.event_outbox WHERE tenant_id = 1 AND event_type = ?",
            ps -> ps.setString(1, "decision.overdue." + wf), rs -> rs.getLong(1)).orElseThrow();
    }

    private long freshnessDecisions(String connectorName) {
        return Jdbc.queryOne(admin, "it", "SELECT count(*) FROM core.event_outbox WHERE tenant_id = 1 AND event_type = ?",
            ps -> ps.setString(1, "decision.freshness." + connectorName), rs -> rs.getLong(1)).orElseThrow();
    }

    private void sql(String s) {
        Jdbc.update(admin, "it", s, ps -> { });
    }
}
