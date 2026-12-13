package io.lumnik.hub.metric;

import java.util.List;
import java.util.UUID;

/**
 * The source that holds a « data as of » (#2400): the stream whose date is the oldest, decided where the date is
 * ({@link MetricWatermark#oldest}). Kept by its durable identity, never its display text — a connector, its endpoint
 * and a joined metric by their ids — so a reader is judged on the source as it is now ({@link HeldByNames}).
 */
public sealed interface HeldBy {

    /**
     * A connector's stream: {@code endpoint} is its endpoint's id, null for a writer whose runs carry none.
     * {@code seen} is what the probe that chose it read of it with the date — names and tags as they are now — so the
     * caller is judged without another read; null when it comes from storage.
     */
    record Stream(UUID connector, UUID endpoint, Seen seen) implements HeldBy {

        public Stream(UUID connector, UUID endpoint) {
            this(connector, endpoint, null);
        }
    }

    /**
     * A joined metric's result (#2349), dated by its own {@code as_of}: {@code id} is its manifest's (V141), never its
     * name, which another metric may hold after a delete.
     */
    record Metric(UUID id) implements HeldBy {}

    /** A connector's name and tags and its endpoint's name (null for none), as a probe read them. */
    record Seen(String connector, String endpoint, List<String> tags) {}
}
