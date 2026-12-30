package io.lumnik.hub.flyway;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2846: V33 ships with one comment in lumnik Open and another in lumnik Pro, so a database created by one edition
 * holds a checksum the other did not know: the hub stopped at its start. Both are the same migration.
 */
@QuarkusTest
class EditionChecksumIT {

    @Inject PlatformFlywayRunner runner;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private int own;

    @BeforeEach
    void ownChecksum() {
        own = checksum();
    }

    @AfterEach
    void restore() {
        record(own);
    }

    private int checksum() {
        return Jdbc.queryOne(adminDs, "checksum", "SELECT checksum FROM core.flyway_schema_history WHERE version = '33'",
            ps -> { }, rs -> rs.getInt(1)).orElseThrow();
    }

    private void record(int checksum) {
        Jdbc.update(adminDs, "record", "UPDATE core.flyway_schema_history SET checksum = ? WHERE version = '33'",
            ps -> ps.setInt(1, checksum));
    }

    @Test
    void theOtherEditionsDatabaseStartsAndTakesThisOnesChecksum() {
        assertThat(PlatformFlywayRunner.V33_CHECKSUMS).as("this edition's own text").contains(own).hasSize(2);
        record(PlatformFlywayRunner.V33_CHECKSUMS.stream().filter(c -> c != own).findFirst().orElseThrow());

        runner.onStart(new StartupEvent());

        assertThat(checksum()).isEqualTo(own);
    }

    /** Only the two texts shipped: any other change to an applied migration still stops the hub. */
    @Test
    void anyOtherChecksumIsStillRefused() {
        record(12_345);

        assertThatThrownBy(() -> runner.onStart(new StartupEvent())).isInstanceOf(FlywayValidateException.class);
        assertThat(checksum()).isEqualTo(12_345);
    }
}
