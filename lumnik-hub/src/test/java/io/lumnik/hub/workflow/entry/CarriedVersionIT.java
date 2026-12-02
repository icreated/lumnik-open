package io.lumnik.hub.workflow.entry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.event.RowEventGate;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: a write to a table a Workflow with entries watches carries that Workflow's key and status, as PostgreSQL wrote
 * them, in the event's own {@code carried} column; the payload a webhook receives does not change (spec §9, §14 10c).
 */
@QuarkusTest
class CarriedVersionIT {

    private static final long TENANT = 22_321;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000022321001");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000022321002");
    private static final String RECIPIENT = "it@carried-version.local";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject DynamicTableWriter dynamic;
    @Inject HybridJsonbWriter hybrid;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<String> made = new ArrayList<>();

    @BeforeEach
    void connector() {
        clean();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + CONNECTOR
            + "', " + TENANT + ", 'carried-" + CONNECTOR + "', 'rest-generic')");
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM core.notification_rule WHERE recipient = '" + RECIPIENT + "'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id = " + TENANT);
        for (String table : made) {
            String[] parts = table.split("\\.", 2);
            execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_schema = '" + parts[0]
                + "' AND table_name = '" + parts[1] + "'");
            execSql(adminDs, "DROP TABLE IF EXISTS " + table);
        }
        made.clear();
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + CONNECTOR + "'");
    }

    /** A Workflow with entries on {@code table}, as its apply stores it: the gate reads its key and status. */
    private void watch(String table, String key, String status) {
        Jdbc.update(adminDs, "watch", "INSERT INTO core.workflow_manifest "
            + "(tenant_id, name, yaml_text, scope, on_table, on_column, entries_key) "
            + "VALUES (?, ?, '', 'logistics', ?, ?, ?)", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, "carried-" + System.nanoTime());
                ps.setString(3, table);
                ps.setString(4, status);
                ps.setString(5, key);
            });
    }

    private void write(MappingTarget.Table spec, Map<String, Object> row) {
        Map<String, Object> sys = Map.of("_row_hash", "h_" + row.get("loading_no") + "_" + row.get("status"),
            "_tenant", TENANT, "_mapping", "carried_" + spec.name(), "_run_id", UUID.randomUUID(),
            "_mapping_version", 1, "_source", "test");
        runInTxAsSystem(utx, () -> dynamic.write(spec, List.of(row), List.of(sys), TENANT));
    }

    /** Each data.row.changed of {@code entity}, in the order a consumer reads them: carried, then payload. */
    private List<Map<String, Object>> events(String entity) {
        return Jdbc.query(adminDs, "events", "SELECT carried::text, payload::text FROM core.event_outbox "
            + "WHERE tenant_id = ? AND event_type = 'data.row.changed' AND entity = ? ORDER BY xact_id, id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, entity);
            }, rs -> {
                Map<String, Object> e = new HashMap<>();
                e.put("carried", rs.getString(1) == null ? null : parse(rs.getString(1)));
                e.put("payload", parse(rs.getString(2)));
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

    private MappingTarget.Table keyedTable() {
        String table = "t_carried_" + System.nanoTime();
        made.add("connector." + table);
        return new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of(), false,
            List.of("loading_no"));
    }

    @Test
    void a_keyed_write_carries_key_and_status_as_postgres_text() {
        MappingTarget.Table spec = keyedTable();
        watch("connector." + spec.name(), "loading_no", "status");
        write(spec, Map.of("loading_no", 42L, "status", "PREPARING"));
        write(spec, Map.of("loading_no", 42L, "status", "READY"));

        assertThat(events("connector." + spec.name())).extracting(e -> e.get("carried")).containsExactly(
            Map.of("loading_no", "42", "status", "PREPARING"),
            Map.of("loading_no", "42", "status", "READY"));
    }

    @Test
    void the_delivered_payload_is_unchanged() {
        MappingTarget.Table spec = keyedTable();
        watch("connector." + spec.name(), "loading_no", "status");
        write(spec, Map.of("loading_no", 42L, "status", "READY"));

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) events("connector." + spec.name()).get(0).get("payload");
        assertThat(payload).containsOnlyKeys("entity", "entity_key", "op", "run_id");
    }

    @Test
    void a_hybrid_write_carries_promoted_columns() {
        String table = "ext.carried_lab_" + System.nanoTime();
        made.add(table);
        HybridJsonbSpec spec = new HybridJsonbSpec(table, "$.id", List.of(
            new PromotedColumn("sample", "$.sample", SqlType.TEXT, Optional.empty()),
            new PromotedColumn("state", "$.state", SqlType.TEXT, Optional.empty())));
        watch(table, "sample", "state");
        Map<String, Object> item = Map.of("id", "AR-22", "sample", "AR-22", "state", "to_be_verified");
        Map<String, Object> sys = new HashMap<>();
        sys.put("_row_hash", "h_AR-22");
        sys.put("_run_id", UUID.randomUUID());
        runInTxAsSystem(utx, () -> hybrid.write(spec, List.of(item), List.of(sys), TENANT, CONNECTOR, ENDPOINT));

        assertThat(events(table)).extracting(e -> e.get("carried"))
            .containsExactly(Map.of("sample", "AR-22", "state", "to_be_verified"));
    }

    @Test
    void no_entry_no_carried() {
        MappingTarget.Table spec = keyedTable();
        Jdbc.update(adminDs, "subscribe", "INSERT INTO core.notification_rule "
            + "(tenant_id, event_pattern, recipient, enabled, entity_filter) VALUES (?, ?, ?, TRUE, ?)", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, RowEventGate.DATA_ROW_CHANGED);
                ps.setString(3, RECIPIENT);
                ps.setString(4, "connector." + spec.name());
            });
        write(spec, Map.of("loading_no", 42L, "status", "READY"));

        List<Map<String, Object>> events = events("connector." + spec.name());
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("carried")).isNull();
    }

    @Test
    void a_carried_column_the_table_lacks_is_null_and_the_write_succeeds() {
        MappingTarget.Table spec = keyedTable();
        watch("connector." + spec.name(), "loading_no", "statut");
        write(spec, Map.of("loading_no", 42L, "status", "READY"));

        Map<String, Object> carried = new HashMap<>();
        carried.put("loading_no", "42");
        carried.put("statut", null);
        assertThat(events("connector." + spec.name())).extracting(e -> e.get("carried")).containsExactly(carried);
    }

    /** A Workflow keyed by the hybrid table's own key: external_id is carried as the table holds it (code review). */
    @Test
    void a_hybrid_table_carries_its_own_key_column() {
        String table = "ext.carried_key_" + System.nanoTime();
        made.add(table);
        HybridJsonbSpec spec = new HybridJsonbSpec(table, "$.id", List.of(
            new PromotedColumn("state", "$.state", SqlType.TEXT, Optional.empty())));
        watch(table, "external_id", "state");
        Map<String, Object> item = Map.of("id", "AR-22", "state", "to_be_verified");
        Map<String, Object> sys = new HashMap<>();
        sys.put("_row_hash", "h_AR-22_key");
        sys.put("_run_id", UUID.randomUUID());
        runInTxAsSystem(utx, () -> hybrid.write(spec, List.of(item), List.of(sys), TENANT, CONNECTOR, ENDPOINT));

        assertThat(events(table)).extracting(e -> e.get("carried"))
            .containsExactly(Map.of("external_id", "AR-22", "state", "to_be_verified"));
    }
}
