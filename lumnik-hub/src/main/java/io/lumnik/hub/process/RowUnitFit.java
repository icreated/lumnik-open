package io.lumnik.hub.process;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.ProcessUnitChangedException;
import io.lumnik.hub.metric.MetricDefinitionLock;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.process.ProcessManifestStore.OfTenant;
import io.lumnik.hub.process.RowRollFit.Elsewhere;
import io.lumnik.hub.process.RowRollFit.Judged;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.view.ViewFilter;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * #2484: a row Process compares numbers written against the units its columns held when it was applied
 * ({@link ProcessUnits}). An Entity's apply that changes one of them would leave it reading the same numbers in another
 * unit, deciding in silence on what it never meant. Judged as {@link RowColumnFit} judges a column the view would not
 * return (#2412): at the Entity's apply, every enabled row Process on its view; at the Process's enable, itself.
 */
public final class RowUnitFit {

    private RowUnitFit() {
    }

    /** The gesture of one tenant's Process: its thresholds are read again in the new unit only by its own apply. */
    static final String GESTURE = " — apply it again with its thresholds in the new unit, then enable it";

    /**
     * Each enabled row Process on {@code entity}'s view, judged against the units {@code entity} declares, on the apply's
     * transaction. A unit moves, or not, on the Entity: {@code before}, the stored definition this apply rewrites, against
     * {@code entity}, once — none moved, none is judged. An enabled Process was written against {@code before}'s units: an
     * apply moving one it reads never left it enabled, and one recorded none for a column given a unit since. When no
     * stored definition can be read ({@code before} null), what its apply recorded. One of the caller's tenant refuses
     * the apply, named when the caller holds its scope, said once in structure when not; another tenant's — a shared
     * Entity, applied by the hub — never refuses it: it is {@link Elsewhere}, disabled by the apply. A unit a Process
     * recorded none for is filled in first ({@link #fill}): judged or not, a refusal rolls it back with the apply.
     */
    public static Judged judge(Connection c, EntityManifest entity, EntityManifest before, long caller,
                               Set<String> callerScopes) {
        // #2515: a column it joins from a metric, in its measure's unit, on both sides. #2541: every unit in the
        // Entity's owner's, whoever applies it and whichever tenant's Process reads it — a row Process writes none
        Vocabulary units = EntityUnits.vocabulary(c, entity);
        Map<String, UnitRef> now = EntityUnits.of(c, caller, entity, units);
        Map<String, UnitRef> declared = before == null ? null : EntityUnits.of(c, caller, before, units);
        fill(c, entity, caller, declared, now);
        if (declared != null && !UnitWarnings.anyMoved(declared, now)) return Judged.NONE;
        return judgeEach(c, entity, caller, callerScopes, "entity", entity.name(), p -> {
            List<ViewFilter> conds = ProcessUnits.conditions(p.process());
            Map<String, UnitRef> was = declared != null ? ProcessUnits.snapshot(conds, declared, units)
                : ProcessUnits.recorded(c, p.tenant(), p.process().name(), units).orElse(Map.of());
            return ProcessUnits.changed(conds, was, now, units);
        });
    }

    /**
     * #2515: the same rule at the apply of {@code metric}, for each enabled row Process on the view of an Entity joining
     * it ({@code joiners}): a column joined from it holds the unit of the measure it maps, which moves from {@code before},
     * the definition this apply rewrites, to the one it has just written. One of the caller's tenant refuses the apply
     * ({@link ProcessUnitChangedException}); another tenant's — a shared metric, applied by the hub — is disabled, as
     * judged, and returned. A unit a Process recorded none for is filled in, enabled or not, with the one it was written
     * against ({@link ProcessUnits#give}). On the apply's transaction, under the metric's lock: the doors of a row
     * Process on a joining Entity hold it shared ({@link MetricDefinitionLock#sharedJoinedBy}), so none records a unit
     * this apply moves unjudged.
     */
    public static List<Elsewhere> judgeMetric(Connection c, String metric, StoredCitation before,
                                              Collection<EntityManifest> joiners, long caller, Set<String> callerScopes) {
        List<Elsewhere> elsewhere = new ArrayList<>();
        for (EntityManifest entity : joiners) {
            Vocabulary units = EntityUnits.vocabulary(c, entity);   // the Entity's owner's (#2541)
            Map<String, UnitRef> was = EntityUnits.before(c, caller, entity, metric, before, units);
            Map<String, UnitRef> is = EntityUnits.of(c, caller, entity, units);
            fill(c, entity, caller, was, is);
            if (UnitWarnings.anyMoved(was, is)) {
                Judged judged = judgeEach(c, entity, caller, callerScopes, "metric", metric,
                    p -> ProcessUnits.changed(ProcessUnits.conditions(p.process()), was, is, units));
                judged.refusal().ifPresent(why -> {
                    throw new ProcessUnitChangedException(why);
                });
                elsewhere.addAll(judged.elsewhere());
            }
        }
        return RowRollFit.disable(c, elsewhere, METRIC_DISABLED);
    }

    /**
     * {@link RowRollFit#judgeEach}, for a unit {@code moved} finds that the apply of the {@code kind} ({@code entity},
     * {@code metric}) {@code name} moves under a Process.
     */
    private static Judged judgeEach(Connection c, EntityManifest entity, long caller, Set<String> callerScopes,
                                    String kind, String name, Function<OfTenant, Optional<ProcessUnits.Changed>> moved) {
        String applied = kind + " " + name;
        return RowRollFit.judgeEach(c, entity, caller, callerScopes, p -> moved.apply(p).map(changed -> new RowRollFit.Unfit(
                "process " + p.process().name() + " compares " + changed.sentence(),
                "an apply of " + applied + " changed a unit it compares: " + changed.sentence() + GESTURE)),
            applied + " would change the unit of a column a row process compares", it -> " — disable " + it + ", apply "
            + "the " + kind + ", apply " + it + " again with its thresholds in the new unit, then enable " + it);
    }

    /**
     * What a Process recorded none for, filled, enabled or not, of each tenant that reads {@code entity} as applied from
     * {@code caller} ({@link ProcessUnits#give}): the unit the column held in {@code was}, the definition the apply
     * replaces — a formula's, recorded as none before #2489; a joined column's, before #2515 — else the one {@code now}
     * gives it ({@code was} null: no stored definition). A later move of it is then judged at their enable too.
     */
    private static void fill(Connection c, EntityManifest entity, long caller, Map<String, UnitRef> was,
                             Map<String, UnitRef> now) {
        Map<String, UnitRef> fill = new LinkedHashMap<>(now);
        if (was != null) fill.putAll(was);
        ProcessUnits.give(c, RowRollFit.viewOf(entity), ManifestOwner.of(caller), fill);
    }

    /** {@link RowRollFit#disable}: each of {@code elsewhere} disabled as judged, its reason kept until its enable. */
    public static List<Elsewhere> disable(Connection c, List<Elsewhere> elsewhere) {
        return RowRollFit.disable(c, elsewhere, DISABLED);
    }

    /** What the reset of a Process an Entity's apply disables says caused it. */
    private static final String DISABLED = "an Entity's apply changed the unit of a column it compares";

    /** What the reset of a Process a metric's apply disables says caused it (#2515). */
    private static final String METRIC_DISABLED = "a metric's apply changed the unit of a column it compares";
}
