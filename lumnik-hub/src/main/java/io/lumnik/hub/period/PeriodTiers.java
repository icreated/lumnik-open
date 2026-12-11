package io.lumnik.hub.period;

import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.period.CloseSnapshot.Source;
import io.lumnik.hub.period.CloseSnapshot.Tier;
import io.lumnik.hub.period.CloseSnapshotStore.Refused;
import io.lumnik.hub.period.PeriodRequest.TierRequest;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.view.ViewFilter;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * A period's tiers resolved against the Processes that define them (#2302): each applied for the tenant and enabled —
 * a close never reuses, silently, a rule the business withdrew — all watching one source, an Entity's view or a metric,
 * in one scope. A Process gives its condition and its revision, never its remembered state. A Process declaring a table
 * of bands (#2301) gives every tier at once: its bands, in order, and its default.
 */
public final class PeriodTiers {

    /**
     * What the tiers watch, their scope, the tiers with their Processes' revisions, each tier's condition parsed as the
     * Process parses it, the default tier, and the Processes in order, each once.
     */
    public record Resolved(Source source, String scope, List<Tier> tiers, List<List<ViewFilter>> conditions,
                           String defaultTier, List<StoredProcess> processes) {}

    private PeriodTiers() {}

    /**
     * The tiers of {@code request}. A Process whose scope {@code mayRead} refuses is answered as an absent one, before
     * anything else is said of it — its shape, its state, its scope, its source — so a bound caller learns nothing it
     * may not hold.
     */
    public static Resolved resolve(Connection c, long tenant, PeriodRequest request, ProcessManifestStore store,
                                   Predicate<String> mayRead) {
        if (request.process() != null) return table(c, tenant, request.process(), store, mayRead);
        List<Tier> tiers = new ArrayList<>();
        List<List<ViewFilter>> conditions = new ArrayList<>();
        List<StoredProcess> processes = new ArrayList<>();
        Source source = null;
        String scope = null;
        String first = null;
        for (TierRequest t : request.tiers()) {
            StoredProcess p = readable(c, tenant, t.process(), store, mayRead);
            if (p.bands() != null)
                throw new Refused(400, "process " + p.name() + " declares bands: close it with process");
            enabled(p);
            Source watched = sourceOf(p);
            if (source == null) {
                source = watched;
                scope = p.scope();
                first = p.name();
            } else if (!source.equals(watched)) {
                throw new Refused(400, "tiers watch different sources: " + first + " watches " + source.kind() + " "
                    + source.name() + ", " + p.name() + " watches " + watched.kind() + " " + watched.name());
            } else if (!scope.equals(p.scope())) {
                throw new Refused(400, "tiers have different scopes: " + first + " is " + scope + ", " + p.name()
                    + " is " + p.scope());
            }
            tiers.add(new Tier(t.name(), p.name(), p.revision()));
            conditions.add(Rule.of(p).lines().getFirst());
            processes.add(p);
        }
        return new Resolved(source, scope, List.copyOf(tiers), List.copyOf(conditions), request.defaultTier(),
            List.copyOf(processes));
    }

    /** A band table's bands as the tiers, each naming the table with its revision, and its default as the default. */
    private static Resolved table(Connection c, long tenant, String name, ProcessManifestStore store,
                                  Predicate<String> mayRead) {
        StoredProcess p = readable(c, tenant, name, store, mayRead);
        if (p.bands() == null)
            throw new Refused(400, "process " + p.name() + " declares when, not bands: name its tiers");
        enabled(p);
        Source source = sourceOf(p);
        List<Tier> tiers = p.bands().bands().stream().map(b -> new Tier(b.name(), p.name(), p.revision())).toList();
        return new Resolved(source, p.scope(), tiers, Rule.of(p).lines(), p.bands().otherwise().name(), List.of(p));
    }

    /** The Process named, unless absent or of a scope {@code mayRead} refuses: then « no process », alike. */
    private static StoredProcess readable(Connection c, long tenant, String name, ProcessManifestStore store,
                                          Predicate<String> mayRead) {
        return store.findByName(c, tenant, name).filter(found -> mayRead.test(found.scope()))
            .orElseThrow(() -> new Refused(404, "no process " + name));
    }

    private static void enabled(StoredProcess p) {
        if (!p.enabled()) throw new Refused(409, "process " + p.name() + " is disabled; a period reads enabled rules");
    }

    /** An Entity's view or a metric; a Process on a plain table has no subjects a period can name. */
    private static Source sourceOf(StoredProcess p) {
        if (p.onMetric() != null) return new Source("metric", p.onMetric());
        String entity = EntityViewCompiler.entityNameFromView(p.onTable());
        if (entity == null)
            throw new Refused(400, "process " + p.name() + " watches table " + p.onTable()
                + "; a period reads an Entity or a metric");
        return new Source("entity", entity);
    }
}
