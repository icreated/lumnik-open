package io.lumnik.hub.event;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2691: what the operator's monitoring reads of the event spine. A value nobody read is absent, never 0. */
class EventGaugesTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final EventGauges gauges = new EventGauges();
    private long now = 5_000_000_000L;

    @BeforeEach
    void register() {
        gauges.registry = registry;
        gauges.nanos = () -> now;
        gauges.register();
    }

    @Test
    void nothing_is_said_before_the_first_check() {
        assertNothingSaid();
    }

    @Test
    void a_check_replaces_the_last_one() {
        gauges.known(Map.of("webhook", 0.0, "email", 30.0), 0, 0);
        gauges.known(Map.of("webhook", 90.0), 4, 13_448);

        assertThat(registry.get(EventGauges.LAG).gauges()).singleElement()
            .satisfies(g -> {
                assertThat(g.getId().getTag("consumer")).isEqualTo("webhook");
                assertThat(g.value()).isEqualTo(90);
            });
        assertThat(held("open_transaction")).isEqualTo(4);
        assertThat(held("restored_database")).isEqualTo(13_448);
    }

    @Test
    void a_check_that_fails_leaves_no_value_behind() {
        gauges.known(Map.of("webhook", 0.0), 0, 0);
        EventHorizonWatch watch = new EventHorizonWatch();   // no entity manager: the check fails
        watch.gauges = gauges;

        assertThatThrownBy(watch::tick).isInstanceOf(RuntimeException.class);

        assertNothingSaid();
    }

    /** A check that hangs throws nothing: only its age, read at the scrape, says that the values are old. */
    @Test
    void the_age_grows_until_a_check_succeeds() {
        pass(Duration.ofMinutes(4));
        assertThat(age()).isEqualTo(240);

        gauges.known(Map.of("webhook", 0.0), 0, 0);
        assertThat(age()).isZero();

        pass(Duration.ofMinutes(5));
        gauges.unknown();
        assertThat(age()).isEqualTo(300);
    }

    private void pass(Duration time) {
        now += time.toNanos();
    }

    private double age() {
        return registry.get(EventGauges.AGE).gauge().value();
    }

    private void assertNothingSaid() {
        assertThat(registry.find(EventGauges.LAG).gauges()).isEmpty();
        assertThat(registry.find(EventGauges.HELD).gauges()).isEmpty();
    }

    private double held(String cause) {
        return registry.get(EventGauges.HELD).tag("cause", cause).gauge().value();
    }
}
