package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.event.RowEventGate;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2168: every write path records what it changed in the run-table mutation ledger, in the write's own transaction.
 * Each case drives the real writer with a run of its own and reads the ledger back. The failure cases install a
 * trigger that refuses the ledger row of a sentinel tenant: the rows the write changed must roll back with it.
 */
@QuarkusTest
class RunMutationPathsIT {

    private static final long TENANT = 21_681;
    /** The tenant whose ledger rows the test trigger refuses. */
    private static final long SENTINEL = 21_689;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000021681001");
    private static final UUID SENTINEL_CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000021681009");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000021681002");
    private static final String RECIPIENT = "it@run-mutations.local";
    private static final String SOURCE = "test";
    private static final String MAPPING = "mut2168";

    @Inject DynamicTableWriter dynamic;
    @Inject HybridJsonbWriter hybrid;
    @Inject UnseenRowSweeper sweeper;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Every table a case made: {@code schema.table}. */
    private final List<String> made = new ArrayList<>();

    @BeforeEach
    void connectors() {
        clean();
        seedConnector(TENANT, CONNECTOR);
        seedConnector(SENTINEL, SENTINEL_CONNECTOR);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DROP TRIGGER IF EXISTS it2168_refuse ON connector.run_table_mutation");
        execSql(adminDs, "DROP FUNCTION IF EXISTS connector.it2168_refuse()");
        execSql(adminDs, "DELETE FROM core.notification_rule WHERE recipient = '" + RECIPIENT + "'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id IN (" + TENANT + ", " + SENTINEL + ")");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id IN (" + TENANT + ", " + SENTINEL + ")");
        for (String table : made) {
            String[] parts = table.split("\\.", 2);
            execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_schema = '" + parts[0]
                + "' AND table_name = '" + parts[1] + "'");
            execSql(adminDs, "DROP TABLE IF EXISTS " + table);
        }
        made.clear();
        // The runs go with their connector, and the ledger rows with their run.
        execSql(adminDs, "DELETE FROM connector.connector WHERE id IN ('" + CONNECTOR + "', '" + SENTINEL_CONNECTOR + "')");
    }

    @Test
    void a_keyed_rewrite_of_identical_rows_records_nothing() {
        MappingTarget.Table spec = keyed(newTable());
        UUID first = run(TENANT);
        UUID again = run(TENANT);

        write(spec, TENANT, first, row("A", 1), row("B", 1));
        write(spec, TENANT, again, row("A", 1), row("B", 1));

        assertThat(ledger(first)).containsExactly(at(spec) + " 2/0");
        assertThat(ledger(again)).isEmpty();
    }

    @ParameterizedTest(name = "gated={0}")
    @ValueSource(booleans = {false, true})
    void a_keyed_write_that_changes_one_row_records_one_written(boolean gated) {
        MappingTarget.Table spec = keyed(newTable());
        if (gated) subscribe(TENANT, at(spec));
        UUID first = run(TENANT);
        UUID second = run(TENANT);

        write(spec, TENANT, first, row("A", 1), row("B", 1));
        write(spec, TENANT, second, row("A", 2), row("B", 1));

        assertThat(outboxOf(TENANT, at(spec)))
            .as("the path under test ran: the gated one stages events, the other none")
            .isEqualTo(gated ? 3L : 0L);
        assertThat(ledger(second)).containsExactly(at(spec) + " 1/0");
    }

    @Test
    void a_full_refresh_that_loses_a_row_records_one_removed() {
        MappingTarget.Table spec = fullRefresh(newTable());
        UUID first = run(TENANT);
        UUID second = run(TENANT);
        write(spec, TENANT, first, row("A", 1), row("B", 1));
        write(spec, TENANT, second, row("A", 1));

        assertThat(sweeper.remove(spec, TENANT, SOURCE, second)).isEqualTo(1);

        assertThat(ledger(second)).containsExactly(at(spec) + " 0/1");
    }

    @Test
    void a_move_to_one_row_per_key_records_its_removed_duplicates() {
        String table = newTable();
        UUID first = run(TENANT);
        UUID second = run(TENANT);
        UUID third = run(TENANT);
        // Unkeyed, the table keeps both versions of A.
        write(unkeyed(table), TENANT, first, row("A", 1));
        write(unkeyed(table), TENANT, second, row("A", 2));

        // Keyed, the first write moves it to one row per key: the older A goes, the newer one is met unchanged.
        write(keyed(table), TENANT, third, row("A", 2));

        assertThat(rowsOf("connector." + table, TENANT)).isEqualTo(1);
        assertThat(ledger(third)).containsExactly("connector." + table + " 0/1");
    }

    @ParameterizedTest(name = "emitting={0}")
    @ValueSource(booleans = {false, true})
    void a_hybrid_write_records_changed_rows_only(boolean emitting) {
        HybridJsonbSpec spec = hybridSpec();
        if (emitting) subscribe(TENANT, spec.table());
        UUID first = run(TENANT);
        UUID second = run(TENANT);
        UUID third = run(TENANT);

        writeHybrid(spec, TENANT, CONNECTOR, first, item("A", 10), item("B", 20));
        // A unchanged, B changed, C new.
        writeHybrid(spec, TENANT, CONNECTOR, second, item("A", 10), item("B", 21), item("C", 30));
        assertThat(outboxOf(TENANT, spec.table()))
            .as("the path under test ran: the emitting one stages events, the other none")
            .isEqualTo(emitting ? 4L : 0L);
        // A promoted column rewritten under the same hash: no event, but the table changed.
        HybridJsonbSpec wider = new HybridJsonbSpec(spec.table(), "$.id", List.of(
            new PromotedColumn("amount", "$.amount", SqlType.BIGINT, Optional.empty()),
            new PromotedColumn("currency", "$.currency", SqlType.TEXT, Optional.empty())));
        writeHybrid(wider, TENANT, CONNECTOR, third, Map.of("id", "A", "amount", 10, "currency", "usd"));

        assertThat(outboxOf(TENANT, spec.table())).as("the rewrite raised no event").isEqualTo(emitting ? 4L : 0L);
        assertThat(ledger(first)).containsExactly(spec.table() + " 2/0");
        assertThat(ledger(second)).containsExactly(spec.table() + " 2/0");
        assertThat(ledger(third)).containsExactly(spec.table() + " 1/0");
    }

    /** The write paths of the spec's table, the two insert paths of each writer apart. */
    enum Path { DYNAMIC_BATCHED, DYNAMIC_GATED, UNSEEN_ROW_SWEEP, KEY_INDEX_MOVE, HYBRID, HYBRID_EMITTING }

    @ParameterizedTest
    @EnumSource(Path.class)
    void a_failure_after_the_rows_rolls_both_back(Path path) {
        String table = newTable();
        UUID failing = run(SENTINEL);
        String fqn;
        long rowsBefore;
        Runnable failingWrite;
        switch (path) {
            case DYNAMIC_BATCHED, DYNAMIC_GATED -> {
                fqn = "connector." + table;
                if (path == Path.DYNAMIC_GATED) subscribe(SENTINEL, fqn);
                rowsBefore = 0;
                failingWrite = () -> write(unkeyed(table), SENTINEL, failing, row("A", 1), row("B", 1));
            }
            case UNSEEN_ROW_SWEEP -> {
                fqn = "connector." + table;
                MappingTarget.Table spec = fullRefresh(table);
                write(spec, SENTINEL, run(SENTINEL), row("A", 1), row("B", 1));
                write(spec, SENTINEL, failing, row("A", 1));
                rowsBefore = 2;
                failingWrite = () -> sweeper.remove(spec, SENTINEL, SOURCE, failing);
            }
            case KEY_INDEX_MOVE -> {
                fqn = "connector." + table;
                write(unkeyed(table), SENTINEL, run(SENTINEL), row("A", 1));
                write(unkeyed(table), SENTINEL, run(SENTINEL), row("A", 2));
                rowsBefore = 2;
                failingWrite = () -> write(keyed(table), SENTINEL, failing, row("A", 2));
            }
            case HYBRID, HYBRID_EMITTING -> {
                HybridJsonbSpec spec = hybridSpec();
                fqn = spec.table();
                if (path == Path.HYBRID_EMITTING) subscribe(SENTINEL, fqn);
                rowsBefore = 0;
                failingWrite = () -> writeHybrid(spec, SENTINEL, SENTINEL_CONNECTOR, failing,
                    item("A", 10), item("B", 20));
            }
            default -> throw new IllegalStateException(path.name());
        }
        refuseTheSentinelsLedgerRows();

        assertThatThrownBy(failingWrite::run).hasStackTraceContaining("it2168 ledger refused");

        assertThat(rowsOf(fqn, SENTINEL)).as("the write's rows rolled back with its ledger row").isEqualTo(rowsBefore);
        assertThat(ledger(failing)).isEmpty();
        if (path == Path.DYNAMIC_GATED || path == Path.HYBRID_EMITTING) {
            assertThat(outboxOf(SENTINEL, fqn)).as("the staged events rolled back too").isZero();
        }
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private String newTable() {
        String table = "t_mut2168_" + System.nanoTime();
        made.add("connector." + table);
        return table;
    }

    private HybridJsonbSpec hybridSpec() {
        String table = "ext.mut2168_" + System.nanoTime();
        made.add(table);
        return new HybridJsonbSpec(table, "$.id", List.of(
            new PromotedColumn("amount", "$.amount", SqlType.BIGINT, Optional.empty())));
    }

    private static MappingTarget.Table unkeyed(String table) {
        return new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of());
    }

    private static MappingTarget.Table keyed(String table) {
        return new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of(), false,
            List.of("k"));
    }

    private static MappingTarget.Table fullRefresh(String table) {
        return new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of(), true);
    }

    private static String at(MappingTarget.Table spec) {
        return spec.schema() + "." + spec.name();
    }

    private static Map<String, Object> row(String key, int value) {
        return Map.of("k", key, "v", value);
    }

    private static Map<String, Object> item(String id, int amount) {
        return Map.of("id", id, "amount", amount);
    }

    /** One write of {@code rows} under {@code run}; a row's hash is its content. */
    @SafeVarargs
    private void write(MappingTarget.Table spec, long tenant, UUID run, Map<String, Object>... rows) {
        List<Map<String, Object>> sys = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            sys.add(Map.of("_row_hash", "h_" + row.get("k") + "_" + row.get("v"), "_tenant", tenant,
                "_mapping", MAPPING + "_" + spec.name(), "_run_id", run, "_mapping_version", 1, "_source", SOURCE));
        }
        runInTxAsSystem(utx, () -> dynamic.write(spec, List.of(rows), sys, tenant));
    }

    @SafeVarargs
    private void writeHybrid(HybridJsonbSpec spec, long tenant, UUID connector, UUID run, Map<String, Object>... items) {
        List<Map<String, Object>> sys = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Map<String, Object> s = new HashMap<>();
            s.put("_row_hash", "h_" + item.get("id") + "_" + item.get("amount"));
            s.put("_run_id", run);
            sys.add(s);
        }
        runInTxAsSystem(utx, () -> hybrid.write(spec, List.of(items), sys, tenant, connector, ENDPOINT));
    }

    /** A notification rule on {@code table}: the row-event gate is then on for the tenant's writes of it. */
    private void subscribe(long tenant, String table) {
        Jdbc.update(adminDs, "subscribe", "INSERT INTO core.notification_rule "
            + "(tenant_id, event_pattern, recipient, enabled, entity_filter) VALUES (?, ?, ?, TRUE, ?)", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, RowEventGate.DATA_ROW_CHANGED);
                ps.setString(3, RECIPIENT);
                ps.setString(4, table);
            });
    }

    /** The ledger refuses the sentinel tenant's rows: the write's last statement fails. */
    private void refuseTheSentinelsLedgerRows() {
        execSql(adminDs, "CREATE FUNCTION connector.it2168_refuse() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            + "IF NEW.tenant_id = " + SENTINEL + " THEN RAISE EXCEPTION 'it2168 ledger refused'; END IF; "
            + "RETURN NEW; END $$");
        execSql(adminDs, "CREATE TRIGGER it2168_refuse BEFORE INSERT ON connector.run_table_mutation "
            + "FOR EACH ROW EXECUTE FUNCTION connector.it2168_refuse()");
    }

    private long outboxOf(long tenant, String table) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = " + tenant
            + " AND entity = '" + table + "'");
    }

    private long rowsOf(String table, long tenant) {
        return scalar(adminDs, "SELECT count(*) FROM " + table + " WHERE tenant_id = " + tenant);
    }

    /** The run's ledger rows: {@code schema.table written/removed}. */
    private List<String> ledger(UUID run) {
        return Jdbc.query(adminDs, "ledger", "SELECT table_schema || '.' || table_name || ' ' || rows_written || '/' "
            + "|| rows_removed FROM connector.run_table_mutation WHERE run_id = ? ORDER BY table_name",
            ps -> ps.setObject(1, run), rs -> rs.getString(1));
    }

    private UUID run(long tenant) {
        UUID run = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector_run (id, tenant_id, connector_id, status, sync_mode, "
            + "triggered_by) VALUES ('" + run + "', " + tenant + ", '"
            + (tenant == SENTINEL ? SENTINEL_CONNECTOR : CONNECTOR) + "', 'Completed', 'Full', 'test')");
        return run;
    }

    private void seedConnector(long tenant, UUID connector) {
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + connector
            + "', " + tenant + ", 'mutations-" + connector + "', 'rest-generic')");
    }
}
