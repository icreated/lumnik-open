package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.lumnik.hub.connector.mapping.writer.RelationWriters;
import io.lumnik.hub.connector.mapping.writer.RelationWriters.Beneath;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.metric.HeldByNames;
import io.lumnik.hub.metric.MetricWatermark;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeSet;

/**
 * The freshness dial (P5): how recent are the rows an answer read? The signal is what the runs of the connectors that
 * wrote them attest of their sources (#2343, {@link MetricWatermark#dateOf}, the rule every « data as of » follows): per
 * stream — a writer and each of its enabled endpoints — the newest instant its runs attest, then the oldest stream's.
 * Never a run's end: a run that read nothing new handed over no row. Never a MAX over million-row mirror tables (no
 * index on _ingested_at; a seq scan per ask would not survive production volume).
 *
 * <p>#2146: the tables are found from the relations read. An Entity may publish a table under a scope its writer does
 * not carry (#2048), and another connector of that scope may write something else: the scope says nothing about who
 * wrote the rows. {@link RelationWriters} follows a view down to the tables of data beneath it (#2284 made it its
 * own), never the hub's own tables a view may read beside them. #2349: an Entity's view on the way may join a metric;
 * the tenant's result of it is dated by its own {@code as_of}, and counts as one more source.
 *
 * <p>Admin datasource (small cross-schema join): the explicit tenant_id filters ARE the guard — same contract as
 * WorkflowObservationStore. Each stream answers with one probe per run status, from the head of a partial index
 * (V120, V136), whatever its history (#907).
 */
@ApplicationScoped
public class ScopeFreshness {

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Inject HeldByNames heldByNames;

    /** Empty when what the relations hold is not dated (fresh install, one-shot-only, a stream that attests nothing
     *  yet, a table of data no live connector writes, a joined metric with no result for the tenant) — the caller
     *  surfaces absence, never a fake timestamp.
     *  {@code relations} are {@code schema.name}, in the case the hub created them, as {@link LeakGuard#withSchema}
     *  writes a card's table.
     *
     *  <p>Partial counts, with its start, and must: such a run wrote everything it read and simply did not read
     *  everything there was. On a topic whose retention keeps overtaking the cursor — the very condition Partial
     *  exists to report — EVERY run ends Partial, and excluding them would print a stale "data as of" (or nothing)
     *  while fresh rows land on every run. */
    public Optional<Instant> asOf(long tenantId, Collection<String> relations) {
        return dated(tenantId, relations).map(Dated::at);
    }

    /** {@link #asOf}, with the source that holds the date (#2400), decided with it. */
    public Optional<Dated> dated(long tenantId, Collection<String> relations) {
        try (Connection c = adminDs.getConnection()) {   // one connection: what is beneath, then its date
            return Optional.ofNullable(dated(c, tenantId, relations));
        } catch (Exception e) {
            // Freshness must never fail an answer — absent beats broken.
            return Optional.empty();
        }
    }

    /** A « data as of » as a caller is told it (#2400): the date, and the source holding it when they may know it. */
    public record Shown(Instant at, DataAsOfHeldBy heldBy) {}

    /**
     * The date of {@code relations} ({@link #asOf}) and of the metric results read beside them, {@code metrics} by name
     * to their date and its holder (null: no date) — the Ask's materialised and joined reads — with the source holding it,
     * as the caller may be told it ({@link HeldByNames}). The oldest by the one rule, {@link MetricWatermark#oldest}:
     * the relations' source first, then the metrics by name. One admin connection: the probe reads what judges a
     * stream holding the date, so a view or an answer held by one reads nothing more; a stored holder (a materialised
     * generation's) or a metric holding it is read on the same connection. Empty when there is no date.
     */
    public Optional<Shown> shown(long tenantId, Collection<String> relations, SortedMap<String, Dated> metrics) {
        if (relations.isEmpty() && metrics.isEmpty()) return Optional.empty();
        try (Connection c = adminDs.getConnection()) {
            List<Dated> candidates = new ArrayList<>();
            if (!relations.isEmpty()) candidates.add(dated(c, tenantId, relations));
            candidates.addAll(metrics.values());
            Dated oldest = MetricWatermark.oldest(candidates);
            return oldest == null ? Optional.empty()
                : Optional.of(new Shown(oldest.at(), heldByNames.shown(c, tenantId, oldest.heldBy())));
        } catch (Exception e) {
            return Optional.empty();   // absent beats broken
        }
    }

    private static Dated dated(Connection c, long tenantId, Collection<String> relations) {
        Beneath beneath = RelationWriters.beneath(c, relations);
        return MetricWatermark.dateOf(c, tenantId, beneath.tables(), joinedBy(c, tenantId, beneath.entities()))
            .orElse(null);
    }

    /**
     * The metrics {@code entities} join (#2349), from their stored manifests on {@code c}, never a cache that may not
     * hold a join yet: a date would then read newer than a figure. A view whose manifest this tenant does not read, or
     * this hub cannot read, throws: what it joins is unknown, so no date is shown — as {@code MetricWatermark#reads}
     * leaves such a view a table nothing attests. Each entity alone: one whose view another reads was found beneath the
     * relations too.
     */
    private static Set<String> joinedBy(Connection c, long tenantId, List<String> entities) {
        Set<String> joined = new TreeSet<>();
        for (String name : entities) {
            MetricJoiners.readableEntity(c, tenantId, name)
                .orElseThrow(() -> new IllegalStateException("no Entity this tenant reads for a view beneath"))
                .metricJoins().forEach(j -> joined.add(j.metric()));
        }
        return joined;
    }
}
