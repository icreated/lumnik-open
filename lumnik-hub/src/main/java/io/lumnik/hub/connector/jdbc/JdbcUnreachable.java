package io.lumnik.hub.connector.jdbc;

import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.exceptions.SourceRefusedException;
import io.lumnik.hub.connector.exceptions.SourceUnreachableException;
import io.lumnik.hub.connector.rest.OutboundFailure;
import io.lumnik.jdbc.spi.JdbcDialect;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Optional;

/**
 * What a jdbc source that gives no connection says, wherever the connection was asked for: the run's target before the
 * first chunk, a chunk after the source went down (#1389), the doors that test and describe a source (#2873).
 *
 * <p>The SQLSTATE is looked for down the chain: Hikari puts the driver's under its own timeout, and
 * a pool that cannot start throws a RuntimeException over it. The sentence names the failure's kind,
 * never a message: the pool's carries the user, the driver's the host.
 */
public final class JdbcUnreachable {

    private JdbcUnreachable() {}

    /**
     * Returns when {@code failure} is not the connection's.
     *
     * @throws SourceRefusedException when the source refused the login, the database's name or the connection's settings
     * @throws SourceUnreachableException when its SQLSTATE is connection-class (08…)
     */
    static void refuse(String table, JdbcDialect dialect, Throwable failure) {
        String at = table + " (SQLSTATE " + Jdbc.sqlStateOf(failure) + "): ";
        Optional<String> refused = refusal(dialect, failure);
        if (refused.isPresent()) throw new SourceRefusedException("could not open " + at + refused.get(), failure);
        if (unreachable(failure)) throw new SourceUnreachableException("could not reach " + at + kind(failure), failure);
    }

    /** {@link #refuse}'s reason alone, behind {@code label}, for a door; without one, the SQLSTATE alone. */
    public static String forDoor(String label, JdbcDialect dialect, Throwable failure) {
        String said = Jdbc.failureTextForReader(label, failure);
        return refusal(dialect, failure).or(() -> unreachable(failure) ? Optional.of(kind(failure)) : Optional.empty())
            .map(why -> said + ": " + why).orElse(said);
    }

    private static boolean unreachable(Throwable failure) {
        String state = Jdbc.sqlStateOf(failure);
        return state != null && state.startsWith("08");
    }

    private static Optional<String> refusal(JdbcDialect dialect, Throwable failure) {
        return Throwables.causeChain(failure).stream().filter(SQLException.class::isInstance).map(SQLException.class::cast)
            .map(dialect::connectRefusal).flatMap(Optional::stream).findFirst().map(refused -> switch (refused) {
                case CREDENTIALS -> "the source refused the user or the password";
                case LOGIN -> "the source refused the login: this user may not connect, or not from the hub's address";
                case DATABASE -> "the source has no database of that name";
                case SETTINGS -> "the source refused the connection before any login: the password is missing, or the url asks for "
                    + "an SSL the source does not offer";
            });
    }

    /** What waited in vain gives no cause of its own, the pool nor PostgreSQL's driver, which files it under 08001. */
    private static String kind(Throwable failure) {
        Throwable last = Throwables.causeChain(failure).getLast();
        if (!(last instanceof SQLException sql)) return OutboundFailure.describe(last);
        return sql instanceof SQLTransientConnectionException || "08001".equals(sql.getSQLState())
            ? "the source gave no connection in time" : "connection failed";
    }
}
