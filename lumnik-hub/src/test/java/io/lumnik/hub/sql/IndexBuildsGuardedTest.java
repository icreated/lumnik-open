package io.lumnik.hub.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/** #2337: a failed release never masks the build's own failure, and the second release runs when the first fails. */
class IndexBuildsGuardedTest {

    private final Connection c = mock(Connection.class);
    private final PreparedStatement tryBuilding = mock(PreparedStatement.class);
    private final PreparedStatement tryName = mock(PreparedStatement.class);
    private final PreparedStatement unlockName = mock(PreparedStatement.class);
    private final PreparedStatement unlockBuilding = mock(PreparedStatement.class);

    private void statements() throws SQLException {
        ResultSet granted = mock(ResultSet.class);
        when(granted.getBoolean(1)).thenReturn(true);
        when(tryBuilding.executeQuery()).thenReturn(granted);
        when(tryName.executeQuery()).thenReturn(granted);
        when(unlockBuilding.executeQuery()).thenReturn(granted);
        when(c.prepareStatement(contains("pg_try_advisory_lock_shared"))).thenReturn(tryBuilding);
        when(c.prepareStatement(contains("pg_try_advisory_lock("))).thenReturn(tryName);
        when(c.prepareStatement(contains("pg_advisory_unlock("))).thenReturn(unlockName);
        when(c.prepareStatement(contains("pg_advisory_unlock_shared"))).thenReturn(unlockBuilding);
    }

    @Test
    void aFailedReleaseRidesOnTheBodysFailureAndTheOtherReleaseStillRuns() throws Exception {
        statements();
        SQLException release = new SQLException("connection lost");
        when(unlockName.execute()).thenThrow(release);
        IllegalStateException body = new IllegalStateException("the build failed");

        Throwable thrown = catchThrowable(() -> IndexBuilds.guarded(c, "connector", "t_x", "k", () -> { throw body; }));

        assertThat(thrown).isSameAs(body);
        assertThat(thrown.getSuppressed()).containsExactly(release);
        verify(unlockBuilding).executeQuery();
    }

    @Test
    void aFailedReleaseAfterASuccessfulBodyIsThrown() throws Exception {
        statements();
        SQLException release = new SQLException("connection lost");
        when(unlockName.execute()).thenThrow(release);

        Throwable thrown = catchThrowable(() -> IndexBuilds.guarded(c, "connector", "t_x", "k", () -> { }));

        assertThat(thrown).isSameAs(release);
        verify(unlockBuilding).executeQuery();
    }
}
