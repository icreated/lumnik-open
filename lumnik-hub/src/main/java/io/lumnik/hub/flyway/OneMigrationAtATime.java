package io.lumnik.hub.flyway;

import io.lumnik.common.sql.Jdbc;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.jboss.logging.Logger;

/**
 * A migration runs alone, even beside one an earlier start left behind (#2900). A hub stopped during a long migration
 * closes its connections, and PostgreSQL goes on with the statement it runs: it sees the client gone only at its end, and
 * rolls it back then. Flyway's own lock is held on another connection, free at once, so the next start ran the same
 * migration beside it and died on {@code deadlock detected}. This lock is taken in the migration's own transaction:
 * what is left running holds it until it ends.
 */
final class OneMigrationAtATime extends BaseCallback {

    private static final Logger LOG = Logger.getLogger(OneMigrationAtATime.class);
    private static final String LOCK = "flyway-migration";

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_EACH_MIGRATE;
    }

    @Override
    public void handle(Event event, Context context) {
        if (Jdbc.tryAdvisoryXactLock(context.getConnection(), "OneMigrationAtATime.try", LOCK)) return;
        LOG.warnf("Migration %s waits: a migration of an earlier start, stopped before its end, still runs in PostgreSQL. "
            + "It ends by itself, writes nothing, and this start goes on", context.getMigrationInfo().getVersion());
        Jdbc.advisoryXactLock(context.getConnection(), "OneMigrationAtATime.wait", LOCK);
    }
}
