package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

import static io.restassured.RestAssured.given;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1844: the outbox sweeper moves its cursor past an event whatever the consumer threw, so a failure in the part of
 * {@code listening()} that serves an Entity (or in reading one process) used to lose the event for EVERY process of the
 * table, the ordinary ones too. A broken Entity, or a broken process, is skipped — the others are served.
 */
@QuarkusTest
class ProcessConsumerIsolationIT {

    private static final String TYPE = "decision.iso-good";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject EntityRegistry entities;
    @Inject ProcessManifestStore store;
    @Inject ProcessConsumer consumer;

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

    @BeforeEach
    void seed() {
        clean();
        exec("CREATE TABLE connector.t_iso (tenant_id bigint, _row_hash text, code text, id bigserial)");
        exec("INSERT INTO connector.t_iso VALUES (4301, 'h1', 'A')");
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES "
           + "(4301, 'iso-good', 'apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: iso-good }\nspec:\n  scope: iso\n"
           + "  on: { event: data.row.changed, table: connector.t_iso }\n  when: [ code=A ]\n"
           + "  emit: { type: " + TYPE + ", message: \"good\" }', 'iso', 'connector.t_iso', '" + TYPE + "')");
        RowWatchFixture.observeAll(adminDs);
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM connector.entity_manifest WHERE name IN ('isobroken', 'isogood', 'isojoin')");   // global: never leave them for the others
        exec("DROP VIEW IF EXISTS connector.\"v_isogood\"");
        exec("DROP VIEW IF EXISTS connector.\"v_isojoin\"");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id IN ('iso-src', 'iso-ref', 'iso-other')");
        entities.remove("isogood");
        entities.remove("isojoin");
        exec("DELETE FROM core.process_manifest WHERE tenant_id = 4301");
        exec("DELETE FROM core.event_dead_letter WHERE tenant_id = 4301");
        exec("DELETE FROM core.event_outbox WHERE tenant_id = 4301");
        TestTables.dropHeld(adminDs, "connector", "t_iso", "t_isoref", "t_isoother");
    }

    /** A change of the row 'h1' of {@code table}, swept. */
    private void changeAndSweep(String table) {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (4301, 'data.row.changed', 'it-iso', 'connector." + table + "', 'h1', '{\"op\":\"insert\"}'::jsonb, NOW(), NOW())");
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private void changeAndSweep() {
        changeAndSweep("t_iso");
    }

    private long decisions() {
        return scalar("SELECT count(*) FROM core.event_outbox WHERE tenant_id = 4301 AND event_type = '" + TYPE + "'");
    }

    private long entityDecisions() {
        return scalar("SELECT count(*) FROM core.event_outbox WHERE tenant_id = 4301 AND event_type = 'decision.iso-ent'");
    }

    /** IsoGood fuses t_iso and joins t_isoref; its process iso-ent decides on code=A. */
    private void isoGoodWithItsProcess() {
        exec("CREATE TABLE connector.t_isoref (tenant_id bigint, _row_hash text, ref text, label text, id bigserial)");
        exec("INSERT INTO connector.t_isoref VALUES (4301, 'h1', 'A', 'alpha')");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (4301, 'iso-src', 'connector', 't_iso', '{}'::jsonb), (4301, 'iso-ref', 'connector', 't_isoref', '{}'::jsonb)");
        RegisteredTables.register(adminDs, 4301L, "t_iso");
        RegisteredTables.register(adminDs, 4301L, "t_isoref");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(4301)).contentType("application/yaml")
            .body("kind: Entity\nname: IsoGood\nmatch: [code]\nscopes: [iso]\nsources:\n  - table: t_iso\n    map: { code: code }\n"
                + "joins:\n  - table: t_isoref\n    from: code\n    to: ref\n    map: { label: label }\n")
            .post("/api/entities/apply").then().statusCode(200);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES "
           + "(4301, 'iso-ent', 'apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: iso-ent }\nspec:\n  scope: iso\n"
           + "  on: { event: data.row.changed, table: connector.v_isogood }\n  when: [ code=A ]\n"
           + "  emit: { type: decision.iso-ent, message: \"ent\" }', 'iso', 'connector.v_isogood', 'decision.iso-ent')");
        RowWatchFixture.observeAll(adminDs);
    }

    /** A process on the view of an Entity whose stored YAML cannot be read: reading it fails the registry's reload. */
    @Test
    void anUnreadableEntityDoesNotCostTheTableItsOrdinaryProcesses() {
        exec("INSERT INTO connector.entity_manifest (name, yaml_text) VALUES ('isobroken', 'kind: Entity\nname: [not closed')");
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES "
           + "(4301, 'iso-on-broken', 'apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: iso-on-broken }\nspec:\n  scope: iso\n"
           + "  on: { event: data.row.changed, table: connector.v_isobroken }\n  when: [ code=A ]\n"
           + "  emit: { type: decision.iso-broken, message: \"x\" }', 'iso', 'connector.v_isobroken', 'decision.iso-broken')");
        RowWatchFixture.observeAll(adminDs);

        changeAndSweep();

        assertThat(decisions()).as("the ordinary process of the table is still served").isEqualTo(1);
    }

    /**
     * Sergey's review of #1847: the registry reloads every stored Entity as ONE read, so a single unreadable row used to
     * fail the lookup of an Entity that is itself fine. A VALID Entity over the same source keeps its process while another
     * stored Entity is unreadable (cold registry: it has to be looked up).
     */
    @Test
    void aValidEntityKeepsItsProcessWhileAnotherStoredEntityIsUnreadable() {
        isoGoodWithItsProcess();
        exec("INSERT INTO connector.entity_manifest (name, yaml_text) VALUES ('isobroken', 'kind: Entity\nname: [not closed')");
        entities.remove("isogood");   // cold: the Entity has to be found again, through a reload the broken row would fail

        changeAndSweep();

        assertThat(entityDecisions()).as("the valid Entity's process still decides").isEqualTo(1);
        assertThat(decisions()).as("and so does the ordinary one").isEqualTo(1);
    }

    /** A stored process whose YAML cannot be read is left out, as one whose {@code when} cannot be read already was. */
    @Test
    void anUnreadableProcessDoesNotCostTheTableItsOtherProcesses() {
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES "
           + "(4301, 'iso-bad', 'spec: [not closed', 'iso', 'connector.t_iso', 'decision.iso-bad')");
        RowWatchFixture.observeAll(adminDs);

        changeAndSweep();

        assertThat(decisions()).isEqualTo(1);
    }

    /** Which read of the Entity processes listening on a table fails (#2633), and the table it is asked about. */
    enum Read {
        OBSERVING("t_iso"), JOINING("t_isoref");

        final String changed;

        Read(String changed) { this.changed = changed; }
    }

    /** The hub's own Entity targets, but the {@code read} fails while {@code failing} holds. */
    static final class FailingTargets extends EntityProcessTargets {
        final Read read;
        boolean failing = true;

        FailingTargets(Read read, ProcessManifestStore store, EntityRegistry entities) {
            this.read = read;
            this.store = store;
            this.entities = entities;
        }

        private void failIf(Read asked) {
            if (failing && asked == read) throw new IllegalStateException("the Entity targets cannot be read");
        }

        @Override
        public List<Target> observing(long tenantId, String sourceTable) {
            failIf(Read.OBSERVING);
            return super.observing(tenantId, sourceTable);
        }

        @Override
        public List<Target> joining(long tenantId, String lookupTable) {
            failIf(Read.JOINING);
            return super.joining(tenantId, lookupTable);
        }
    }

    /** The hub's own fused-row reader, but the rows of {@code view} cannot be read. */
    static final class FailingRows extends FusedRowReader {
        final String view;

        FailingRows(String view, AgroalDataSource adminDs, AgroalDataSource readonlyDs) {
            this.view = view;
            this.adminDs = adminDs;
            this.readonlyDs = readonlyDs;
        }

        @Override
        RowEntryWriter.Rows rows(FusedView v, long tenantId) {
            if (v.view().equals(view)) throw new IllegalStateException("the fused rows cannot be read");
            return super.rows(v, tenantId);
        }
    }

    /** The hub's own fused-row reader, but an Entity's catalog cannot be read while {@code failing} holds. */
    static final class FailingCatalog extends FusedRowReader {
        boolean failing = true;

        FailingCatalog(AgroalDataSource adminDs, AgroalDataSource readonlyDs) {
            this.adminDs = adminDs;
            this.readonlyDs = readonlyDs;
        }

        @Override
        EntityViewCompiler.Sources catalog(EntityManifest m) {
            if (failing) throw new IllegalStateException("the catalog cannot be read");
            return super.catalog(m);
        }
    }

    /** IsoJoin fuses t_isoother and joins t_iso; its process iso-join is queued when a row of t_iso changes. */
    private void isoJoinWithItsProcess() {
        exec("CREATE TABLE connector.t_isoother (tenant_id bigint, _row_hash text, ref text, code text, id bigserial)");
        exec("INSERT INTO connector.t_isoother VALUES (4301, 'o1', 'R1', 'A')");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (4301, 'iso-other', 'connector', 't_isoother', '{}'::jsonb)");
        RegisteredTables.register(adminDs, 4301L, "t_isoother");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(4301)).contentType("application/yaml")
            .body("kind: Entity\nname: IsoJoin\nmatch: [ref]\nscopes: [iso]\nsources:\n  - table: t_isoother\n"
                + "    map: { ref: ref, code: code }\njoins:\n  - table: t_iso\n    from: code\n    to: code\n"
                + "    map: { code: iso_code }\n")
            .post("/api/entities/apply").then().statusCode(200);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES "
           + "(4301, 'iso-join', 'apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: iso-join }\nspec:\n  scope: iso\n"
           + "  on: { event: data.row.changed, table: connector.v_isojoin }\n  when: [ iso_code=A ]\n"
           + "  emit: { type: decision.iso-join, message: \"join\" }', 'iso', 'connector.v_isojoin', 'decision.iso-join')");
        RowWatchFixture.observeAll(adminDs);
    }

    /** The fan-out work rows queued for {@code process}. */
    private long fanOuts(String process) {
        return scalar("SELECT count(*) FROM core.process_fanout f JOIN core.process_manifest p ON p.id = f.process_id "
            + "WHERE p.tenant_id = 4301 AND p.name = '" + process + "'");
    }

    /** What IsoGood's process did on a change of {@code changed}: a decision on the fused row, or its fan-out queued. */
    private long entityWork(String changed) {
        return changed.equals("t_iso") ? entityDecisions() : fanOuts("iso-ent");
    }

    private ValidatableResponse letters() {
        return given().headers(TestIdentity.tenantAndUser(4301)).get("/api/platform/events/dead-letters").then().statusCode(200);
    }

    private void replayTheLetter() {
        int id = letters().extract().path("[0].id");
        given().headers(TestIdentity.tenantAndUser(4301)).post("/api/platform/events/dead-letters/" + id + "/replay")
            .then().statusCode(200);
        given().headers(TestIdentity.tenantAndUser(4301)).get("/api/platform/events/dead-letters?open=true")
            .then().statusCode(200).body("$", empty());
    }

    /**
     * #2633: the processes on an Entity could not be looked up, which used to mean "none listens" — the event passed them by,
     * kept nowhere. The ordinary process still decides; the event is kept for the Entity's, and its replay does their work:
     * a decision on the fused row, or the fan-out of a joined row.
     */
    @ParameterizedTest
    @EnumSource(Read.class)
    void entityTargetsThatCannotBeReadKeepTheEventForItsReplay(Read read) {
        isoGoodWithItsProcess();
        FailingTargets targets = new FailingTargets(read, store, entities);
        QuarkusMock.installMockForType(targets, EntityProcessTargets.class);

        changeAndSweep(read.changed);

        letters().body("consumer", contains("process")).body("target", contains(ProcessConsumer.ENTITIES_TARGET))
            .body("error", contains("a failure outside the database"));
        assertThat(entityWork(read.changed)).isZero();

        targets.failing = false;
        replayTheLetter();

        assertThat(entityWork(read.changed)).as("the Entity's process did its work, once").isEqualTo(1);
        if (read == Read.OBSERVING) assertThat(decisions()).as("the ordinary process decided, once").isEqualTo(1);
    }

    /**
     * #2633: an Entity that cannot be set up for the batch leaves a letter for each of its processes, on the table it fuses
     * and on the one it joins; the replay redoes that process alone.
     */
    @ParameterizedTest
    @ValueSource(strings = {"t_iso", "t_isoref"})
    void anEntityThatCannotBeSetUpLeavesALetterForEachOfItsProcesses(String changed) {
        isoGoodWithItsProcess();
        FailingCatalog catalog = new FailingCatalog(adminDs, readonlyDs);
        QuarkusMock.installMockForType(catalog, FusedRowReader.class);

        changeAndSweep(changed);

        letters().body("target", contains(ProcessConsumer.TARGET_PREFIX + "iso-ent"));
        assertThat(entityWork(changed)).isZero();

        catalog.failing = false;
        replayTheLetter();

        assertThat(entityWork(changed)).as("the replay did the process's work").isEqualTo(1);
    }

    /**
     * #2637 review: a replay goes on past a part that fails. The Entity fusing the changed table cannot read its rows; the
     * fan-out of the Entity joining it is still queued, and the replay fails, its letter open.
     */
    @Test
    void aReplayQueuesTheJoiningEntityPastAFusingEntityThatFails() {
        isoGoodWithItsProcess();
        isoJoinWithItsProcess();
        FailingTargets targets = new FailingTargets(Read.OBSERVING, store, entities);
        QuarkusMock.installMockForType(targets, EntityProcessTargets.class);
        changeAndSweep();
        assertThat(fanOuts("iso-join")).as("nothing is queued before the replay").isZero();
        targets.failing = false;
        QuarkusMock.installMockForType(new FailingRows("connector.v_isogood", adminDs, readonlyDs), FusedRowReader.class);

        int id = letters().body("target", contains(ProcessConsumer.ENTITIES_TARGET)).extract().path("[0].id");
        given().headers(TestIdentity.tenantAndUser(4301)).post("/api/platform/events/dead-letters/" + id + "/replay")
            .then().statusCode(500);

        assertThat(fanOuts("iso-join")).as("the joining Entity's fan-out is queued all the same").isEqualTo(1);
        given().headers(TestIdentity.tenantAndUser(4301)).get("/api/platform/events/dead-letters?open=true")
            .then().statusCode(200).body("id", contains(id));
    }
}
