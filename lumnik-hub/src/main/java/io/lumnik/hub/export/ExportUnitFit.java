package io.lumnik.hub.export;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.unit.UnitsStore;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * #2485: an Export never delivers values whose unit changed under its receiver. An Entity's apply that moves the unit
 * of a column an Export delivers or filters on — its stored definition against the new one, by meaning; a unit given
 * where there was none moves no number — suspends the Export, the caller's tenant's and another's alike: an Export has
 * no disable to step aside with, and the receiver must be told before anything more reaches it. So does a metric's
 * apply, for a column an Entity joins from it (#2516). The suspension is the Export's own ({@code unit_suspended}):
 * every start of a run reads it where it claims one, and only a re-apply of the Export clears it.
 */
public final class ExportUnitFit {

    private ExportUnitFit() {}

    /** An Export an Entity's apply suspended: its tenant, its name, its scope and why. */
    public record Suspended(long tenant, String export, String scope, String cause) {}

    /** What an Export a unit moved under needs: its re-apply, once its receiver expects the new unit. */
    public static final String GESTURE = " — apply it again once its receiver expects the new unit";

    private static final ExportManifestParser PARSER = new ExportManifestParser();

    /** The one sentence of a suspended Export: every door that refuses it, the Entity's answer and the audit say it. */
    public static String sentence(String export, String cause) {
        return "export '" + export + "' is suspended: " + cause + GESTURE;
    }

    /**
     * What an apply — an Entity's, a metric's (#2516) — says of the Exports it suspended: the caller's tenant's, each
     * named when the caller holds its scope, the others said once in structure; another tenant's are never named (its
     * trail records them).
     */
    public static List<String> said(List<Suspended> exports, long tenant, Set<String> callerScopes) {
        List<String> said = new ArrayList<>();
        long unseen = 0;
        for (Suspended e : exports) {
            if (e.tenant() != tenant) continue;
            if (callerScopes == null || callerScopes.contains(e.scope())) said.add(sentence(e.export(), e.cause()));
            else unseen++;
        }
        if (unseen > 0)
            said.add(unseen + (unseen == 1 ? " export" : " exports") + " in a scope you do not hold "
                + (unseen == 1 ? "is" : "are") + " suspended too: a unit it delivers changed — an integrator holding its "
                + "scope applies it again once its receiver expects the new unit");
        return said;
    }

    /**
     * Each Export over {@code entity} of a tenant that reads it as applied from {@code caller} — its owner's, every
     * tenant's for a shared one — suspended when a column it reads moved unit since {@code before}, the stored definition
     * this apply rewrites. With none to compare ({@code before} null: the Entity deleted before — an Export outlives
     * that — or a definition this hub cannot read), every Export left over it is suspended: the units it delivers are
     * not known unchanged (#2505 review). A new Entity has none. On {@code c}: the apply's transaction, once every
     * refusal is judged.
     */
    public static List<Suspended> suspend(Connection c, EntityManifest entity, EntityManifest before, long caller) {
        // #2516: a column it joins from a metric, in its measure's unit, on both sides; #2541: in the Entity's owner's
        Vocabulary source = EntityUnits.vocabulary(c, entity);
        Map<String, UnitRef> was = before == null ? null : EntityUnits.of(c, caller, before, source);
        Map<String, UnitRef> now = EntityUnits.of(c, caller, entity, source);
        if (was != null && !UnitWarnings.anyMoved(was, now)) return List.of();
        Function<Long, Vocabulary> own = UnitsStore.perOwner(c);
        return suspend(c, entity, caller, was != null ? moved(was, now, source, own) : e -> "entity " + entity.name()
            + " was applied with no stored definition to compare its units with (deleted before, or one this hub "
            + "cannot read)");
    }

    /**
     * #2516: the same rule at the apply of {@code metric}, for each Export over an Entity joining it ({@code joiners}): a
     * column joined from it holds the unit of the measure it maps, which moves from {@code before}, the definition this
     * apply replaces, to the one it has just written. On the apply's transaction, under the metric's lock: an Export's
     * apply and its runs hold it shared ({@link ExportManifestStore#entityAsRead}), so neither acknowledges nor delivers a
     * unit this apply moves unseen.
     */
    public static List<Suspended> suspendForMetric(Connection c, String metric, StoredCitation before,
                                                   Collection<EntityManifest> joiners, long caller) {
        List<Suspended> suspended = new ArrayList<>();
        Function<Long, Vocabulary> own = UnitsStore.perOwner(c);
        for (EntityManifest entity : joiners) {
            Vocabulary source = EntityUnits.vocabulary(c, entity);   // the Entity's owner's (#2541)
            Map<String, UnitRef> was = EntityUnits.before(c, caller, entity, metric, before, source);
            Map<String, UnitRef> now = EntityUnits.of(c, caller, entity, source);
            if (UnitWarnings.anyMoved(was, now))
                suspended.addAll(suspend(c, entity, caller, moved(was, now, source, own)));
        }
        return suspended;
    }

    /** Each Export over {@code entity} {@link #suspend} reaches, suspended when {@code cause} names one; null: not. */
    private static List<Suspended> suspend(Connection c, EntityManifest entity, long caller,
                                           Function<ExportManifestStore.Row, String> cause) {
        List<Suspended> suspended = new ArrayList<>();
        for (ExportManifestStore.Row e : ExportManifestStore.over(c, entity.name(), ManifestOwner.of(caller))) {
            String why = cause.apply(e);
            if (why == null) continue;
            ExportManifestStore.suspendForUnit(c, e.tenantId(), e.name(), why);
            suspended.add(new Suspended(e.tenantId(), e.name(), e.scope(), why));
        }
        return suspended;
    }

    /**
     * {@link #moved(ExportManifestStore.Row, Map, Map, Vocabulary, Vocabulary)} of each Export: its filters on the
     * Entity's rows in {@code source}, the Entity's owner's units; its receivers' units in its tenant's, {@code own}.
     */
    private static Function<ExportManifestStore.Row, String> moved(Map<String, UnitRef> was, Map<String, UnitRef> now,
                                                                   Vocabulary source, Function<Long, Vocabulary> own) {
        return e -> moved(e, was, now, source, own.apply(ManifestOwner.of(e.tenantId())));
    }

    /**
     * Why {@code e} would deliver a number in another unit: the first column it delivers or filters on that moved from
     * {@code was} to {@code now} — but a column it delivers in its receiver's unit and still converts into it (#2508): its
     * file does not change. A filter's values are written in the column's unit, so a column filtered on is judged as
     * any. Null when none moved, or when its definition cannot be read — that runs nothing, its next run says why.
     * A filter names a unit of the Entity's rows, in {@code source}; a receiver's unit is its own, in {@code units}.
     */
    private static String moved(ExportManifestStore.Row e, Map<String, UnitRef> was, Map<String, UnitRef> now,
                                Vocabulary source, Vocabulary units) {
        ExportManifest m;
        try {
            m = PARSER.parse(e.yaml());
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
        Map<String, UnitRef> wasRead = ExportUnits.read(was, m, source);
        Map<String, UnitRef> nowRead = ExportUnits.read(now, m, source);
        for (ExportManifest.Column c : m.output()) {
            if (ExportUnits.converts(c, nowRead.get(c.name()), source, units)) continue;
            String cause = cause(c.name(), wasRead, nowRead);
            if (cause != null) return cause;
        }
        for (ExportManifest.Filter f : m.filter()) {   // every column filtered on, delivered converted or not
            String cause = cause(f.column(), wasRead, nowRead);
            if (cause != null) return cause;
        }
        return null;
    }

    /** That {@code column}'s unit moved from {@code was} to {@code now}, in words; null when it did not. */
    private static String cause(String column, Map<String, UnitRef> was, Map<String, UnitRef> now) {
        if (!UnitWarnings.moved(was.get(column), now.get(column))) return null;
        UnitRef to = now.get(column);
        return "the unit of " + column + " changed, from " + was.get(column).written() + " to "
            + (to == null ? "no unit" : to.written());
    }
}
