package io.lumnik.hub.period;

import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.period.CloseSnapshot.Source;
import io.lumnik.hub.period.CloseSnapshot.Tier;
import io.lumnik.hub.period.CloseSnapshotStore.Refused;
import io.lumnik.hub.period.PeriodRequest.TierRequest;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * A period's tiers resolved against the Processes that define them (#2302): each applied for the tenant and enabled —
 * a close never reuses, silently, a rule the business withdrew — all watching one source, an Entity's view or a metric,
 * in one scope. A Process gives its condition and its revision, never its remembered state.
 */
public final class PeriodTiers {

    /** What the tiers watch, their scope, the tiers with their Processes' revisions, and the Processes in order. */
    public record Resolved(Source source, String scope, List<Tier> tiers, List<StoredProcess> processes) {}

    private PeriodTiers() {}

    /**
     * The tiers of {@code request}. A Process whose scope {@code mayRead} refuses is answered as an absent one, before
     * anything else is said of it — its state, its scope, its source — so a bound caller learns nothing it may not hold.
     */
    public static Resolved resolve(Connection c, long tenant, PeriodRequest request, ProcessManifestStore store,
                                   Predicate<String> mayRead) {
        List<Tier> tiers = new ArrayList<>();
        List<StoredProcess> processes = new ArrayList<>();
        Source source = null;
        String scope = null;
        String first = null;
        for (TierRequest t : request.tiers()) {
            StoredProcess p = store.findByName(c, tenant, t.process()).filter(found -> mayRead.test(found.scope()))
                .orElseThrow(() -> new Refused(404, "no process " + t.process()));
            if (!p.enabled()) throw new Refused(409, "process " + p.name() + " is disabled; a period reads enabled rules");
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
            processes.add(p);
        }
        return new Resolved(source, scope, List.copyOf(tiers), List.copyOf(processes));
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
