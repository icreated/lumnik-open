package io.lumnik.hub.sql;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.mapping.Infinity;
import io.lumnik.hub.testsupport.JvmZone;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.PGStatement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2878: a date and a time read as PostgreSQL holds them, whatever the calendar and the zone of the hub: the ten days that
 * Rome skipped in 1582, the one Samoa skipped in 2011, the early years. In the driver's text form and in its binary one.
 */
@QuarkusTest
class TemporalReadIT {

    private static final String[][] DAYS = {{"2026-07-01", "2026-07-01"}, {"2011-12-30", "2011-12-30"}, {"1582-10-10", "1582-10-10"},
        {"1582-10-04", "1582-10-04"}, {"1582-10-15", "1582-10-15"}, {"0001-01-01", "0001-01-01"}, {"4712-01-01 BC", "-4711-01-01"},
        {"12026-07-01", "+12026-07-01"}, {"infinity", "infinity"}, {"-infinity", "-infinity"}};

    private static final String[][] TIMES = {{"2026-07-01 00:00:00.0005", "2026-07-01T00:00:00.000500Z"},
        {"2011-12-30 10:00", "2011-12-30T10:00:00Z"}, {"2026-03-08 02:30", "2026-03-08T02:30:00Z"},
        {"1582-10-10 12:00", "1582-10-10T12:00:00Z"}, {"0001-01-01", "0001-01-01T00:00:00Z"},
        {"4712-01-01 BC", "-4711-01-01T00:00:00Z"}, {"infinity", "infinity"}, {"-infinity", "-infinity"}};

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Pacific/Apia", "Europe/Paris", "America/New_York"})
    void everyDayAndTimeReadsAsItIsHeld(String zone) throws Exception {
        JvmZone.inZone(zone, () -> {
            for (int threshold : new int[] {0, -1}) {   // the driver's text form, then its binary one
                for (String[] day : DAYS) assertThat(read("date", day[0], threshold)).as(day[0]).isEqualTo(day[1]);
                for (String type : new String[] {"timestamptz", "timestamp"})
                    for (String[] time : TIMES) assertThat(read(type, time[0], threshold)).as(type + " " + time[0]).isEqualTo(time[1]);
            }
        });
    }

    private String read(String type, String value, int threshold) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            TemporalText.utcSession(c);
            try (PreparedStatement ps = c.prepareStatement("SELECT CAST(? AS " + type + ")")) {
                ps.unwrap(PGStatement.class).setPrepareThreshold(threshold);
                ps.setString(1, value);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    Object read = TemporalText.read(rs, 1);
                    if (type.equals("timestamp") && !Infinity.is(read))
                        assertThat(TemporalText.clock((Timestamp) read)).isEqualTo(rs.getObject(1, LocalDateTime.class));
                    return TemporalText.render(read);
                }
            } finally {
                c.rollback();
                c.setAutoCommit(true);
            }
        }
    }
}
