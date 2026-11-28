package io.lumnik.extraction.spi.ask;

import java.util.List;

/**
 * A declared metric an answer cites (#2150): its name, title and the compilation its number came from, and one entry
 * per measure holding a number of the answer — never the measures that hold none, so a count is not shown with another
 * measure's unit. The hub cites a metric only when every number of the answer is a value the cited metrics hold. The
 * unit and the definition are the hub's, rendered from the manifest, never the model's words.
 *
 * <p>{@code disputed}: some group of the metric counts a fused row whose sources disagree on a column it reads, or the
 * hub could not tell (unknown is said as possible, never as clean). {@link AskResult} then names
 * {@link AskResult#DOOR_CONFLICTS}.
 *
 * <p>{@code definitionVersion}: the compilation the rows were read from; the newest one, disputed, when the view did
 * not say. {@code measures} is empty when the answer cites no measure of a disputed metric (a disputed figure is never
 * left unsaid), when the hub could not check the answer's numbers against the metric (its check failed: version
 * {@code 0}), or could not read the metric's words: they do not read, or the metric was deleted between
 * the read and the citation. The metric is then cited by its name (its {@code title} too), always disputed, at the
 * version observed, or {@code 0} when that is unknown (a compilation starts at 1).
 */
public record MetricCitation(String name, String title, int definitionVersion, boolean disputed,
                             List<CitedMeasure> measures) {

    /** One measure read: its output column, its unit (null for a count or a date) and its definition. */
    public record CitedMeasure(String column, String unit, String definition) {}

    public MetricCitation {
        measures = measures == null ? List.of() : List.copyOf(measures);
    }
}
