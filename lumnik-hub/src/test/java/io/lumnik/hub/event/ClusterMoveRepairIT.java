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
        exec("DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);
        exec("DELETE FROM core.event_consumer WHERE consumer_name = '" + CONSUMER + "'");
        exec("DELETE FROM core.workflow_entry_watch WHERE tenant_id = " + TENANT);
        repair.repair();   // the record names this database again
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
