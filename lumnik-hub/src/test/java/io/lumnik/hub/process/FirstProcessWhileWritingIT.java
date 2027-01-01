package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.connector.mapping.writer.RefreshStage;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.event.SecondAskGate;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2876: the first Process on a table, applied while a write that asked « who listens » before it goes on. Whatever the
 * order, each row the write lands is one the Process knows: read by its starting point, or told by an event.
 */
@QuarkusTest
class FirstProcessWhileWritingIT {

    private static final long TENANT = 28_761;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000028761001");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000028761002");
    private static final String SOURCE = "it2876";

    /** The three writers of rows, and what each writes to. */
    enum Writer { DYNAMIC, REFRESH, HYBRID }

    @Inject DynamicTableWriter dynamic;
    @Inject RefreshStage refresh;
    @Inject HybridJsonbWriter hybrid;
    @Inject RowBaseline baseline;
    @Inject RowEventGate gate;
    @Inject EntityRegistry entities;
    @Inject EntityProcessTargets targets;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final String name = "fpw" + System.nanoTime();
    private final UUID run = UUID.randomUUID();
    private final UUID process = UUID.randomUUID();
    private String table;
    private int pagesAtApply;

    @BeforeEach
    void connector() {
        clean();
        RowBaseline worker = ClientProxy.unwrap(baseline);   // a field written on the proxy is not the bean's
        pagesAtApply = worker.pagesAtApply;
        worker.pagesAtApply = 10;
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, tags) VALUES ('" + CONNECTOR + "', "
            + TENANT + ", 'it-2876', 'rest-generic', '{fpw}')");   // the Process's scope: it reads no table out of it
        execSql(adminDs, "INSERT INTO connector.connector_run (id, tenant_id, connector_id, status, sync_mode, triggered_by) "
            + "VALUES ('" + run + "', " + TENANT + ", '" + CONNECTOR + "', 'Completed', 'Full', 'test')");
    }

    @AfterEach
    void after() {
        ClientProxy.unwrap(baseline).pagesAtApply = pagesAtApply;
        clean();
    }

    private void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + name + "'");
        execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_name = '" + name + "'");
        for (String made : List.of("connector.t_" + name, "connector_refresh.t_" + name, "ext." + name))
            execSql(adminDs, "DROP TABLE IF EXISTS " + made);
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + CONNECTOR + "'");
    }

    /** The write is under way, held by a lock as a large file holds it for its length: the starting point waits for it. */
    @ParameterizedTest
    @EnumSource(Writer.class)
    void theStartingPointReadsWhatAWriteInFlightLands(Writer writer) throws Exception {
        write(writer, "A", "OK");
        CompletableFuture<Void> writing;
        try (Connection held = adminDs.getConnection(); Statement st = held.createStatement()) {
            held.setAutoCommit(false);
            st.execute("LOCK TABLE " + table + " IN SHARE ROW EXCLUSIVE MODE");
            writing = CompletableFuture.runAsync(() -> write(writer, "B", "KO"), TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, held);

            applied();
            assertThat(baseline.takeNow(process)).as("a write that told nobody is not over").isFalse();
            assertThat(phase()).isEqualTo("BASELINING");
            held.commit();
        }
        writing.get(30, TimeUnit.SECONDS);
        execSql(adminDs, "UPDATE core.process_row_watch SET leased_until = NULL WHERE process_id = '" + process + "'");

        assertThat(baseline.takeNow(process)).isTrue();
        assertThat(inside()).as("B, landed with no event, is in the starting point").isEqualTo(1);
    }

    /** The write has asked, and not begun: the Process is applied and observes, and the write asks again. */
    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriteNotBegunYetTellsTheProcessAppliedMeanwhile(Writer writer) {
        write(writer, "A", "OK");
        QuarkusMock.installMockForType(SecondAskGate.afterTheFirstAnswer(ClientProxy.unwrap(gate), table, () -> {
            applied();
            assertThat(baseline.takeNow(process)).as("nothing is being written").isTrue();
        }), RowEventGate.class);

        write(writer, "B", "KO");

        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = " + TENANT + " AND entity = '"
            + table + "'")).as("B is told").isEqualTo(1);
    }

    /**
     * The write has asked, then another hub instance applies an Entity over the table and its first Process. This node does
     * not know the Entity, or knows it as it was, over another table: it must not take that for nobody.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWriteNotBegunYetTellsTheProcessOnAnEntityAnotherInstanceApplied(boolean knownBefore) {
        write(Writer.DYNAMIC, "A", "OK");
        if (knownBefore) {
            stored("t_elsewhere");
            assertThat(entities.findReloadingIfMissing(TENANT, name)).isNotNull();
        }
        QuarkusMock.installMockForType(SecondAskGate.afterTheFirstAnswer(ClientProxy.unwrap(gate), table, () -> {
            stored("t_" + name);
            applied("connector.v_" + name);
        }), RowEventGate.class);

        write(Writer.DYNAMIC, "B", "KO");

        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = " + TENANT + " AND entity = '"
            + table + "'")).as("B is told").isEqualTo(1);
    }

    /** The event told is evaluated on the Entity as it is stored, here too: read on the former one, it would reach nobody. */
    @Test
    void anEventReachesTheProcessOfAnEntityAnotherInstanceChanged() {
        table = "connector.t_" + name;
        stored("t_elsewhere");
        assertThat(entities.findReloadingIfMissing(TENANT, name)).isNotNull();
        applied("connector.v_" + name);
        assertThat(targets.observing(TENANT, table)).isEmpty();

        stored("t_" + name);

        assertThat(targets.observing(TENANT, table)).singleElement().satisfies(t -> assertThat(t.process().name()).isEqualTo("fpw"));
    }

    /** The Entity over {@code source}, as another instance's apply leaves it: in the table, never in this node's memory. */
    private void stored(String source) {
        execSql(adminDs, "INSERT INTO connector.entity_manifest (name, yaml_text, owner_tenant_id) VALUES ('" + name
            + "', 'kind: Entity\nname: " + name + "\nmatch: [code]\nsources:\n  - table: " + source
            + "\n    map: { code: code, etat: etat }\n', " + TENANT + ") ON CONFLICT (name) DO UPDATE SET yaml_text = "
            + "excluded.yaml_text");
    }

    private String phase() {
        return Jdbc.queryOne(adminDs, "phase", "SELECT phase FROM core.process_row_watch WHERE process_id = ?",
            ps -> ps.setObject(1, process), rs -> rs.getString(1)).orElseThrow();
    }

    private long inside() {
        return scalar(adminDs, "SELECT count(*) FROM core.process_row_subject WHERE process_id = '" + process
            + "' AND state = 'INSIDE'");
    }

    /** A Process as an apply commits it, its watch at its start. */
    private void applied() {
        applied(table);
    }

    private void applied(String on) {
        execSql(adminDs, "INSERT INTO core.process_manifest (id, tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES ('"
            + process + "', " + TENANT + ", 'fpw', 'apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: fpw }\nspec:\n"
            + "  scope: fpw\n  on: { event: data.row.changed, table: " + on + " }\n  when: [ \"etat=KO\" ]\n"
            + "  emit: { type: decision.fpw, message: \"{code}\", key: code }\n', 'fpw', '" + on + "', 'decision.fpw')");
        Jdbc.transaction(adminDs, "reset", c -> {
            RowWatchStore.reset(c, TENANT, process, "it", "the test applied it");
        });
    }

    private void write(Writer writer, String code, String etat) {
        table = writer == Writer.HYBRID ? "ext." + name : "connector.t_" + name;
        Map<String, Object> sys = new HashMap<>(Map.of("_row_hash", "h_" + code + "_" + etat, "_tenant", TENANT, "_mapping", name,
            "_run_id", run, "_mapping_version", 1, "_source", SOURCE));
        Map<String, Object> row = Map.of("code", code, "etat", etat);
        MappingTarget.Table spec = new MappingTarget.Table("connector", "t_" + name, true, MappingTarget.OnConflict.SKIP,
            List.of(), writer == Writer.REFRESH);
        runInTxAsSystem(utx, () -> {
            switch (writer) {
                case DYNAMIC -> dynamic.write(spec, List.of(row), List.of(sys), TENANT);
                case REFRESH -> {
                    dynamic.write(spec, List.of(row), List.of(sys), TENANT);
                    refresh.publish(spec, TENANT, SOURCE, run, CONNECTOR, false, new OwnedRunScope("it"));
                }
                case HYBRID -> hybrid.write(new HybridJsonbSpec(table, "$.code", List.of(new PromotedColumn("code", "$.code",
                    SqlType.TEXT, Optional.empty()), new PromotedColumn("etat", "$.etat", SqlType.TEXT, Optional.empty()))),
                    List.of(row), List.of(sys), TENANT, CONNECTOR, ENDPOINT);
            }
        });
    }
}
