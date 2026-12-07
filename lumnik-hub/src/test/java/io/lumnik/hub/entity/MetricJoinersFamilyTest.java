package io.lumnik.hub.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.metric.PointKey;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * #2288: an Entity reads a joined metric's column by its family, so a column the writer widens ({@code integer} to
 * {@code numeric}) or a sum that becomes a count keeps the Entity's view readable.
 */
class MetricJoinersFamilyTest {

    @ParameterizedTest
    @CsvSource({
        "smallint, numeric", "integer, numeric", "bigint, numeric", "numeric, numeric", "'numeric(12,2)', numeric",
        "real, numeric", "double precision, numeric",
        "date, date", "timestamp without time zone, timestamp", "timestamp with time zone, timestamptz",
        "timestamp(3) with time zone, timestamptz", "timestamptz, timestamptz", "timestamp, timestamp",
        "text, text", "boolean, text", "'character varying(20)', text"
    })
    void aColumnIsReadByItsFamily(String type, String family) {
        assertThat(PointKey.family(type)).isEqualTo(family);
    }
}
