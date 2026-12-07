package io.lumnik.hub.connector.mapping;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ZonesTest {

    /** A zone as an integrator writes it, in a freshness decision and a Workflow's due evidence alike (#2283). */
    @ParameterizedTest
    @CsvSource({"UTC, UTC", "Etc/UTC, UTC", "Z, UTC", "Europe/Paris, Europe/Paris", "+02:00, +02:00"})
    void a_zone_is_named_as_an_integrator_writes_it(String zone, String name) {
        assertThat(Zones.name(ZoneId.of(zone))).isEqualTo(name);
    }
}
