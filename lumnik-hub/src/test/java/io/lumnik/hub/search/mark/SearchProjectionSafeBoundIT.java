package io.lumnik.hub.search.mark;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.applyResolutionEntity;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.createMatchSourceTable;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.dbClock;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.entityManifest;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.yaml;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
class SearchProjectionSafeBoundIT {

    @Inject SearchProjectionRunHook runHook;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void theBoundIsClampedToTheDatabaseClockNeverInstantMax() throws Exception {
        Instant before = dbClock(adminDs);
        Instant bound = runHook.safeBoundAdmin();
        Instant after = dbClock(adminDs);
        // Other test threads may hold a transaction, so only the clamp is asserted: never past the
        // clock, never Instant.MAX (the trap the pre-#730 cap had when nothing was open).
        // The margin applies on this branch too: a transaction starting between the pg_stat_activity
        // snapshot and clock_timestamp() must still be behind the bound.
        assertThat(bound).isBeforeOrEqualTo(after.minusSeconds(1)).isNotEqualTo(Instant.MAX);
        assertThat(bound).isAfter(before.minusSeconds(3600));
    }

    @Test
    void anOpenTransactionHoldsTheBoundAtItsStartMinusTheMargin() throws Exception {
        try (Connection open = adminDs.getConnection()) {
            open.setAutoCommit(false);
            Instant xactStart;
            try (Statement st = open.createStatement();
                 ResultSet rs = st.executeQuery("SELECT now()")) {   // begins the tx; now() = xact start
                rs.next();
                xactStart = rs.getTimestamp(1).toInstant();
            }
            Thread.sleep(50); // the clock moves on; the bound must not
            Instant bound = runHook.safeBoundAdmin();
            assertThat(bound).isBeforeOrEqualTo(xactStart.minusSeconds(1));
            open.rollback();
        }
    }

    /** One row of {@code pg_stat_activity}; {@code wrote} is whether its transaction has an id, given at its first write. */
    private record Session(int pid, String state, Instant xactStart, boolean wrote) {}

    /** The sessions the bound looks at, the oldest transaction first. */
    private static final String OPEN_SESSIONS = "SELECT pid, state, xact_start, backend_xid IS NOT NULL FROM pg_stat_activity "
        + "WHERE xact_start IS NOT NULL AND pid <> pg_backend_pid() AND datname = current_database()";

    private static Session session(ResultSet rs) throws SQLException {
        return new Session(rs.getInt(1), rs.getString(2), Jdbc.instant(rs, 3), rs.getBoolean(4));
    }

    private static int pid(Connection c) {
        return Jdbc.queryOne(c, "SearchProjectionSafeBoundIT.pid", "SELECT pg_backend_pid()", ps -> {}, rs -> rs.getInt(1))
            .orElseThrow();
    }

    /**
     * A session at rest has no {@code xact_start}, but for the moment it catches up on what other sessions' DDL
     * invalidated: PostgreSQL runs that in a transaction it dates from the session's last statement, however old. The
     * reader keeps one reading of {@code pg_stat_activity} for its whole transaction, so the session named here and the
     * bound come from the same one.
     */
    @Test
    void aSessionAtRestThatCatchesUpOnInvalidationsDoesNotHoldTheBound() throws Exception {
        AtomicBoolean seen = new AtomicBoolean();
        try (Connection atRest = adminDs.getConnection(); Connection reader = adminDs.getConnection()) {
            int restingPid = pid(atRest);                          // its last statement: nothing is open from here on
            CompletableFuture<Void> ddl = CompletableFuture.runAsync(() -> createAndDropUntil(seen), TestThreads.OWN);
            Session oldest;
            Instant bound;
            try {
                reader.setAutoCommit(false);
                try (Statement st = reader.createStatement()) {
                    st.execute(readUntilTheOldestIs(restingPid));
                }
                oldest = Jdbc.queryOne(reader, "SearchProjectionSafeBoundIT.oldest", OPEN_SESSIONS + " ORDER BY xact_start LIMIT 1",
                    ps -> {}, SearchProjectionSafeBoundIT::session).orElseThrow();
                bound = boundReadOn(reader);
            } finally {
                seen.set(true);
                ddl.join();
            }

            assertThat(oldest.pid()).as("the session with the oldest xact_start").isEqualTo(restingPid);
            assertThat(oldest.state()).isEqualTo("idle");
            assertThat(oldest.wrote()).as("it has nothing left to commit").isFalse();
            assertThat(bound).as("the bound of that same reading").isAfter(oldest.xactStart());
        }
    }

    /** The control: its row is stamped with its start, and would be missed for good by a bound past it. */
    @Test
    void aSessionIdleInItsTransactionHoldsTheBoundOnceItHasWritten() throws Exception {
        long tenant = 730_402;
        String table = "t_asof_open_" + System.nanoTime();
        createMatchSourceTable(adminDs, tenant, table);
        try (Connection writer = adminDs.getConnection()) {
            int writerPid = pid(writer);
            writer.setAutoCommit(false);
            Instant stamped = Jdbc.queryOne(writer, "SearchProjectionSafeBoundIT.write", "INSERT INTO connector." + table
                + " (tenant_id, src_code, src_name) VALUES (?, 'C1', 'Alpha') RETURNING _ingested_at",
                ps -> ps.setLong(1, tenant), rs -> Jdbc.instant(rs, 1)).orElseThrow();
            Thread.sleep(1_200);   // past the margin: only the open transaction can hold the bound now

            Session open = Jdbc.queryOne(adminDs, "SearchProjectionSafeBoundIT.open", OPEN_SESSIONS + " AND pid = ?",
                ps -> ps.setInt(1, writerPid), SearchProjectionSafeBoundIT::session).orElseThrow();
            assertThat(open.state()).isEqualTo("idle in transaction");
            assertThat(open.wrote()).isTrue();
            assertThat(runHook.safeBoundAdmin()).isBeforeOrEqualTo(open.xactStart().minusSeconds(1)).isBefore(stamped);
            writer.rollback();
        }
    }

    /** Reads {@code pg_stat_activity} anew until {@code pid} has its oldest transaction, over 2 s old; keeps that reading. */
    private static String readUntilTheOldestIs(int pid) {
        return """
            DO $$
            DECLARE stop timestamptz := clock_timestamp() + interval '60 seconds'; oldest record;
            BEGIN
              LOOP
                PERFORM pg_stat_clear_snapshot();
                SELECT pid, xact_start INTO oldest FROM pg_stat_activity WHERE xact_start IS NOT NULL
                  AND pid <> pg_backend_pid() AND datname = current_database() ORDER BY xact_start LIMIT 1;
                EXIT WHEN oldest.pid = %d AND oldest.xact_start < clock_timestamp() - interval '2 seconds';
                IF clock_timestamp() > stop THEN RAISE EXCEPTION 'session %d never had the oldest transaction'; END IF;
              END LOOP;
            END $$""".formatted(pid, pid);
    }

    /** The hub's own statement, on {@code reader}: the reading of {@code pg_stat_activity} it holds. */
    private static Instant boundReadOn(Connection reader) throws SQLException {
        SearchProjectionRunHook onReader = new SearchProjectionRunHook();
        onReader.ds = mock(AgroalDataSource.class);
        when(onReader.ds.getConnection()).thenReturn(reader);
        return onReader.safeBoundAdmin();
    }

    /** DDL, each statement committed: every session of the server has its caches to bring up to date. */
    private void createAndDropUntil(AtomicBoolean seen) {
        String table = "connector.asof_ddl_" + System.nanoTime();
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            while (!seen.get()) {
                st.execute("CREATE TABLE " + table + " (a int, b text)");
                st.execute("DROP TABLE " + table);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void matchSourceTablesNamesTheScannedSourcesOfAMatchEntityOnly() throws Exception {
        long tenant = 730_401;
        String match = "AsOfMatch" + System.nanoTime();
        String table = "t_asof_match_" + System.nanoTime();
        createMatchSourceTable(adminDs, tenant, table);
        yaml(tenant).body(entityManifest(match, table, List.of("sales"), "code", "name"))
            .post("/api/entities/apply").then().statusCode(200);

        String resolved = "AsOfResolved" + System.nanoTime();
        applyResolutionEntity(adminDs, tenant, resolved, "t_asof_res_" + System.nanoTime());

        assertThat(runHook.matchSourceTables(match)).containsExactly("connector." + table);
        assertThat(runHook.matchSourceTables(resolved)).isEmpty();
        assertThat(runHook.matchSourceTables("NoSuchEntity")).isEmpty();
    }
}
