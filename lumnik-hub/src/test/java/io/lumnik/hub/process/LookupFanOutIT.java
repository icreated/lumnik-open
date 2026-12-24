package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.sql.IndexBuilds;
import io.lumnik.hub.sql.ManagedIndex;
import io.lumnik.hub.sql.ManagedIndex.Spec;
import io.lumnik.hub.sql.ManagedIndex.State;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #1834: a change in a LOOKUP table ({@code joins:}) of a {@code match:} Entity re-evaluates every fused row the lookup
 * row reaches — here, a recalibration in the instrument register re-evaluates every result of that instrument. The
 * fan-out is durable work, not part of the event: the consumer writes one work row and moves on, a worker drains it a
 * page of keys at a time.
 *
 * <p>The scheduled worker is off in the test profile ({@code lumnik.process.fanout.every=off}); the tests drive it
 * page by page, which is what makes "a crash between two pages" something they can write down.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class LookupFanOutIT {

    private static final String TYPE = "decision.lf-expired";
    private static final String VIEW = "connector.v_lfresult";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject LookupFanOut fanOut;
    @Inject ProcessConsumer consumer;
    @Inject MatchIndexes matchIndexes;
    @Inject ManagedIndex indexes;
    @Inject EventDeadLetters deadLetters;

    private static final String ENTITY = """
        kind: Entity
        name: LfResult
        match: [result_id]
        scopes: [lf]
        sources:
          - table: t_lf_results
            map: { result_id: result_id, instrument_id: instrument_id, measured_at: measured_at }
        joins:
          - table: t_lf_instruments
            from: instrument_id
            to: instrument
            map: { calib_valid_until: calib_valid_until }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: lf-expired }
        spec:
          scope: lf
          on: { event: data.row.changed, table: connector.v_lfresult }
          when: [ "measured_at>{calib_valid_until}" ]
          emit: { type: decision.lf-expired, message: "{result_id} was measured after the calibration ran out", key: result_id }
        """;

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private long scalar(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private String text(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @BeforeEach
    void seed() {
        exec("DELETE FROM core.process_manifest WHERE name = 'lf-expired'");   // cascades to its work rows
        exec("DELETE FROM core.event_dead_letter WHERE consumer_name = '" + LookupFanOut.CONSUMER_NAME + "'");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-lf' OR event_type = '" + TYPE + "'");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id IN ('lf-results', 'lf-results2', 'lf-instruments')");
        exec("DROP VIEW IF EXISTS connector.\"v_lfresult\"");
        TestTables.dropHeld(adminDs, "connector", "t_lf_results2", "t_lf_results", "t_lf_instruments");
        exec("CREATE TABLE connector.t_lf_results (tenant_id bigint NOT NULL, _row_hash text, result_id text, instrument_id text, measured_at timestamptz)");
        exec("CREATE TABLE connector.t_lf_instruments (tenant_id bigint NOT NULL, _row_hash text, instrument text, calib_valid_until timestamptz)");
        // tenant 1: five results on INST-1, two on INST-2, one with no instrument; tenant 2 holds a result of its own on INST-1
        exec("INSERT INTO connector.t_lf_results VALUES "
           + "(1, 'r1', 'R-1', 'INST-1', '2026-06-01Z'), (1, 'r2', 'R-2', 'INST-1', '2026-06-01Z'), (1, 'r3', 'R-3', 'INST-1', '2026-06-01Z'),"
           + "(1, 'r4', 'R-4', 'INST-1', '2026-06-01Z'), (1, 'r5', 'R-5', 'INST-1', '2026-06-01Z'),"
           + "(1, 'r6', 'R-6', 'INST-2', '2026-06-01Z'), (1, 'r7', 'R-7', 'INST-2', '2026-06-01Z'), (1, 'r8', 'R-8', NULL, '2026-06-01Z'),"
           + "(2, 'x1', 'X-1', 'INST-1', '2026-06-01Z')");
        exec("INSERT INTO connector.t_lf_instruments VALUES "
           + "(1, 'i1', 'INST-1', '2027-01-01Z'), (1, 'i2', 'INST-2', '2027-01-01Z'), (1, 'i0', NULL, '2027-01-01Z'),"
           + "(2, 'j1', 'INST-1', '2027-01-01Z')");
        for (String t : new String[] {"t_lf_results", "t_lf_instruments"}) {
            exec("ALTER TABLE connector." + t + " ENABLE ROW LEVEL SECURITY");
            exec("CREATE POLICY tenant_isolation ON connector." + t
                + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
            exec("GRANT SELECT ON connector." + t + " TO lumnik_app, lumnik_readonly");
            for (int tenant : new int[] {1, 2}) {
                exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
                   + "VALUES (" + tenant + ", '" + t.replace("t_", "").replace('_', '-') + "', 'connector', '" + t + "', '{}'::jsonb)");
            }
        }
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply").then().statusCode(200);
        for (int tenant : new int[] {1, 2}) {
            exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES ("
               + tenant + ", 'lf-expired', '" + PROCESS.replace("'", "''") + "', 'lf', '" + VIEW + "', '" + TYPE + "')");
            RowWatchFixture.observeAll(adminDs);
        }
        buildTheReverseIndex();
    }

    private EntityManifest entity() {
        return matchIndexes.storedEntityHubwide(VIEW).orElseThrow();
    }

    private List<Spec> reverseIndexes() {
        return matchIndexes.reverse(entity());
    }

    private void buildTheReverseIndex() {
        matchIndexes.ensureReverse(reverseIndexes());
    }

    private void dropTheReverseIndex() {
        for (Spec s : reverseIndexes()) exec("DROP INDEX IF EXISTS " + s.schema() + ".\"" + s.name() + "\"");
    }

    /** The lookup row of {@code instrument} is recalibrated: its register entry now ran out before the results were taken. */
    private void recalibrate(int tenant, String instrument, String newHash) {
        recalibrate(tenant, instrument, newHash, "2026-01-01Z");
    }

    private void recalibrate(int tenant, String instrument, String newHash, String validUntil) {
        exec("UPDATE connector.t_lf_instruments SET calib_valid_until = '" + validUntil + "', _row_hash = '" + newHash
           + "' WHERE tenant_id = " + tenant + " AND instrument = '" + instrument + "'");
        change(tenant, "t_lf_instruments", newHash);
    }

    private void change(int tenant, String table, String hash) {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (" + tenant + ", 'data.row.changed', 'it-lf', 'connector." + table + "', '" + hash + "', "
           + "'{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
    }

    private void awaitSwept() {
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private List<String> decidedKeys(int tenant) {
        List<String> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT entity_key FROM core.event_outbox WHERE tenant_id = ? AND event_type = ? ORDER BY entity_key, id")) {
            ps.setInt(1, tenant);
            ps.setString(2, TYPE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (Exception e) { throw new RuntimeException(e); }
        return out;
    }

    private long workRows(int tenant) {
        return scalar("SELECT count(*) FROM core.process_fanout WHERE tenant_id = " + tenant);
    }

    /** Scenario of #1811: every result of the instrument is re-evaluated, none of another's, none of another tenant's. */
    @Test
    void aRecalibrationReEvaluatesEveryResultOfTheInstrument() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();

        assertThat(workRows(1)).as("the consumer writes one work row and moves on").isEqualTo(1);
        assertThat(decidedKeys(1)).as("nothing is decided inside the event").isEmpty();

        fanOut.drain(500);

        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5");
        assertThat(decidedKeys(2)).as("tenant 2 holds INST-1 too: its rows are never reached").isEmpty();
        assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo("done");
        assertThat(scalar("SELECT affected_count FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo(5);
        assertThat(scalar("SELECT processed_count FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo(5);
    }

    /** #2287: the lookup moves again and every result stays inside — the credit balance's day 3 for an order inside. */
    @Test
    void aLookupChangeThatKeepsTheRowsInsideDecidesNothing() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        fanOut.drain(500);
        recalibrate(1, "INST-1", "i1-v3", "2025-12-01Z");   // ran out even earlier: still inside
        awaitSwept();
        fanOut.drain(500);

        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5");
    }

    /** #2287: a lookup change brings another instrument's results inside; those already inside stay silent. */
    @Test
    void aLookupChangeThatBringsOtherRowsInsideDecidesForThemOnly() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        fanOut.drain(500);
        recalibrate(1, "INST-2", "i2-v2");
        recalibrate(1, "INST-1", "i1-v3", "2025-12-01Z");
        awaitSwept();
        fanOut.drain(500);

        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5", "R-6", "R-7");
    }

    /** #2287: while the Process's baseline runs, a fan-out page parks its keys and decides nothing. */
    @Test
    void aPageDuringTheBaselineParksItsKeys() {
        RowWatchFixture.baselining(adminDs, 1, "lf-expired");
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        fanOut.drain(500);

        assertThat(decidedKeys(1)).isEmpty();
        assertThat(scalar("SELECT count(*) FROM core.process_row_parked WHERE tenant_id = 1")).isEqualTo(5);
        assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).as("the page advanced").isEqualTo("done");
    }

    /** More than one page, and a crash between two: nothing twice, nothing lost. */
    @Test
    void aCrashBetweenTwoPagesLosesNoKeyAndRepeatsNone() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();

        assertThat(fanOut.page(2)).isTrue();   // R-1, R-2
        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2");
        assertThat(text("SELECT after_canonical_key FROM core.process_fanout WHERE tenant_id = 1")).isNotNull();
        assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo("running");

        // the node dies here; nothing in memory survives. Another one (or the next tick) takes the row up where it stopped.
        fanOut.drain(2);

        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5");
        assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo("done");
        assertThat(scalar("SELECT processed_count FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo(5);
    }

    /** A page replayed (its transaction committed, the node died before saying so): the dedup key makes it harmless. */
    @Test
    void aReplayedPageEmitsNothingTwice() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        fanOut.drain(2);
        assertThat(decidedKeys(1)).hasSize(5);

        exec("UPDATE core.process_fanout SET status = 'pending', after_canonical_key = NULL, processed_count = 0 WHERE tenant_id = 1");
        fanOut.drain(2);

        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5");
    }

    /**
     * #2033: the hub builds this index in the background too (the Entity's apply, the reconciler), and one such pass
     * could bring it back before the drain looked. The test holds the lock those builders take between nodes, from
     * before the drop until the drain has looked: a build in flight is waited for, the next ones step aside.
     */
    @Test
    void aWorkRowWaitsForTheIndexThenDrains() throws Exception {
        List<Spec> reverse = reverseIndexes();
        List<Spec> held = new ArrayList<>();
        try (Connection builders = adminDs.getConnection()) {
            builders.setAutoCommit(true);   // no snapshot of ours for a build in flight to wait on
            try {
                for (Spec s : reverse) {
                    await().atMost(30, SECONDS).until(() -> IndexBuilds.tryLock(builders, s.buildLockKey()));
                    held.add(s);
                }
                dropTheReverseIndex();
                buildTheReverseIndex();   // a background pass, as the reconciler's: it steps aside
                recalibrate(1, "INST-1", "i1-v2");
                awaitSwept();

                fanOut.drain(500);

                assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo("waiting-index");
                assertThat(decidedKeys(1)).as("nothing is lost, nothing is read without the index").isEmpty();
            } finally {
                for (Spec s : held) IndexBuilds.unlock(builders, s.buildLockKey());
            }
        }

        // Built by this test or by a background pass that took the lock first: either way, valid before the drain.
        await().atMost(30, SECONDS).untilAsserted(() -> {
            buildTheReverseIndex();
            assertThat(reverse).allMatch(s -> indexes.state(s) == State.VALID);
        });
        fanOut.drain(500);

        assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo("done");
        assertThat(decidedKeys(1)).hasSize(5);
    }

    @Test
    void aSourceChangeStaysInlineAndWritesNoWorkRow() {
        change(1, "t_lf_results", "r1");
        awaitSwept();

        assertThat(workRows(1)).isZero();
    }

    /** A lookup row without a key reaches nothing: no work row, no error; the event after it is still served. */
    @Test
    void aLookupRowWithoutAKeyReachesNothing() {
        change(1, "t_lf_instruments", "i0");
        recalibrate(1, "INST-2", "i2-v2");
        awaitSwept();

        assertThat(workRows(1)).isEqualTo(1);
        fanOut.drain(500);
        assertThat(decidedKeys(1)).containsExactly("R-6", "R-7");
    }

    /** The same event seen twice (a cursor rewound): one work row, one set of decisions. */
    @Test
    void aReplayedEventWritesOneWorkRow() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        exec("UPDATE core.event_consumer SET last_xact_id = 0, last_event_id = 0 WHERE consumer_name = 'process'");
        awaitSwept();

        assertThat(workRows(1)).isEqualTo(1);
        fanOut.drain(500);
        assertThat(decidedKeys(1)).hasSize(5);
    }

    /**
     * One lookup read from two sources is two targets — two work rows. (An Entity cannot join one table twice: a
     * lookup event matches several targets through the several sources that carry the join's {@code from}.) A fused row
     * both sources carry is reached twice and decided once: the dedup key is per (event, key).
     */
    @Test
    void aLookupReadFromTwoSourcesIsTwoTargets() {
        exec("DELETE FROM core.process_manifest WHERE name = 'lf-expired'");
        TestTables.dropHeld(adminDs, "connector", "t_lf_results2");
        exec("CREATE TABLE connector.t_lf_results2 (tenant_id bigint NOT NULL, _row_hash text, result_id text, instrument_id text, measured_at timestamptz)");
        exec("INSERT INTO connector.t_lf_results2 VALUES (1, 'q1', 'R-1', 'INST-1', '2026-06-01Z'), (1, 'q9', 'R-9', 'INST-1', '2026-06-01Z')");
        exec("ALTER TABLE connector.t_lf_results2 ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector.t_lf_results2"
            + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector.t_lf_results2 TO lumnik_app, lumnik_readonly");
        for (int tenant : new int[] {1, 2}) {
            exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
               + "VALUES (" + tenant + ", 'lf-results2', 'connector', 't_lf_results2', '{}'::jsonb)");
        }
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body("""
                kind: Entity
                name: LfResult
                match: [result_id]
                scopes: [lf]
                sources:
                  - table: t_lf_results
                    map: { result_id: result_id, instrument_id: instrument_id, measured_at: measured_at }
                  - table: t_lf_results2
                    map: { result_id: result_id, instrument_id: instrument_id, measured_at: measured_at }
                joins:
                  - table: t_lf_instruments
                    from: instrument_id
                    to: instrument
                    map: { calib_valid_until: calib_valid_until }
                """).post("/api/entities/apply").then().statusCode(200);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, 'lf-expired', '"
           + PROCESS.replace("'", "''") + "', 'lf', '" + VIEW + "', '" + TYPE + "')");
        RowWatchFixture.observeAll(adminDs);
        buildTheReverseIndex();

        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();

        assertThat(workRows(1)).isEqualTo(2);
        fanOut.drain(500);
        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5", "R-9");
    }

    /** A lookup change of one tenant never reaches another's rows, even for the same key and the same canonical row key. */
    @Test
    void aTenantsLookupChangeNeverReachesAnotherTenant() {
        recalibrate(2, "INST-1", "j1-v2");
        awaitSwept();
        fanOut.drain(500);

        assertThat(decidedKeys(2)).containsExactly("X-1");
        assertThat(decidedKeys(1)).isEmpty();
    }

    /**
     * The handoff from the outbox to the work table, through the real sweeper: the sweeper moves the cursor past an event
     * whatever the consumer threw, so a work row that cannot be written once must not be the end of the change.
     * The first insert into the table fails (a trigger fed by a sequence, which no rollback undoes); the next one lands.
     */
    @Test
    void aFirstFailedEnqueueStillLeavesTheWorkAndExactlyOneDecisionEach() {
        exec("DROP SEQUENCE IF EXISTS core.it_fanout_fail");
        exec("CREATE SEQUENCE core.it_fanout_fail");
        exec("CREATE OR REPLACE FUNCTION core.it_fanout_fail() RETURNS trigger LANGUAGE plpgsql AS $f$ BEGIN "
           + "IF nextval('core.it_fanout_fail') = 1 THEN RAISE EXCEPTION 'the first enqueue fails'; END IF; RETURN NEW; END $f$");
        exec("CREATE TRIGGER it_fanout_fail BEFORE INSERT ON core.process_fanout FOR EACH ROW EXECUTE FUNCTION core.it_fanout_fail()");
        try {
            recalibrate(1, "INST-1", "i1-v2");
            awaitSwept();

            assertThat(workRows(1)).as("the work row exists although the first insert failed").isEqualTo(1);
            fanOut.drain(500);
            assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5");
        } finally {
            exec("DROP TRIGGER IF EXISTS it_fanout_fail ON core.process_fanout");
            exec("DROP FUNCTION IF EXISTS core.it_fanout_fail()");
            exec("DROP SEQUENCE IF EXISTS core.it_fanout_fail");
        }
    }

    /**
     * #2636: a work row given up after its last failed page keeps a dead letter of its process on the change that queued
     * it; the replay takes it up where it stopped, the rows it had not paged are decided, and the letter is closed.
     */
    @Test
    void aFanOutGivenUpKeepsADeadLetterWhoseReplayTakesItUpAgain() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        try (FailingFanOutPages failing = FailingFanOutPages.on(adminDs)) {
            failing.failEveryPass(fanOut);
        }
        assertThat(status(1)).isEqualTo("failed");
        assertThat(decidedKeys(1)).isEmpty();
        int id = openLetters().body("target", contains("process:lf-expired")).extract().path("[0].id");

        replay(id).statusCode(200);
        fanOut.drain(500);

        assertThat(decidedKeys(1)).as("the rows it had not paged are decided").containsExactly("R-1", "R-2", "R-3", "R-4", "R-5");
        openLetters().body("$", empty());
    }

    /** #2636: a dead letter that cannot be kept takes the give-up back: the attempt counts, the row is tried again. */
    @Test
    void aGiveUpWhoseLetterCannotBeKeptLeavesTheRowToBeTriedAgain() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        exec("CREATE OR REPLACE FUNCTION core.it_letter_refused() RETURNS trigger LANGUAGE plpgsql AS $f$ BEGIN "
           + "RAISE EXCEPTION 'no letter'; END $f$");
        exec("CREATE TRIGGER it_letter_refused BEFORE INSERT ON core.event_dead_letter FOR EACH ROW "
           + "EXECUTE FUNCTION core.it_letter_refused()");
        try (FailingFanOutPages failing = FailingFanOutPages.on(adminDs)) {
            failing.failEveryPass(fanOut);
        } finally {
            exec("DROP TRIGGER IF EXISTS it_letter_refused ON core.event_dead_letter");
            exec("DROP FUNCTION IF EXISTS core.it_letter_refused()");
        }
        assertThat(status(1)).as("not given up without its letter").isNotEqualTo("failed");
        assertThat(text("SELECT attempts FROM core.process_fanout WHERE tenant_id = 1"))
            .as("its attempts counted, one below the limit: tried again after its back-off")
            .isEqualTo(String.valueOf(LookupFanOut.MAX_ATTEMPTS - 1));
        assertThat(fanOut.page(500)).as("its back-off restarted: not claimed again at once").isFalse();
    }

    /**
     * #2636: a give-up's letter is seen with its row's failure, never before. While the give-up commits (held by the test),
     * no letter is open for a replay to close in front of the row; once it has committed, the letter is open, and its
     * replay takes the row up.
     */
    @Test
    void aGiveUpsLetterIsSeenWithTheRowsFailureNeverBefore() throws Exception {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        try (FailingFanOutPages failing = FailingFanOutPages.on(adminDs); HeldGiveUp held = HeldGiveUp.on(adminDs)) {
            failing.failAllButTheLast(fanOut);
            CompletableFuture<Boolean> givingUp = CompletableFuture.supplyAsync(() -> fanOut.page(500), TestThreads.OWN);
            held.awaitHeld();
            openLetters().body("$", empty());
            held.release();
            givingUp.get(30, SECONDS);
        }
        assertThat(status(1)).isEqualTo("failed");
        int letter = openLetters().body("target", contains("process:lf-expired")).extract().path("[0].id");
        replay(letter).statusCode(200);
        fanOut.drain(500);
        assertThat(decidedKeys(1)).containsExactly("R-1", "R-2", "R-3", "R-4", "R-5");
    }

    /**
     * #2636: one letter stands for every fan-out of a process on a change. With the letter open for one given up earlier,
     * its replay waits for a give-up of another still committing (both take the letter first), then takes both rows up:
     * none is left failed behind the letter it closes.
     */
    @Test
    void aReplayWaitsForAGiveUpHoldingItsLetterAndTakesUpEveryRowBehindIt() throws Exception {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        exec("INSERT INTO core.process_fanout (tenant_id, process_id, source_event_id, impact_target, lookup_key, status, "
           + "attempts) SELECT tenant_id, process_id, source_event_id, impact_target || ' (earlier)', lookup_key, 'failed', "
           + LookupFanOut.MAX_ATTEMPTS + " FROM core.process_fanout WHERE tenant_id = 1");
        long event = Long.parseLong(text("SELECT max(source_event_id) FROM core.process_fanout WHERE tenant_id = 1"));
        Jdbc.transaction(adminDs, "LookupFanOutIT.earlierLetter", c -> {
            deadLetters.record(c, LookupFanOut.CONSUMER_NAME, event, "process:lf-expired", new IllegalStateException("earlier"));
        });
        int letter = openLetters().extract().path("[0].id");

        try (FailingFanOutPages failing = FailingFanOutPages.on(adminDs); HeldGiveUp held = HeldGiveUp.on(adminDs)) {
            failing.failAllButTheLast(fanOut);
            // the last attempt alone, one page: no pass after it takes up a row the replay re-arms
            CompletableFuture<Boolean> givingUp = CompletableFuture.supplyAsync(() -> fanOut.page(500), TestThreads.OWN);
            held.awaitHeld();
            CompletableFuture<Integer> replaying =
                CompletableFuture.supplyAsync(() -> replay(letter).extract().statusCode(), TestThreads.OWN);
            held.awaitWaiterOnIt();
            held.release();
            givingUp.get(30, SECONDS);
            assertThat(replaying.get(30, SECONDS)).isEqualTo(200);
        }
        assertThat(text("SELECT count(*) FROM core.process_fanout WHERE tenant_id = 1 AND status = 'failed'"))
            .as("both rows taken up").isEqualTo("0");
        openLetters().body("$", empty());
    }

    private String status(int tenant) {
        return text("SELECT status FROM core.process_fanout WHERE tenant_id = " + tenant);
    }

    /** The open letters of the fan-outs given up, tenant 1's. */
    private ValidatableResponse openLetters() {
        return given().headers(TestIdentity.tenantAndUser(1)).get("/api/platform/events/dead-letters?open=true&consumer="
            + LookupFanOut.CONSUMER_NAME).then().statusCode(200);
    }

    private ValidatableResponse replay(int letter) {
        return given().headers(TestIdentity.tenantAndUser(1)).post("/api/platform/events/dead-letters/" + letter + "/replay")
            .then();
    }

    /** The Entity was re-applied without the join: the queued work has no meaning any more, and the row says so — it is not retried for ever. */
    @Test
    void workWhoseJoinWasRemovedFailsWithAReason() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        exec("UPDATE connector.entity_manifest SET yaml_text = $y$kind: Entity\nname: LfResult\nmatch: [result_id]\nscopes: [lf]\n"
           + "sources:\n  - table: t_lf_results\n    map: { result_id: result_id, instrument_id: instrument_id, measured_at: measured_at }\n$y$"
           + " WHERE name = 'lfresult'");

        fanOut.drain(500);

        assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo("failed");
        assertThat(text("SELECT last_error FROM core.process_fanout WHERE tenant_id = 1")).contains("no longer joins");
        assertThat(decidedKeys(1)).isEmpty();
    }

    /** A process switched off does not decide; its work waits and resumes when it is switched on again. */
    @Test
    void aDisabledProcessKeepsItsWorkWaiting() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        exec("UPDATE core.process_manifest SET enabled = false WHERE tenant_id = 1 AND name = 'lf-expired'");

        fanOut.drain(500);
        assertThat(decidedKeys(1)).isEmpty();
        assertThat(text("SELECT status FROM core.process_fanout WHERE tenant_id = 1")).isEqualTo("pending");

        exec("UPDATE core.process_manifest SET enabled = true WHERE tenant_id = 1 AND name = 'lf-expired'");
        fanOut.drain(500);
        assertThat(decidedKeys(1)).hasSize(5);
    }

    /** Removing the process takes its pending work with it: nothing is evaluated for a process that is gone. */
    @Test
    void deletingTheProcessDropsItsWork() {
        recalibrate(1, "INST-1", "i1-v2");
        awaitSwept();
        assertThat(workRows(1)).isEqualTo(1);

        exec("DELETE FROM core.process_manifest WHERE tenant_id = 1 AND name = 'lf-expired'");

        assertThat(workRows(1)).isZero();
        fanOut.drain(500);
        assertThat(decidedKeys(1)).isEmpty();
    }
}
