package io.lumnik.hub.event;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * What {@link EventHorizonWatch} last read, for the operator's monitoring (#2691). Tagged by the hub's own consumer
 * names and by cause, both a short fixed list, never by tenant. A gauge that is not known is absent: neither its last
 * value nor 0, which would say that all is well. A check that hangs, or never starts, throws nothing and leaves the last
 * values in place: {@link #AGE}, read at the scrape and there from the hub's start, is what tells it.
 */
@Startup
@ApplicationScoped
public class EventGauges {

    static final String LAG = "lumnik_event_consumer_lag_seconds";
    static final String HELD = "lumnik_events_held";
    static final String AGE = "lumnik_events_check_age_seconds";

    @Inject MeterRegistry registry;

    LongSupplier nanos = System::nanoTime;

    /** When the last check that read everything ended, on {@link #nanos}; the hub's start before the first one. */
    private volatile long checkedAt;
    private MultiGauge lag;
    private MultiGauge held;

    @PostConstruct
    void register() {
        checkedAt = nanos.getAsLong();
        Gauge.builder(AGE, () -> (nanos.getAsLong() - checkedAt) / 1e9)
            .description("Time since the event gauges were last read from the database")
            .register(registry);
        lag = MultiGauge.builder(LAG)
            .description("Age of the first event this consumer has not read; 0 when it read all it may")
            .register(registry);
        held = MultiGauge.builder(HELD)
            .description("Events no consumer may read yet, by cause")
            .register(registry);
    }

    void known(Map<String, Double> lagSeconds, long openTransaction, long restoredDatabase) {
        lag.register(lagSeconds.entrySet().stream()
            .map(e -> MultiGauge.Row.of(Tags.of("consumer", e.getKey()), e.getValue())).toList(), true);
        held.register(List.of(
            MultiGauge.Row.of(Tags.of("cause", "open_transaction"), openTransaction),
            MultiGauge.Row.of(Tags.of("cause", "restored_database"), restoredDatabase)), true);
        checkedAt = nanos.getAsLong();
    }

    void unknown() {
        lag.register(List.of(), true);
        held.register(List.of(), true);
    }
}
