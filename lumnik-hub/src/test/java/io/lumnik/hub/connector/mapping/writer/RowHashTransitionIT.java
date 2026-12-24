package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.event.RunTableStats;
import io.lumnik.hub.connector.event.RunTableStats.HashTransition;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.event.RowEventGate;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * #2552's transition, decided with Sergey. A row stored before the fix carries its form-1 hash; read again, it gets
 * the corrected one. A keyed table rewrites it, and that is no business event unless a business column differs: the
 * hash is an internal representation, and a migration only when the row's hash form moved. A keyless table inserts;
 * the write looks the form-1 hash up and compares the two rows' contents, so the run warns only about a row now stored
 * twice. A full refresh, the remedy for a single-file endpoint, counts nothing.
 *
 * <p>The keyed cases write their hashes by hand, a stored and a corrected one: the keyed path compares the content,
 * not the hash. The keyless cases write the real ones, the form-1 hash being what the probe looks up. The rows hold a
 * time with microseconds, the value whose form changed, and a jsonb cell.
 */
@QuarkusTest
class RowHashTransitionIT {

    private static final long TENANT = 25_520;
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000025520001");
    private static final String RECIPIENT = "it@row-hash-transition.local";
    private static final String SOURCE = "test";
    private static final String MAPPING = "rht2552";

    @Inject DynamicTableWriter dynamic;
    @Inject RowHasher hasher;
    @Inject RunTableStats stats;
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
        UUID before = run();
        UUID after = run();
        write(spec, before, "stored-form", row("A", at(123_456_000), 1));
        assertThat(outboxOf(table(spec))).as("the row's insert, before the fix").isEqualTo(1);
        stats.takeHashTransition(before);

        write(spec, after, "corrected-form", row("A", at(123_456_000), 1));

        assertThat(outboxOf(table(spec))).as("rewritten for its hash alone: no data.row.changed").isEqualTo(1);
        assertThat(hashOf(table(spec), "A")).isEqualTo("corrected-form");
        assertThat(stats.takeHashTransition(after)).containsExactly(Map.entry(table(spec), new HashTransition(1, 0)));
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
        assertThat(stats.takeHashTransition(after)).isEmpty();
    }

    /**
     * A rewrite whose hash moved for another reason than #2552's forms (its value has no digit below the millisecond):
     * still no event, its business columns being the same, and no migration either. The hashes are written by hand.
     */
    @Test
    void a_keyed_rewrite_whose_form_did_not_move_is_silent_and_not_counted() {
        MappingTarget.Table spec = keyed(newTable());
        subscribe(table(spec));
        UUID before = run();
        UUID after = run();
        write(spec, before, "stored-form", row("A", at(123_000_000), 1));

        write(spec, after, "another-form", row("A", at(123_000_000), 1));

        assertThat(outboxOf(table(spec))).as("the insert only").isEqualTo(1);
        assertThat(hashOf(table(spec), "A")).isEqualTo("another-form");
        assertThat(stats.takeHashTransition(after)).isEmpty();
    }

    @Test
    void without_a_subscription_the_rewrite_is_counted_too() {
        MappingTarget.Table spec = keyed(newTable());
        UUID before = run();
        UUID after = run();
        write(spec, before, "stored-form", row("A", at(123_456_000), 1));

        write(spec, after, "corrected-form", row("A", at(123_456_000), 1));

        assertThat(outboxOf(table(spec))).isZero();
        assertThat(hashOf(table(spec), "A")).isEqualTo("corrected-form");
        assertThat(stats.takeHashTransition(after)).containsExactly(Map.entry(table(spec), new HashTransition(1, 0)));
    }

    /**
     * A row stored under its form-1 hash, read again: inserted under its corrected hash, and the probe finds the older
     * one, so it is counted, once. A conflict is not, whether it does nothing or touches the row ({@code on-conflict:
     * update} returns it, as no insert).
     */
    @ParameterizedTest
    @EnumSource(value = MappingTarget.OnConflict.class, names = {"SKIP", "UPDATE"})
    void a_keyless_row_stored_under_its_form_one_hash_is_counted_once(MappingTarget.OnConflict onConflict) {
        MappingTarget.Table spec = keyless(newTable(), onConflict);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID before = run();
        UUID first = run();
        UUID again = run();
        write(spec, before, RowHasher.hashFormOne(row), row);

        write(spec, first, hasher.hash(row), row);
        write(spec, again, hasher.hash(row), row);

        assertThat(rowsOf(table(spec))).as("stored under both, matched by nothing").isEqualTo(2);
        assertThat(stats.takeHashTransition(first)).containsExactly(Map.entry(table(spec), new HashTransition(0, 1)));
        assertThat(stats.takeHashTransition(again)).as("a conflict inserts nothing").isEmpty();
    }

    /**
     * #2552's own case, keyless: two timestamps in one millisecond were one row, under one form-1 hash; the first was
     * stored, the collision lost the second. Read again, both are inserted under their corrected hashes, beside the row
     * stored before. Only the first is stored twice: the second is recovered.
     */
    @Test
    void of_two_rows_sharing_one_form_one_hash_only_the_one_stored_before_is_counted() {
        MappingTarget.Table spec = keyless(newTable(), MappingTarget.OnConflict.SKIP);
        Map<String, Object> first = row("A", at(123_456_000), 1);
        Map<String, Object> second = row("A", at(123_789_000), 1);
        assertThat(RowHasher.hashFormOne(second)).as("one millisecond, one form-1 hash").isEqualTo(RowHasher.hashFormOne(first));
        UUID before = run();
        UUID again = run();
        write(spec, before, RowHasher.hashFormOne(first), first);

        write(spec, again, first, second);

        assertThat(rowsOf(table(spec))).isEqualTo(3);
        assertThat(stats.takeHashTransition(again)).containsExactly(Map.entry(table(spec), new HashTransition(0, 1)));
    }

    /**
     * A distinct row on the whole millisecond, stored under its corrected hash, which is the form-1 hash of a row a
     * microsecond later: that row, inserted, is no copy of it. No movement, so no warning at the run's end.
     */
    @Test
    void a_distinct_row_on_the_whole_millisecond_is_no_legacy_copy() {
        MappingTarget.Table spec = keyless(newTable(), MappingTarget.OnConflict.SKIP);
        Map<String, Object> wholeMillisecond = row("A", at(123_000_000), 1);
        Map<String, Object> later = row("A", at(123_456_000), 1);
        assertThat(hasher.hash(wholeMillisecond)).as("its hash is the later row's form 1")
            .isEqualTo(RowHasher.hashFormOne(later));
        UUID before = run();
        UUID again = run();
        write(spec, before, wholeMillisecond);

        write(spec, again, later);

        assertThat(rowsOf(table(spec))).isEqualTo(2);
        assertThat(stats.takeHashTransition(again)).isEmpty();
    }

    /** The property the probe is for: a new row with microseconds, no older form stored, is no warning. */
    @Test
    void a_new_keyless_row_with_microseconds_is_not_counted() {
        MappingTarget.Table spec = keyless(newTable(), MappingTarget.OnConflict.SKIP);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID first = run();

        write(spec, first, hasher.hash(row), row);

        assertThat(stats.takeHashTransition(first)).isEmpty();
    }

    /** One chunk: a row stored before, a row without microseconds, a new row with them. Only the first is counted. */
    @Test
    void a_chunk_counts_only_its_rows_stored_under_both() {
        MappingTarget.Table spec = keyless(newTable(), MappingTarget.OnConflict.SKIP);
        Map<String, Object> storedBefore = row("A", at(123_456_000), 1);
        Map<String, Object> wholeMillisecond = row("B", at(123_000_000), 2);
        Map<String, Object> newRow = row("C", at(654_321_000), 3);
        UUID before = run();
        UUID chunk = run();
        write(spec, before, RowHasher.hashFormOne(storedBefore), storedBefore);

        write(spec, chunk, storedBefore, wholeMillisecond, newRow);

        assertThat(stats.takeHashTransition(chunk)).containsExactly(Map.entry(table(spec), new HashTransition(0, 1)));
    }

    // ── #2601: a time of day, as the jdbc reader now hands it over ──────────────
    // In UTC, the zone of every deployed hub: the row stored before holds the java.sql.Time pgJDBC built there, bound
    // as a hub bound it then.

    /** Its text stored is the same: rewritten for its hash alone, silent, and counted. */
    @Test
    void a_keyed_time_of_day_with_milliseconds_is_rewritten_silently_and_counted() throws Exception {
        inZone("UTC", () -> {
            MappingTarget.Table spec = keyed(newTable());
            subscribe(table(spec));
            UUID before = run();
            UUID after = run();
            write(spec, before, "stored-form", row("A", driverTime("12:34:56.123"), 1));
            stats.takeHashTransition(before);

            write(spec, after, "corrected-form", row("A", TimeOfDay.of(LocalTime.parse("12:34:56.123")), 1));

            assertThat(outboxOf(table(spec))).as("the insert only").isEqualTo(1);
            assertThat(cell(table(spec), "A", "t")).isEqualTo("12:34:56.123+00");
            assertThat(stats.takeHashTransition(after)).containsExactly(Map.entry(table(spec), new HashTransition(1, 0)));
        });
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
            assertThat(stats.takeHashTransition(after)).isEmpty();
        });
    }

    /** Keyless: the row stored under its form-1 hash holds the same text, so it is stored twice, and counted. */
    @Test
    void a_keyless_time_of_day_stored_before_is_counted_once() throws Exception {
        inZone("UTC", () -> {
            MappingTarget.Table spec = keyless(newTable(), MappingTarget.OnConflict.SKIP);
            Map<String, Object> storedBefore = row("A", driverTime("12:34:56.123"), 1);
            Map<String, Object> readNow = row("A", TimeOfDay.of(LocalTime.parse("12:34:56.123")), 1);
            assertThat(hasher.hash(storedBefore)).as("its hash then is its form 1 now")
                .isEqualTo(RowHasher.hashFormOne(readNow));
            UUID before = run();
            UUID again = run();
            write(spec, before, storedBefore);

            write(spec, again, readNow);

            assertThat(rowsOf(table(spec))).isEqualTo(2);
            assertThat(stats.takeHashTransition(again)).containsExactly(Map.entry(table(spec), new HashTransition(0, 1)));
        });
    }

    /**
     * #2603: a full refresh that replaces a row stored under its form-1 hash by the same row under its corrected hash
     * announces nothing: the publication removes the old version and inserts the new, and their business columns are
     * the same. The run counts it, a hash-only migration.
     */
    @Test
    void a_full_refresh_replacing_a_row_by_its_corrected_hash_announces_nothing_and_counts_it() {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID before = run();
        UUID refresh = run();
        write(keyless(spec.name(), MappingTarget.OnConflict.SKIP), before, RowHasher.hashFormOne(row), row);
        subscribe(live);

        write(spec, refresh, hasher.hash(row), row);
        stage.publish(spec, TENANT, SOURCE, refresh, CONNECTOR, true);

        assertThat(outboxOf(live)).as("no insert").isZero();
        assertThat(rowsOf(live)).isEqualTo(1);
        assertThat(hashOf(live, "A")).isEqualTo(hasher.hash(row));
        assertThat(stats.takeHashTransition(refresh)).containsExactly(Map.entry(live, new HashTransition(1, 0)));
    }

    /**
     * A stage made before #2603 has no form-1 column until a chunk is staged into it: a run that wrote its last chunk
     * before the upgrade and resumes at the end of its file publishes the stage as it stands. None of its rows carries
     * a form-1 hash, so none is paired: the publication goes through, as it did before #2603.
     */
    @ParameterizedTest(name = "sweep {0}")
    @ValueSource(booleans = {true, false})
    void a_stage_made_before_the_form_one_column_still_publishes(boolean sweep) {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID before = run();
        UUID refresh = run();
        write(keyless(spec.name(), MappingTarget.OnConflict.SKIP), before, RowHasher.hashFormOne(row), row);
        write(spec, refresh, hasher.hash(row), row);
        execSql(adminDs, "ALTER TABLE " + DynamicTableWriter.fqn(RefreshStage.of(spec)) + " DROP COLUMN "
            + RefreshStage.FORM_ONE);

        if (sweep) stage.publish(spec, TENANT, SOURCE, refresh, CONNECTOR, true);
        else stage.publishResumed(spec, TENANT, SOURCE, refresh, CONNECTOR);

        assertThat(rowsOf(live)).isEqualTo(sweep ? 1 : 2);
        assertThat(stats.takeHashTransition(refresh)).isEmpty();
    }

    /**
     * The name is reserved on every table: another writer of the shared table (another tenant's included) cannot give
     * it a column of the stage's name, so it cannot stop the table's full refresh either. Its write is refused in
     * words, and the full refresh publishes.
     */
    @Test
    void another_writer_cannot_give_the_live_table_a_column_of_the_stages_name() {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID refresh = run();
        write(spec, refresh, hasher.hash(row), row);
        Map<String, Object> theirs = Map.of("k", "B", "v", 2, RefreshStage.FORM_ONE, "their value");

        assertThat(connectorFailure(() -> write(keyless(spec.name(), MappingTarget.OnConflict.SKIP), run(),
            hasher.hash(theirs), theirs))).as("the refusal").isInstanceOf(ConfigValidationException.class)
            .hasMessageContaining(RefreshStage.FORM_ONE);
        stage.publish(spec, TENANT, SOURCE, refresh, CONNECTOR, true);

        assertThat(rowsOf(live)).isEqualTo(1);
    }

    /**
     * The live table already has a column of the stage's own name, from before the name was reserved: a full refresh
     * would publish its form-1 hashes into it. Refused before the stage is used: none is made, and the column keeps its
     * values.
     */
    @Test
    void a_live_column_named_as_the_stages_form_one_is_refused_before_the_stage_is_used() {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> theirs = row("B", at(0), 2);
        write(keyless(spec.name(), MappingTarget.OnConflict.SKIP), run(), hasher.hash(theirs), theirs);
        execSql(adminDs, "ALTER TABLE " + live + " ADD COLUMN " + RefreshStage.FORM_ONE + " text");
        execSql(adminDs, "UPDATE " + live + " SET " + RefreshStage.FORM_ONE + " = 'their value'");
        Map<String, Object> row = row("A", at(123_456_000), 1);

        assertThat(connectorFailure(() -> write(spec, run(), hasher.hash(row), row))).as("the refusal")
            .isInstanceOf(ConfigValidationException.class)
            .hasMessageContaining(live).hasMessageContaining(RefreshStage.FORM_ONE);
        assertThat(scalar(adminDs, "SELECT count(*) FROM pg_tables WHERE schemaname = '"
            + RefreshStage.of(spec).schema() + "' AND tablename = '" + spec.name() + "'")).isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM " + live + " WHERE " + RefreshStage.FORM_ONE
            + " = 'their value'")).isEqualTo(1);
    }

    /**
     * The same column, given to the live table after the stage was matched to it: the publication refuses it before it
     * reads the stage, and the live table stays as it was.
     */
    @Test
    void a_live_column_named_as_the_stages_form_one_is_refused_at_publication() {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID refresh = run();
        write(spec, refresh, hasher.hash(row), row);
        execSql(adminDs, "ALTER TABLE " + live + " ADD COLUMN " + RefreshStage.FORM_ONE + " text");

        assertThatThrownBy(() -> stage.publish(spec, TENANT, SOURCE, refresh, CONNECTOR, true))
            .isInstanceOf(ConfigValidationException.class)
            .hasMessageContaining(live).hasMessageContaining(RefreshStage.FORM_ONE);
        assertThat(rowsOf(live)).isZero();
    }

    /**
     * The live table is shared: another writer gave it a column this source's stage lacks. The pairing compares the
     * columns both tables have, as the insert copies them, and the publication goes through.
     */
    @Test
    void a_column_another_writer_gave_the_live_table_does_not_stop_the_pairing() {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID before = run();
        UUID refresh = run();
        write(keyless(spec.name(), MappingTarget.OnConflict.SKIP), before, RowHasher.hashFormOne(row), row);
        write(spec, refresh, hasher.hash(row), row);
        execSql(adminDs, "ALTER TABLE " + live + " ADD COLUMN another_writers text");

        stage.publish(spec, TENANT, SOURCE, refresh, CONNECTOR, true);

        assertThat(rowsOf(live)).isEqualTo(1);
        assertThat(stats.takeHashTransition(refresh)).containsExactly(Map.entry(live, new HashTransition(1, 0)));
    }

    /**
     * A resumed publication removes nothing: the row inserted under its corrected hash beside its form-1 row is stored
     * twice, as a keyless write leaves it, and counted so: the run's end warns. Its insert goes out, as the keyless
     * write's does.
     */
    @Test
    void a_resumed_publication_counts_a_row_now_stored_twice() {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID before = run();
        UUID resumed = run();
        write(keyless(spec.name(), MappingTarget.OnConflict.SKIP), before, RowHasher.hashFormOne(row), row);
        subscribe(live);
        write(spec, resumed, hasher.hash(row), row);

        stage.publishResumed(spec, TENANT, SOURCE, resumed, CONNECTOR);

        assertThat(rowsOf(live)).isEqualTo(2);
        assertThat(outboxOf(live, "insert")).isEqualTo(1);
        assertThat(stats.takeHashTransition(resumed)).containsExactly(Map.entry(live, new HashTransition(0, 1)));
    }

    /** The adverse twin: under that form-1 hash sits a row of other content. The new row is new: its insert goes out. */
    @Test
    void a_full_refresh_whose_form_one_row_holds_other_content_announces_the_insert() {
        MappingTarget.Table spec = fullRefresh(newTable());
        String live = table(spec);
        Map<String, Object> row = row("A", at(123_456_000), 1);
        UUID before = run();
        UUID refresh = run();
        write(keyless(spec.name(), MappingTarget.OnConflict.SKIP), before, RowHasher.hashFormOne(row),
            row("A", at(123_456_000), 2));
        subscribe(live);

        write(spec, refresh, hasher.hash(row), row);
        stage.publish(spec, TENANT, SOURCE, refresh, CONNECTOR, true);

        assertThat(outboxOf(live, "insert")).isEqualTo(1);
        assertThat(stats.takeHashTransition(refresh)).isEmpty();
    }

    @Test
    void a_full_refresh_counts_nothing() {
        MappingTarget.Table spec = fullRefresh(newTable());
        UUID first = run();

        write(spec, first, "corrected-form", row("A", at(123_456_000), 1));

        assertThat(stats.takeHashTransition(first)).isEmpty();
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

    private static MappingTarget.Table keyless(String table, MappingTarget.OnConflict onConflict) {
        return new MappingTarget.Table("connector", table, true, onConflict, List.of(), false);
    }

    private static MappingTarget.Table fullRefresh(String table) {
        return new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of(), true);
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

    /** One chunk of rows under their corrected hashes. */
    @SafeVarargs
    private void write(MappingTarget.Table spec, UUID run, Map<String, Object>... rows) {
        List<Map<String, Object>> sys = new ArrayList<>();
        for (Map<String, Object> row : rows) sys.add(sys(spec, run, hasher.hash(row)));
        runInTxAsSystem(utx, () -> dynamic.write(spec, List.of(rows), sys, TENANT));
    }

    private static Map<String, Object> sys(MappingTarget.Table spec, UUID run, String hash) {
        return Map.of("_row_hash", hash, "_tenant", TENANT, "_mapping", MAPPING + "_" + spec.name(), "_run_id", run,
            "_mapping_version", 1, "_source", SOURCE);
    }

    /** The first connector failure of the chain: a refusal reaches the run as itself, in words, not wrapped. */
    private static Throwable connectorFailure(ThrowingCallable write) {
        Throwable failure = catchThrowable(write);
        while (failure != null && !(failure instanceof ConnectorException) && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    private long rowsOf(String table) {
        return scalar(adminDs, "SELECT count(*) FROM " + table + " WHERE tenant_id = " + TENANT);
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
