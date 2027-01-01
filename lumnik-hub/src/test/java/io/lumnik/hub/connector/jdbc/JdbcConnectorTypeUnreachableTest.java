package io.lumnik.hub.connector.jdbc;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool.PoolInitializationException;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.exceptions.SourceRefusedException;
import io.lumnik.hub.connector.exceptions.SourceUnreachableException;
import io.lumnik.hub.connector.jdbc.dialect.JdbcDialectRegistry;
import io.lumnik.hub.testsupport.TestOutbound;
import io.lumnik.jdbc.postgresql.PostgresDialect;
import io.lumnik.jdbc.spi.JdbcDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.ZoneOffset;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A source whose host is gone fails the run with ONE sentence, whichever way the pool said it
 * (#1389): the table, the SQLSTATE and the failure's kind — never the pool's name (it carries the
 * user), its counters, or the driver's text (it can carry the host).
 */
class JdbcConnectorTypeUnreachableTest {

    private static final String SENTENCE =
        "could not reach public.workorder (SQLSTATE 08001): host not resolved";

    private static SQLException hostGone() {
        return new SQLException("The connection attempt failed.", "08001",
            new UnknownHostException("zombie-cmms-gone"));
    }

    private static JdbcConnectorType typeWhosePool(RuntimeException onAcquire, SQLException onConnect) {
        JdbcConnectorType type = new JdbcConnectorType();
        type.dialectRegistry = JdbcDialectRegistry.of(List.of(new PostgresDialect()));
        type.poolRegistry = new HikariPoolRegistry(TestOutbound.ADDRESSES) {
            @Override
            public HikariDataSource acquire(String url, String user, String password, long tenantId, JdbcDialect dialect) {
                if (onAcquire != null) throw onAcquire;
                return new HikariDataSource() {
                    @Override
                    public Connection getConnection() throws SQLException { throw onConnect; }
                };
            }
        };
        return type;
    }

    private static ConnectorContext ctx() {
        return new ConnectorContext(null, null, null, 1L, "c", JdbcConnectorType.TYPE_ID,
            Map.of("url", "jdbc:postgresql://zombie-cmms-gone:5432/maximo", "user", "cmms_reader",
                "password", "x", "schema", "public", "name", "workorder", "mode", "full",
                "pk_columns", List.of("wonum")),
            null, null, null, Clock.systemUTC(), null, null);
    }

    @Test
    void a_pool_that_was_open_says_the_host_is_gone_not_its_own_counters() {
        JdbcConnectorType type = typeWhosePool(null, new SQLTransientConnectionException(
            "jdbc-src-4c97e61c-cmms_reader - Connection is not available, request timed out after 5000ms "
                + "(total=0, active=0, idle=0, waiting=0)", "08001", hostGone()));

        assertThatThrownBy(() -> type.runStart(ctx(), null))
            .isInstanceOf(SourceUnreachableException.class)
            .hasMessage(SENTENCE);
    }

    @Test
    void a_pool_that_cannot_start_is_the_same_sentence_and_ends_the_run_there() {
        JdbcConnectorType type = typeWhosePool(new PoolInitializationException(hostGone()), null);

        assertThatThrownBy(() -> type.runStart(ctx(), null))
            .isInstanceOf(SourceUnreachableException.class)
            .hasMessage(SENTENCE);
    }

    @Test
    void a_failure_that_is_not_about_the_connection_keeps_the_forgiving_path() {
        JdbcConnectorType type = typeWhosePool(null, new SQLException("permission denied for table workorder", "42501"));

        assertThatThrownBy(() -> type.runStart(ctx(), null))
            .isNotInstanceOf(SourceUnreachableException.class)
            .hasMessage("measuring the run's target on public.workorder failed (SQLSTATE 42501)");
    }

    /** The source can also go between two chunks: the reader says the same sentence. */
    private static JdbcChunkReader readerWhosePool(RuntimeException onAcquire, SQLException onConnect) {
        JdbcConnectorType type = typeWhosePool(onAcquire, onConnect);
        return new JdbcChunkReader("jdbc:postgresql://zombie-cmms-gone:5432/maximo", "cmms_reader", "x", "postgres",
            "public", "workorder", null, List.of("wonum"), JdbcChunkReader.Mode.FULL,
            new PostgresDialect(), type.poolRegistry, ZoneOffset.UTC, JdbcChunkReader.DEFAULT_LOOKBACK);
    }

    @Test
    void a_chunk_after_the_source_went_down_says_the_same_sentence() {
        JdbcChunkReader reader = readerWhosePool(null, new SQLTransientConnectionException(
            "jdbc-src-4c97e61c-cmms_reader - Connection is not available, request timed out after 5000ms "
                + "(total=0, active=0, idle=0, waiting=0)", "08001", hostGone()));

        assertThatThrownBy(() -> reader.read(500, null, ctx()))
            .isInstanceOf(SourceUnreachableException.class)
            .hasMessage(SENTENCE);
    }

    @Test
    void a_chunk_whose_pool_cannot_start_says_the_same_sentence() {
        JdbcChunkReader reader = readerWhosePool(new PoolInitializationException(hostGone()), null);

        assertThatThrownBy(() -> reader.read(500, null, ctx()))
            .isInstanceOf(SourceUnreachableException.class)
            .hasMessage(SENTENCE);
    }

    /** #2873: the source answered and refused. Each says what to correct, at the run's target and in a chunk, once. */
    @ParameterizedTest
    @CsvSource({
        "28P01, the source refused the user or the password",
        "28000, 'the source refused the login: this user may not connect, or not from the hub''s address'",
        "3D000, the source has no database of that name",
        "08004, 'the source refused the connection before any login: the password is missing, or the url asks for an SSL the source does not offer'"})
    void a_source_that_refuses_the_connection_says_why(String state, String why) {
        SQLException refused = new SQLException("password authentication failed for user \"cmms_reader\"", state);
        String said = "could not open public.workorder (SQLSTATE " + state + "): " + why;

        assertThatThrownBy(() -> typeWhosePool(new PoolInitializationException(refused), null).runStart(ctx(), null))
            .isInstanceOf(SourceRefusedException.class).hasMessage(said);
        assertThatThrownBy(() -> typeWhosePool(null, refused).runStart(ctx(), null))
            .isInstanceOf(SourceRefusedException.class).hasMessage(said);
        assertThatThrownBy(() -> readerWhosePool(null, refused).read(500, null, ctx()))
            .isInstanceOf(SourceRefusedException.class).hasMessage(said);
    }

    /** The driver has no cause to give: it gave up waiting under 08001, and any other state answered something. */
    @ParameterizedTest
    @CsvSource({"08001, the source gave no connection in time", "08P01, connection failed"})
    void a_connection_that_failed_with_no_cause_is_still_said(String state, String why) {
        JdbcConnectorType type = typeWhosePool(null, new SQLException("Connection attempt timed out.", state));

        assertThatThrownBy(() -> type.runStart(ctx(), null)).isInstanceOf(SourceUnreachableException.class)
            .hasMessage("could not reach public.workorder (SQLSTATE " + state + "): " + why);
    }

    @Test
    void a_pool_start_failure_that_is_not_about_the_connection_is_left_as_it_was() {
        PoolInitializationException full = new PoolInitializationException(
            new SQLException("sorry, too many clients already", "53300"));
        JdbcConnectorType type = typeWhosePool(full, null);

        assertThatThrownBy(() -> type.runStart(ctx(), null)).isSameAs(full);
    }
}
