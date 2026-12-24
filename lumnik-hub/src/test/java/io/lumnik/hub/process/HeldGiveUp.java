package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.LockWaits;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Holds the commit of a fan-out's give-up (#2636): a deferred trigger, run as the transaction that fails a row commits,
 * waits for an advisory lock this holds. Everything the give-up wrote is then in, unseen by others, until {@link #release}.
 */
final class HeldGiveUp implements AutoCloseable {

    private static final String KEY = "it-fanout-give-up-held";

    private final AgroalDataSource adminDs;
    private final Connection holder;

    private HeldGiveUp(AgroalDataSource adminDs) throws SQLException {
        this.adminDs = adminDs;
        execSql(adminDs, "CREATE OR REPLACE FUNCTION core.it_give_up_held() RETURNS trigger LANGUAGE plpgsql AS $f$ BEGIN "
            + "PERFORM pg_advisory_xact_lock(hashtextextended('" + KEY + "', 0)); RETURN NULL; END $f$");
        execSql(adminDs, "CREATE CONSTRAINT TRIGGER it_give_up_held AFTER UPDATE ON core.process_fanout DEFERRABLE INITIALLY "
            + "DEFERRED FOR EACH ROW WHEN (OLD.status <> 'failed' AND NEW.status = 'failed') EXECUTE FUNCTION core.it_give_up_held()");
        holder = adminDs.getConnection();
        holder.setAutoCommit(false);
        Jdbc.advisoryXactLock(holder, "HeldGiveUp.hold", KEY);
    }

    static HeldGiveUp on(AgroalDataSource adminDs) throws SQLException {
        return new HeldGiveUp(adminDs);
    }

    /** Until a give-up waits to commit. */
    void awaitHeld() throws InterruptedException {
        LockWaits.awaitAdvisoryWaiters(adminDs, KEY, 1);
    }

    /** Until another session waits on what the held give-up holds: its letter, its row. */
    void awaitWaiterOnIt() throws InterruptedException {
        LockWaits.awaitWaiterOnAdvisoryWaiter(adminDs, KEY);
    }

    /** Lets the give-up commit. */
    void release() throws SQLException {
        holder.rollback();
    }

    @Override
    public void close() throws SQLException {
        try {
            holder.rollback();
            holder.setAutoCommit(true);
            holder.close();
        } finally {
            execSql(adminDs, "DROP TRIGGER IF EXISTS it_give_up_held ON core.process_fanout");
            execSql(adminDs, "DROP FUNCTION IF EXISTS core.it_give_up_held()");
        }
    }
}
