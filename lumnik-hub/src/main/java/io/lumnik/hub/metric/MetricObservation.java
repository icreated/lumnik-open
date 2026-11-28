package io.lumnik.hub.metric;

import java.util.Set;

/**
 * What the Ask's own transaction saw of one metric view its answer cites (#2150): the view as the card names it, its
 * measures that witnessed a number of the answer, the compilation the rows came from ({@code null}: its comment carries
 * no version, so it is unknown) and whether a group of the view counts a disputed row. No measure: the probe could not
 * tell ({@link #unknown}), or the view is disputed and witnessed none of the answer's numbers; either way the metric is
 * named as possibly disputed, never left unsaid.
 */
public record MetricObservation(String view, Set<String> measures, Integer version, boolean disputed) {

    public MetricObservation {
        measures = Set.copyOf(measures);
    }

    /** A view whose probe could not tell (it failed): no measure, no version, possibly disputed. */
    public static MetricObservation unknown(String view) {
        return new MetricObservation(view, Set.of(), null, true);
    }
}
