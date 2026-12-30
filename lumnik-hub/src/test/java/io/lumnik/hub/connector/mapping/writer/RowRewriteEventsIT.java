package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.event.RowEventGate;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.lumnik.hub.testsupport.JvmZone.inZone;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a row read again under another hash announces (#2552, #2603): the hash is an internal representation, so a
 * keyed row rewritten while no business column differs is no event, and one whose content changed is one update. The
 * hashes are written by hand, a stored and a new one.
 */
@QuarkusTest
class RowRewriteEventsIT {

    private static final long TENANT = 25_520;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000025520001");
    private static final String RECIPIENT = "it@row-hash-transition.local";
    private static final String SOURCE = "test";
    private static final String MAPPING = "rht2552";

    @Inject DynamicTableWriter dynamic;
    @Inject RefreshStage stage;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<String> made = new ArrayList<>();

    @BeforeEach
    void connector() {
        clean();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + CONNECTOR
            + "', " + TENANT + ", 'row-hash-transition', 'rest-generic')");
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.notification_rule WHERE recipient = '" + RECIPIENT + "'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id = " + TENANT);
        for (String table : made) {
            execSql(adminDs, "DROP TABLE IF EXISTS " + table);
            execSql(adminDs, "DROP TABLE IF EXISTS connector_refresh." + table.substring(table.indexOf('.') + 1));
        }
        made.clear();
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + CONNECTOR + "'");
    }

    @Test
    void a_keyed_row_rewritten_for_its_hash_alone_emits_no_event() {
        MappingTarget.Table spec = keyed(newTable());
        subscribe(table(spec));
        write(spec, run(), "stored-form", row("A", at(123_456_000), 1));
        assertThat(outboxOf(table(spec))).as("the row's insert").isEqualTo(1);

        write(spec, run(), "another-form", row("A", at(123_456_000), 1));

        assertThat(outboxOf(table(spec))).as("rewritten for its hash alone: no data.row.changed").isEqualTo(1);
        assertThat(hashOf(table(spec), "A")).isEqualTo("another-form");
    }

    /** #2552's own case: a change below the millisecond was never written; with its hash, it is, and announced. */
    @Test
    void a_keyed_row_whose_content_changed_with_its_hash_emits_one_update() {
        MappingTarget.Table spec = keyed(newTable());
        subscribe(table(spec));
        UUID before = run();
        UUID after = run();
        write(spec, before, "stored-form", row("A", at(123_456_000), 1));

        write(spec, after, "corrected-form", row("A", at(123_457_000), 1));

        assertThat(outboxOf(table(spec), "update")).as("a business column differs: one update").isEqualTo(1);
        assertThat(scalar(adminDs, "SELECT extract(microseconds FROM t)::bigint % 1000000 FROM " + table(spec)
            + " WHERE k = 'A'")).isEqualTo(123_457);
    }

    /** The microseconds the driver lost come back: the stored text changes, and that is an update. */
    @Test
    void a_keyed_time_of_day_whose_microseconds_come_back_emits_one_update() throws Exception {
        inZone("UTC", () -> {
            MappingTarget.Table spec = keyed(newTable());
            subscribe(table(spec));
            UUID before = run();
            UUID after = run();
            write(spec, before, "stored-form", row("A", driverTime("12:34:56.123"), 1));

            write(spec, after, "corrected-form", row("A", TimeOfDay.of(LocalTime.parse("12:34:56.123456")), 1));

            assertThat(outboxOf(table(spec), "update")).isEqualTo(1);
            assertThat(cell(table(spec), "A", "t")).isEqualTo("12:34:56.123456+00");
        });
    }

    /** A stage made by v1.23 or v1.24 still has its own column (#2604): what is left of it stops no full refresh. */
    @Test
    void a_stage_left_with_the_retired_column_still_publishes() {
        MappingTarget.Table spec = new MappingTarget.Table("connector", newTable(), true, MappingTarget.OnConflict.SKIP,
            List.of(), true);
        UUID first = run();
        write(spec, first, "h1", row("A", at(0), 1));
        stage.publish(spec, TENANT, SOURCE, first, CONNECTOR, true, new OwnedRunScope("test"));
        execSql(adminDs, "ALTER TABLE " + DynamicTableWriter.fqn(RefreshStage.of(spec))
            + " ADD COLUMN _row_hash_form_one text");
        UUID second = run();
        write(spec, second, "h2", row("A", at(0), 2));

        stage.publish(spec, TENANT, SOURCE, second, CONNECTOR, true, new OwnedRunScope("test"));

        assertThat(hashOf(table(spec), "A")).isEqualTo("h2");
        assertThat(scalar(adminDs, "SELECT count(*) FROM pg_attribute WHERE attrelid = '" + table(spec)
            + "'::regclass AND attname = '_row_hash_form_one'")).as("never in the live table").isZero();
    }

    /** V160 takes the retired column from every stage that has it, and leaves the rows staged there. */
    @Test
    void the_migration_takes_the_retired_column_from_a_stage() throws Exception {
        MappingTarget.Table spec = new MappingTarget.Table("connector", newTable(), true, MappingTarget.OnConflict.SKIP,
            List.of(), true);
        write(spec, run(), "h1", row("A", at(0), 1));
        String made = DynamicTableWriter.fqn(RefreshStage.of(spec));
        execSql(adminDs, "ALTER TABLE " + made + " ADD COLUMN _row_hash_form_one text");

        try (InputStream sql = getClass().getResourceAsStream(
                "/db/migration/connector/V160__refresh_stage_without_form_one.sql")) {
            execSql(adminDs, new String(sql.readAllBytes(), StandardCharsets.UTF_8));
        }

        assertThat(scalar(adminDs, "SELECT count(*) FROM pg_attribute WHERE attrelid = '" + made
            + "'::regclass AND attname = '_row_hash_form_one'")).isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM " + made)).isEqualTo(1);
    }

    private String newTable() {
        String table = "t_rht2552_" + System.nanoTime();
        made.add("connector." + table);
        return table;
    }

    private static MappingTarget.Table keyed(String table) {
        return new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of(), false,
            List.of("k"));
    }

    private static String table(MappingTarget.Table spec) {
        return spec.schema() + "." + spec.name();
    }

    /** 2024-12-14 09:53:20, with {@code nanos} below the second. */
    static Timestamp at(int nanos) {
        Timestamp t = new Timestamp(1734170000000L);
        t.setNanos(nanos);
        return t;
    }

    /** A row whose {@code t} is a timestamp or a time of day. */
    private static Map<String, Object> row(String key, Object t, int value) {
        return Map.of("k", key, "t", t, "v", value, "j", Map.of("n", value));
    }

    /** The java.sql.Time pgJDBC builds for a {@code time} in a UTC JVM: 1970-01-01, to the millisecond. */
    private static Time driverTime(String text) {
        return new Time(LocalTime.parse(text).toNanoOfDay() / 1_000_000);
    }

    private void write(MappingTarget.Table spec, UUID run, String hash, Map<String, Object> row) {
        runInTxAsSystem(utx, () -> dynamic.write(spec, List.of(row), List.of(sys(spec, run, hash)), TENANT));
    }

    private static Map<String, Object> sys(MappingTarget.Table spec, UUID run, String hash) {
        return Map.of("_row_hash", hash, "_tenant", TENANT, "_mapping", MAPPING + "_" + spec.name(), "_run_id", run,
            "_mapping_version", 1, "_source", SOURCE);
    }

    private void subscribe(String table) {
        Jdbc.update(adminDs, "subscribe", "INSERT INTO core.notification_rule "
            + "(tenant_id, event_pattern, recipient, enabled, entity_filter) VALUES (?, ?, ?, TRUE, ?)", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, RowEventGate.DATA_ROW_CHANGED);
                ps.setString(3, RECIPIENT);
                ps.setString(4, table);
            });
    }

    private long outboxOf(String table) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = " + TENANT
            + " AND entity = '" + table + "'");
    }

    private long outboxOf(String table, String op) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = " + TENANT
            + " AND entity = '" + table + "' AND payload->>'op' = '" + op + "'");
    }

    private String hashOf(String table, String key) {
        return cell(table, key, "_row_hash");
    }

    private String cell(String table, String key, String column) {
        return Jdbc.queryOne(adminDs, "cell", "SELECT " + column + "::text FROM " + table + " WHERE k = ?",
            ps -> ps.setString(1, key), rs -> rs.getString(1)).orElseThrow();
    }

    private UUID run() {
        UUID run = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector_run (id, tenant_id, connector_id, status, sync_mode, "
            + "triggered_by) VALUES ('" + run + "', " + TENANT + ", '" + CONNECTOR + "', 'Completed', 'Full', 'test')");
        return run;
    }
}
