package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricViewCompiler.MetricOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** #2150: what a metric that no longer compiles over its entity keeps as its reason, and what it was before. */
class MetricViewCompilerTest {

    @Test
    void aRefusalKeepsItsOwnMessage() {
        assertThat(MetricViewCompiler.reasonOf(new IllegalArgumentException("spec.scope 'desk' is not a scope of E")))
            .isEqualTo("spec.scope 'desk' is not a scope of E");
    }

    /** V103 wants a reason on every invalid row: a refusal without a message still says what failed. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void aRefusalWithoutAMessageIsNeverBlank(String message) {
        assertThat(MetricViewCompiler.reasonOf(new IllegalArgumentException(message)))
            .isEqualTo("compiling the metric over its entity failed");
    }

    /** A database failure is its SQLSTATE only: 22P02's text quotes the literal it could not read. */
    @Test
    void aDatabaseFailureIsItsSqlStateOnly() {
        SQLException e = new SQLException("invalid input syntax for type date: \"secret\"", "22P02");
        assertThat(MetricViewCompiler.reasonOf(e))
            .isEqualTo("compiling the metric over its entity failed (SQLSTATE 22P02)");
        assertThat(MetricViewCompiler.reasonOf(new IllegalArgumentException("wrapped: secret", e)))
            .isEqualTo("compiling the metric over its entity failed (SQLSTATE 22P02)");
    }

    @Test
    void anyOtherFailureIsTheLabelAloneNeverItsClass() {
        assertThat(MetricViewCompiler.reasonOf(new IllegalStateException("x")))
            .isEqualTo("compiling the metric over its entity failed");
    }

    /**
     * The outcome says whether the metric was valid before (an entity apply names a transition, never a stale state),
     * and whose it is (shared: none).
     */
    @Test
    void anInvalidatedMetricSaysWhetherItWasValid() throws SQLException {
        MetricViewCompiler compiler = new MetricViewCompiler();
        compiler.store = mock(MetricStore.class);
        compiler.refreshes = new MetricRefreshStore(); // an invalidation also forgets what was stored (#2156)
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        List<MetricOutcome> outcomes = compiler.invalidateOver(c, List.of(
            new StoredMetric("was_valid", "order", "sales", 1L, "valid", null, 3, "kind: Metric", false),
            new StoredMetric("was_not", "order", "sales", null, "invalid", "entity gone", 2, "kind: Metric", false)),
            " entity deleted ");
        assertThat(outcomes).containsExactly(
            new MetricOutcome.Invalidated("was_valid", "sales", 1L, "entity deleted", true),
            new MetricOutcome.Invalidated("was_not", "sales", null, "entity deleted", false));
        // each metric's generations and obligations, every tenant's, on the event's own connection; what the Entities joining
        // it kept of its last result (#2839); and the Processes watching it marked for a recheck, since nothing is published (#2212)
        verify(c, times(2)).prepareStatement("DELETE FROM core.metric_generation WHERE metric = ?");
        verify(c, times(2)).prepareStatement("DELETE FROM core.metric_refresh WHERE metric = ?");
        verify(c, times(2)).prepareStatement("DELETE FROM core.metric_join_memory WHERE metric = ?");
        verify(c, times(2)).prepareStatement(startsWith("UPDATE core.process_watch w SET recheck_due_at = now()"));
        verify(ps, times(4)).setString(1, "was_valid");
        verify(ps, times(4)).setString(1, "was_not");
    }
}
