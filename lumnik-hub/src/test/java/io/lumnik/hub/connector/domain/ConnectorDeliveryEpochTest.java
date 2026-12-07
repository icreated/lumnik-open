package io.lumnik.hub.connector.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2274: the connector's delivery epoch is the durable trace of a lifecycle event, written in the door's own
 * transaction — moved by a real change of what is expected, never by an identical write.
 */
class ConnectorDeliveryEpochTest {

    private static Map<String, Object> expecting(String by) {
        return Map.of("expects", Map.of("every", "day", "by", by), "transport", Map.of("kind", "local"));
    }

    private static Connector csv() {
        Connector c = new Connector();
        c.setTypeId("csv-file");
        c.setConfig(expecting("07:00"));
        return c;
    }

    @Test
    void an_identical_write_moves_nothing() {
        Connector c = csv();
        long before = c.getDeliveryEpoch();

        c.setConfig(expecting("07:00"));
        c.setConfig(Map.of("expects", Map.of("by", "07:00", "every", "day", "zone", "UTC"), "transport", Map.of()));
        c.setEnabled(true);
        c.setTypeId("csv-file");

        assertThat(c.getDeliveryEpoch()).isEqualTo(before);
    }

    @Test
    void a_to_b_to_a_moves_the_epoch_twice() {
        Connector c = csv();
        long before = c.getDeliveryEpoch();

        c.setConfig(expecting("08:00"));
        c.setConfig(expecting("07:00"));

        assertThat(c.getDeliveryEpoch()).isEqualTo(before + 2);
    }

    @Test
    void enabled_type_and_dropping_expects_each_move_it() {
        Connector c = csv();
        long before = c.getDeliveryEpoch();

        c.setEnabled(false);
        c.setEnabled(true);
        c.setConfig(Map.of("transport", Map.of("kind", "local")));
        c.setTypeId("hello-world");

        assertThat(c.getDeliveryEpoch()).isEqualTo(before + 4);
    }

    @Test
    void an_endpoint_moves_its_own_epoch_on_enabled_only() {
        ConnectorEndpoint ep = new ConnectorEndpoint();
        ep.setEnabled(true);
        ep.setPath("export/a.csv");
        ep.setConfig(Map.of("name", "t"));
        assertThat(ep.getDeliveryEpoch()).isZero();

        ep.setEnabled(false);
        ep.setEnabled(false);
        ep.setEnabled(true);

        assertThat(ep.getDeliveryEpoch()).isEqualTo(2);
        assertThat(List.of(ep.isEnabled())).containsExactly(true);
    }
}
