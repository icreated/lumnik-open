package io.lumnik.hub.event;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2277: a database restored elsewhere keeps its stored transaction ids while the new database counts on from another
 * point. At start the hub sees it runs on another database (V118) and shifts every stored id below zero, the order of
 * everything kept: each consumer stays where it was, what it had not read it still reads, and a new event comes after.
 */
@QuarkusTest
class ClusterMoveRepairIT {

    private static final long TENANT = 22_771;
    private static final String CONSUMER = "it2277";

    @Inject ClusterMoveRepair repair;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @AfterEach
    void clean() throws SQLException {
        exec("DO $$ BEGIN EXECUTE format('ALTER DATABASE %I RESET lumnik.sent_up_to', current_database()); END $$");
        exec("DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);
        exec("DELETE FROM core.event_consumer WHERE consumer_name = '" + CONSUMER + "'");
        exec("DELETE FROM core.workflow_entry_watch WHERE tenant_id = " + TENANT);
        // the record names this database again, and the numbers go on past every one given: the classes after this one live
        // with fourteen digits, as a restored hub does (#2845)
        restoredElsewhere();
        repair.repair();
        // a test may have moved them ahead of the clock: back on it, or past what the table holds
        for (ClusterMoveRepair.Column sent : ClusterMoveRepair.SENT)
            exec("SELECT setval(pg_get_serial_sequence('" + sent.table() + "', '" + sent.name() + "'), greatest("
                + ClusterMoveRepair.RESTORED_AT + ", (SELECT max(" + sent.name() + ") FROM " + sent.table() + ")))");
    }

    private long scalar(String sql) throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void exec(String sql) throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private long event(long xact) throws SQLException {
        return scalar("INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, occurred_at, created_at, "
            + "xact_id) VALUES (" + TENANT + ", 'it.2277', 'it', '{}'::jsonb, now(), now(), " + xact + ") RETURNING id");
    }

    /**
     * #2278 review: the record names another CLUSTER, the database's OID unchanged — a new cluster that creates its
     * databases in the same order gives the same OID, so the OID alone would miss the move.
     */
    private void restoredElsewhere() throws SQLException {
        exec("UPDATE core.database_identity SET cluster_id = 1");
    }

    /** This test's events a consumer has not read yet, in the outbox's order. */
    private List<Long> unread() throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT o.id FROM core.event_outbox o, core.event_consumer k "
                 + "WHERE o.tenant_id = " + TENANT + " AND k.consumer_name = '" + CONSUMER + "' "
                 + "AND (o.xact_id, o.id) > (k.last_xact_id, k.last_event_id) ORDER BY o.xact_id, o.id")) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }

    @Test
    void a_restored_database_keeps_every_consumer_where_it_was() throws SQLException {
        repair.repair();
        // the old database's order: a lower id may commit later (#1570), so ids and transactions disagree
        long first = event(4_000_100);
        long late = event(4_000_300);
        long middle = event(4_000_200);
        // a consumer that read up to `middle`: it has `late` still to read
        exec("INSERT INTO core.event_consumer (consumer_name, last_event_id, last_xact_id) VALUES ('" + CONSUMER + "', "
            + middle + ", 4000200)");
        assertThat(unread()).containsExactly(late);
        restoredElsewhere();

        ClusterMoveRepair.Repair done = repair.repair();

        assertThat(done.shifted()).isPositive();
        assertThat(unread()).as("what it had not read it still reads, nothing twice").containsExactly(late);
        long fresh = event(scalar("SELECT pg_current_xact_id()::text::bigint"));
        assertThat(unread()).as("an event written after the restore comes after").containsExactly(late, fresh);
        assertThat(scalar("SELECT max(xact_id) FROM core.event_outbox WHERE id IN (" + first + ", " + late + ", "
            + middle + ")")).isNegative();
    }

    /**
     * #2845: the numbers given after the backup left the hub: X-Lumnik-Event-Id on a webhook, ${generation} in a file's
     * name. The restored sequences would give them again to other events and other results.
     */
    @Test
    void a_restored_database_never_gives_again_a_number_it_may_have_sent() throws SQLException {
        repair.repair();
        long before = event(4_000_100);
        long generation = scalar("SELECT nextval(pg_get_serial_sequence('core.metric_generation', 'id'))");
        restoredElsewhere();

        ClusterMoveRepair.Repair done = repair.repair();

        // the other beans of the hub take numbers too: past, never the very next one
        assertThat(done.sentAfter()).satisfiesExactly(e -> assertThat(e).isGreaterThan(before),
            g -> assertThat(g).isGreaterThan(generation));
        assertThat(event(4_000_200)).isGreaterThan(done.sentAfter().getFirst());
        assertThat(scalar("SELECT nextval(pg_get_serial_sequence('core.metric_generation', 'id'))"))
            .isGreaterThan(done.sentAfter().getLast());
        assertThat(repair.repair()).as("once per restore").isEqualTo(ClusterMoveRepair.Repair.NONE);
    }

    /**
     * The same dump restored twice: nothing in it tells the second restore from the first, and what the first one gave
     * was sent too.
     */
    @Test
    void the_same_dump_restored_twice_never_gives_a_number_twice() throws SQLException {
        repair.repair();
        long event = event(4_000_100);
        long generation = scalar("SELECT nextval(pg_get_serial_sequence('core.metric_generation', 'id'))");
        List<Long> events = new ArrayList<>();
        List<Long> generations = new ArrayList<>();
        for (int restore = 0; restore < 3; restore++) {
            exec("DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT + " AND id > " + event);
            exec("SELECT setval(pg_get_serial_sequence('core.event_outbox', 'id'), " + event + ")");
            exec("SELECT setval(pg_get_serial_sequence('core.metric_generation', 'id'), " + generation + ")");
            restoredElsewhere();
            repair.repair();
            for (int i = 0; i < 3; i++) {
                events.add(event(4_000_200));
                generations.add(scalar("SELECT nextval(pg_get_serial_sequence('core.metric_generation', 'id'))"));
            }
        }

        assertThat(events).doesNotHaveDuplicates().isSorted().allMatch(id -> id > event);
        assertThat(generations).doesNotHaveDuplicates().isSorted().allMatch(id -> id > generation);
        assertThat(events.getLast()).as("a spreadsheet reads fifteen digits, JavaScript 2^53").isLessThan(1_000_000_000_000_000L);
    }

    /**
     * A first restore on a clock that ran ahead gave numbers no later clock reaches, and the dump says nothing of them: the
     * numbers start where the repair says, and moved past what the receivers hold before the hub starts, as restore.sh
     * does, they stay there.
     */
    @Test
    void a_clock_set_back_is_told_by_the_first_number_and_mended_by_hand() throws SQLException {
        repair.repair();
        event(4_000_100);
        restoredElsewhere();
        ClusterMoveRepair.Repair done = repair.repair();
        long first = event(4_000_200);
        assertThat(done.sentAfter()).hasSize(2);
        assertThat(done.sentAfter().getFirst()).isLessThan(first);

        long sentByTheOneAhead = first + 30_000_000_000_000L;
        restoredElsewhere();
        bound(sentByTheOneAhead + ",0");
        repair.repair();

        assertThat(event(4_000_300)).isGreaterThan(sentByTheOneAhead);
    }

    /** The numbers may be all there was to move: the page asks to read them in the log, so it says them. */
    @Test
    void the_log_says_the_numbers_even_when_nothing_was_shifted() {
        assertThat(ClusterMoveRepair.said(new ClusterMoveRepair.Repair(0, 0, 0, List.of(5000L, 900L)))).get().asString()
            .contains("events go on after 5000 and those of metric results after 900");
        assertThat(ClusterMoveRepair.said(ClusterMoveRepair.Repair.NONE)).isEmpty();
    }

    /**
     * The bound restore.sh writes is applied whether the hub sees a move or not: a dump from before the record (V118) shows
     * none, and one from before metric results (V104) has that sequence made by the migrations just before.
     */
    @Test
    void the_bound_restore_sh_writes_is_applied_at_each_start_and_never_moves_back() throws SQLException {
        repair.repair();
        long event = event(4_000_100);
        exec("SELECT setval('core.metric_generation_id_seq', 1, false)");   // just made
        bound((event + 5000) + "," + 900);

        ClusterMoveRepair.Repair done = repair.repair();

        assertThat(done.sentAfter()).satisfiesExactly(e -> assertThat(e).isGreaterThanOrEqualTo(event + 5000),
            g -> assertThat(g).isGreaterThanOrEqualTo(900));
        assertThat(ClusterMoveRepair.said(done)).isPresent();
        assertThat(event(4_000_200)).isGreaterThan(event + 5000);
        long generation = scalar("SELECT nextval('core.metric_generation_id_seq')");
        assertThat(generation).isGreaterThan(900);
        assertThat(repair.repair()).as("the next start").isEqualTo(ClusterMoveRepair.Repair.NONE);
        assertThat(scalar("SELECT nextval('core.metric_generation_id_seq')")).as("past the bound already")
            .isGreaterThan(generation);
    }

    @Test
    void a_bound_that_cannot_be_read_stops_the_start() throws SQLException {
        bound("5000");

        assertThatThrownBy(() -> repair.repair()).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("lumnik.sent_up_to").hasMessageContaining("<event>,<generation>");
    }

    /** What restore.sh writes on the database it restored. */
    private void bound(String value) throws SQLException {
        exec("DO $$ BEGIN EXECUTE format('ALTER DATABASE %I SET lumnik.sent_up_to = %L', current_database(), '" + value
            + "'); END $$");
    }

    /** restore.sh reads these two sequences of the database it replaces (#2845). */
    @Test
    void the_sequences_restore_sh_reads_are_the_ones_the_hub_gives_from() throws SQLException {
        for (ClusterMoveRepair.Column sent : ClusterMoveRepair.SENT) {
            assertThat(scalar("SELECT count(*) FROM pg_sequences WHERE schemaname || '.' || sequencename = "
                + "pg_get_serial_sequence('" + sent.table() + "', '" + sent.name() + "') AND sequencename IN "
                + "('event_outbox_id_seq', 'metric_generation_id_seq')")).as(sent.table()).isEqualTo(1);
        }
        assertThat(ClusterMoveRepair.SENT).hasSize(2);
    }

    @Test
    void a_new_cluster_that_gave_the_same_database_oid_is_still_a_move() throws SQLException {
        repair.repair();
        long id = event(4_000_100);
        long oid = scalar("SELECT database_oid FROM core.database_identity");
        restoredElsewhere();

        assertThat(repair.repair().shifted()).isPositive();

        assertThat(scalar("SELECT database_oid FROM core.database_identity")).isEqualTo(oid);
        assertThat(scalar("SELECT xact_id FROM core.event_outbox WHERE id = " + id)).isNegative();
        assertThat(scalar("SELECT cluster_id FROM core.database_identity"))
            .isEqualTo(scalar("SELECT system_identifier FROM pg_control_system()"));
    }

    @Test
    void a_database_recreated_in_the_same_cluster_is_shifted_too() throws SQLException {
        // restore.sh drops and recreates the database: another OID, the same cluster; shifting breaks nothing there
        repair.repair();
        long id = event(4_000_100);
        exec("UPDATE core.database_identity SET database_oid = 1");

        assertThat(repair.repair().shifted()).isPositive();
        assertThat(scalar("SELECT xact_id FROM core.event_outbox WHERE id = " + id)).isNegative();
    }

    @Test
    void a_database_that_never_moved_is_left_as_it_is() throws SQLException {
        repair.repair();
        exec("INSERT INTO core.event_consumer (consumer_name, last_event_id, last_xact_id) VALUES ('" + CONSUMER
            + "', 3, 7)");

        assertThat(repair.repair()).isEqualTo(ClusterMoveRepair.Repair.NONE);

        assertThat(scalar("SELECT last_xact_id FROM core.event_consumer WHERE consumer_name = '" + CONSUMER + "'"))
            .isEqualTo(7);
    }

    @Test
    void a_second_move_never_raises_an_id() throws SQLException {
        repair.repair();
        long id = event(4_000_100);
        restoredElsewhere();
        repair.repair();
        long once = scalar("SELECT xact_id FROM core.event_outbox WHERE id = " + id);
        restoredElsewhere();
        repair.repair();

        assertThat(scalar("SELECT xact_id FROM core.event_outbox WHERE id = " + id)).isLessThanOrEqualTo(once)
            .isNegative();
    }

    @Test
    void a_workflow_entry_baseline_is_taken_again() throws SQLException {
        repair.repair();
        // a snapshot cannot be shifted: whatever it says, the watch reads its baseline again
        exec("INSERT INTO core.workflow_entry_watch (tenant_id, workflow_name, entry_name, state, fingerprint, "
            + "baseline_snapshot) VALUES (" + TENANT + ", 'it2277', 'ready', 'OBSERVING', '{}'::jsonb, '40000:60000:')");
        restoredElsewhere();

        assertThat(repair.repair().watches()).isPositive();

        assertThat(scalar("SELECT count(*) FROM core.workflow_entry_watch WHERE tenant_id = " + TENANT
            + " AND state = 'UNKNOWN' AND baseline_snapshot IS NULL AND awaited_runs IS NULL")).isEqualTo(1);
    }

    /** A new column keeping a transaction id or a snapshot is on the repair's list, or a moved database skips it. */
    @Test
    void every_column_that_keeps_a_transaction_id_is_on_the_list() throws SQLException {
        List<String> listed = new ArrayList<>();
        ClusterMoveRepair.COLUMNS.forEach(c -> listed.add(c.table() + "." + c.name()));
        listed.add(ClusterMoveRepair.SNAPSHOT.table() + "." + ClusterMoveRepair.SNAPSHOT.name());
        List<String> found = new ArrayList<>();
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT table_schema || '.' || table_name || '.' || column_name "
                 + "FROM information_schema.columns WHERE table_schema IN ('core', 'connector', 'platform') "
                 + "AND (column_name LIKE '%xact%' OR udt_name IN ('pg_snapshot', 'xid8', 'xid', 'txid_snapshot')) "
                 + "AND table_name IN (SELECT tablename FROM pg_tables WHERE schemaname = table_schema)")) {
            while (rs.next()) found.add(rs.getString(1));
        }
        assertThat(found).containsExactlyInAnyOrderElementsOf(listed);
    }
}
