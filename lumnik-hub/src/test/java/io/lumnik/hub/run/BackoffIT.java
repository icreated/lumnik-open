package io.lumnik.hub.run;

import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The one backoff a failed metric computation and a paused export queue follow (#2234, spec §15.4): 1 minute after
 * the first failure, twice as long after each further one, never more than 1 hour — and no overflow however many
 * failures a row has counted. {@code now()} is the transaction's own time, so the difference is exact.
 */
@QuarkusTest
class BackoffIT {

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @ParameterizedTest(name = "{0} failure(s) before: {1} s")
    @CsvSource({"0, 60", "1, 120", "2, 240", "3, 480", "4, 960", "5, 1920", "6, 3600", "7, 3600", "40, 3600"})
    void theNextAttemptDoublesFromOneMinuteUpToOneHour(int failuresBefore, long seconds) {
        long waited = Jdbc.queryOne(adminDs, "BackoffIT",
                "SELECT extract(epoch FROM (" + Backoff.nextAttemptAt("?::int") + ") - now())::bigint",
                ps -> ps.setInt(1, failuresBefore), rs -> rs.getLong(1))
            .orElseThrow();
        assertThat(waited).isEqualTo(seconds);
    }
}
