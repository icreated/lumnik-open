package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.extraction.spi.ask.MetricCitation;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.hub.metric.MetricStore.Definition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The words of what an Ask's answer cites (#2150), after the read: each metric view its values witnessed is cited by
 * the definition of the version its rows came from ({@code metric_definition}, append-only, so a re-apply since cannot
 * change them), with only the measures that witnessed a number. A version the probe could not tell cites the newest
 * definition and says it may be disputed. A metric with no words left to read never costs the answer: deleted since
 * the read, or with words that do not read, it is cited by its name, possibly disputed, and the others stand.
 *
 * <p>All or nothing after the witness: the witness vouched for the answer's numbers with every view it cited. When one
 * of them cannot be cited (its stored measures are not the ones that witnessed, or the name is held by an owner this
 * tenant does not read, whose words they are), no view is cited by witness. What is disputed is still said: a view
 * observed with no measure (its probe could not tell, {@link MetricObservation#unknown}, version 0; or it is disputed
 * and witnessed nothing, at the version read) is named, possibly disputed, whatever else happens; and a witnessed view
 * that was disputed (or whose version is unknown) keeps its name-only disputed line when the others go. An unknown or a
 * dispute is said as possible, never as clean. A name another owner holds is never said, on any of these lines.
 */
@ApplicationScoped
public class MetricCitations {

    private static final Logger LOG = Logger.getLogger(MetricCitations.class);

    @Inject MetricStore store;

    /**
     * {@code states}: the state of each materialised view the Ask read, in the snapshot of its rows (#2319): a periodic
     * column is cited with the window the generation it came from was cut at, never a newer one's. A windows text that
     * cannot be read is no window, as a joined metric's is: the figure is cited by its rule alone, and never disputed.
     */
    public List<MetricCitation> of(long tenant, List<MetricObservation> seen, Map<String, Availability> states) {
        List<MetricCitation> cited = new ArrayList<>();
        List<MetricCitation> disputed = new ArrayList<>();   // what stays said when the witnessed citations go
        boolean lost = false;   // a view the witness relied on that cannot be cited
        for (MetricObservation o : seen) {
            String name = MetricCompiler.metricNameFromView(o.view());
            if (name == null) continue;
            if (o.measures().isEmpty()) {
                if (theirs(tenant, name, o)) continue;   // another owner's name and versions are never said
                MetricCitation c = byName(name, o);
                cited.add(c);
                disputed.add(c);
                continue;
            }
            boolean ours = true;   // false: held by an owner this tenant does not read, whose name it never says
            boolean byName = false;   // cited by its name alone, possibly disputed by definition
            try {
                Optional<Definition> d = definition(tenant, name, o);
                // none this tenant reads: deleted since the read committed, the number it gave stands under its name;
                // held by an owner this tenant does not read, its name and versions are theirs
                ours = d.isPresent() || !store.held(name);
                byName = d.isEmpty() && ours;
                Optional<MetricCitation> c = d.isPresent() ? cite(name, d.get(), o, states.get(o.view()))
                    : ours ? Optional.of(byName(name, o)) : Optional.empty();
                c.ifPresent(cited::add);
                lost |= c.isEmpty();
            } catch (RuntimeException e) {
                // the words are what is unknown: the line is possibly disputed by definition, and stays when the
                // witnessed citations go
                LOG.warn("the words of metric " + name + " could not be read; cited by its name, possibly disputed", e);
                MetricCitation c = byName(name, o);
                cited.add(c);
                disputed.add(c);
                continue;
            }
            if (ours && (o.disputed() || o.version() == null || byName)) disputed.add(byName(name, o));
        }
        return lost ? disputed : cited;
    }

    /**
     * The name is held by an owner this tenant does not read: a row holds it, and this tenant reads no definition of it
     * (at the version observed; any, when that is unknown). A store that cannot tell leaves the name the tenant's: it
     * is on the tenant's card, and a dispute is said rather than dropped.
     */
    private boolean theirs(long tenant, String name, MetricObservation o) {
        try {
            return store.held(name) && (o.version() == null ? store.latestDefinition(tenant, name).isEmpty()
                : store.definition(tenant, name, o.version()).isEmpty());
        } catch (RuntimeException e) {
            LOG.warn("whose metric " + name + " is could not be read; named as possibly disputed", e);
            return false;
        }
    }

    /** The metric by its name alone, at the version observed (0: unknown), possibly disputed, with no measure. */
    private static MetricCitation byName(String name, MetricObservation o) {
        return new MetricCitation(name, name, o.version() == null ? 0 : o.version(), true, List.of());
    }

    private Optional<Definition> definition(long tenant, String name, MetricObservation o) {
        return o.version() == null ? store.latestDefinition(tenant, name)
            : store.definition(tenant, name, o.version()).map(json -> new Definition(o.version(), json));
    }

    /**
     * Empty when neither a measure, an across, an over_time nor a periods column of the stored definition witnessed a
     * number (a card older than the definition). The measures come first, then the across columns, then the over_time
     * ones (#2248), then the periods ones (#2304), each in the order the citation holds them.
     */
    private static Optional<MetricCitation> cite(String name, Definition d, MetricObservation o, Availability at) {
        StoredCitation citation = StoredCitation.parse(name, d.citation());
        List<CitedMeasure> measures = citation.cited(o.measures(), at, new Windows(name, at)::window);
        if (measures.isEmpty()) return Optional.empty();
        return Optional.of(new MetricCitation(name, citation.title(), d.version(), o.disputed() || o.version() == null,
            measures));
    }

    /**
     * The windows of one cited view's generation, read once and only when a periods entry is cited: its stored text
     * parsed on the first ask. A text that is no JSON reads as no window, as {@code JoinedWindows.Memo} reads a row's,
     * and is logged once, naming the generation; an entry that holds none is empty.
     */
    private static final class Windows {
        private final String metric;
        private final Availability at;
        private JsonNode tree;
        private boolean read;

        Windows(String metric, Availability at) {
            this.metric = metric;
            this.at = at;
        }

        Optional<PeriodWindow> window(String entry) {
            if (!read) {
                read = true;
                if (at != null && at.windows() != null) {
                    try {
                        tree = MetricReader.windows(at.windows());
                    } catch (IllegalStateException e) {
                        LOG.warn("the windows of the current generation of metric " + metric + " (as of " + at.asOf()
                            + ") are not JSON; its periods are cited by their rule alone", e);
                    }
                }
            }
            return tree == null ? Optional.empty() : PeriodWindow.of(tree.path(entry));
        }
    }
}
