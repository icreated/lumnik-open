package io.lumnik.hub.workflow;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.WatcherRefusal;
import io.lumnik.hub.process.RowColumnFit;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.workflow.WorkflowManifestStore.OfTenant;
import io.lumnik.hub.workflow.entry.EntryStore;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * #2288, #2300, #2316: a Workflow watches columns its Entity's rows hold. A status, key, order or due date the Entity
 * joins from a metric would move with a generation no document can name; a formula is computed when its row is read;
 * one the Entity's view does not return (#2412) is read by no sweep, while the Workflow says it is enabled. One judgment
 * for every door that can leave a Workflow so: its apply, its enable, and the apply of the Entity it watches.
 */
public final class WorkflowColumnFit {

    private WorkflowColumnFit() {
    }

    /** A column the Workflow watches that the Entity joins from {@code metric}, or computes as a formula (empty). */
    public record Misfit(String column, Optional<String> metric) {

        /**
         * What the Workflow's own doors answer, about {@code table}, the view of {@code entity}. {@code namesMetric}:
         * whether the reader may learn which metric it is.
         */
        public String sentence(String table, String entity, boolean namesMetric) {
            if (metric.isPresent())
                return "spec: '" + column + "' of " + table + " is joined from "
                    + (namesMetric ? "metric " + metric.get() : "a metric")
                    + ": a workflow does not watch a metric's columns yet — its new generation would move no document";
            return "spec: '" + column + "' of " + table + " is a formula of " + entity
                + ", computed when its row is read: a workflow does not watch a formula yet";
        }
    }

    /** A column the Workflow watches that the Entity's view would not return (#2412). */
    public record Gone(String column) {

        /** What the Workflow's own doors answer, about {@code table}, the Entity's view. */
        public String sentence(String table) {
            return "spec: '" + column + "' is not a column of " + table;
        }
    }

    /** The gesture after a {@link Gone} sentence, at the enable and in a disable's reason: either side may mend it. */
    public static final String GONE_GESTURE = " — apply it again on a column the entity's rows hold, or enable it once "
        + "the entity holds it again";

    /** The columns {@code m} watches: its status, key, order, due date, those it declares. */
    private static List<String> watched(WorkflowManifest m) {
        return Stream.of(m.column(), m.key(), m.order(), m.due() == null ? null : m.due().column())
            .filter(Objects::nonNull).toList();
    }

    /**
     * The first column {@code m} watches that is not one of {@code held}, the columns its Entity's view returns
     * ({@link EntityManifest#viewColumnSet}).
     */
    public static Optional<Gone> gone(WorkflowManifest m, Set<String> held) {
        return watched(m).stream().filter(column -> !held.contains(column)).findFirst().map(Gone::new);
    }

    /** The first column {@code m} watches — its status, key, order, due date — that {@code entity} does not hold. */
    public static Optional<Misfit> of(WorkflowManifest m, EntityManifest entity) {
        for (String column : watched(m)) {
            Optional<String> metric = entity.metricOf(column);
            if (metric.isPresent()) return Optional.of(new Misfit(column, metric));
            // #2300: a formula follows a joined column's limits
            if (entity.formulaOf(column).isPresent()) return Optional.of(new Misfit(column, Optional.empty()));
        }
        return Optional.empty();
    }

    /**
     * What an Entity's apply leaves of the enabled Workflows on its view: why its caller's tenant's refuse it (empty:
     * none does), and the Workflows of other tenants it leaves unfit, which it disables ({@link #disable}).
     */
    public record Judged(Optional<String> refusal, List<Elsewhere> elsewhere) {

        /** An apply that changes no joined column nor formula: nothing judged. */
        public static final Judged NONE = new Judged(Optional.empty(), List.of());
    }

    /**
     * A Workflow of another tenant an Entity's apply leaves unfit: its scope, as judged ({@code yaml}), and why it is
     * disabled.
     */
    public record Elsewhere(long tenant, String workflow, String scope, String yaml, String reason) {}

    /** What a caller is told of its tenant's unfit Workflows in scopes it does not hold: who may apply, nothing of them. */
    private static final String UNSEEN = "must be applied by an integrator who holds every scope of its workflows";

    /**
     * Each enabled Workflow on {@code entity}'s view, judged against {@code entity}, the definition the apply writes, on
     * the apply's transaction, which holds the definition exclusive. A disabled Workflow is not judged: its enable is.
     * The rule {@code RowRollFit#judge} follows for a row Process (#2304): one of the caller's tenant refuses the apply,
     * named when the caller holds its scope ({@code callerScopes}, null: all), said once in structure when not; another
     * tenant's — on a shared Entity, applied by the hub — never refuses it: it is {@link Elsewhere}, disabled by the apply.
     * A column the view would no longer return is judged first (#2412); one refusal names the Workflows of both kinds.
     */
    public static Judged judge(Connection c, EntityManifest entity, long caller, Set<String> callerScopes) {
        String view = EntityViewCompiler.VIEW_PREFIX + entity.name().toLowerCase(Locale.ROOT);
        Set<String> held = entity.viewColumnSet();
        List<String> named = new ArrayList<>();
        List<String> namedGone = new ArrayList<>();
        boolean unseen = false;
        boolean unseenGone = false;
        List<Elsewhere> elsewhere = new ArrayList<>();
        for (OfTenant w : WorkflowManifestStore.enabledOn(c, view, ManifestOwner.of(caller))) {
            String table = w.manifest().table();
            Optional<Gone> gone = gone(w.manifest(), held);
            Optional<Misfit> misfit = gone.isPresent() ? Optional.empty() : of(w.manifest(), entity);
            if (gone.isEmpty() && misfit.isEmpty()) continue;
            if (w.tenant() != caller)
                elsewhere.add(new Elsewhere(w.tenant(), w.manifest().name(), w.manifest().scope(), w.yaml(), "an apply of entity "
                    + entity.name() + " disabled it: " + gone.map(g -> g.sentence(table) + GONE_GESTURE).orElseGet(() ->
                        misfit.get().sentence(table, entity.name(), false)
                            + " — apply it again on a column the entity's rows hold, then enable it")));
            else if (callerScopes == null || callerScopes.contains(w.manifest().scope())) {
                if (gone.isPresent()) namedGone.add("workflow " + w.manifest().name() + " watches '" + gone.get().column() + "'");
                else named.add(clause(w.manifest().name(), misfit.get()));
            } else if (gone.isPresent()) unseenGone = true;
            else unseen = true;
        }
        return new Judged(WatcherRefusal.of(UNSEEN,
            new WatcherRefusal.Kind("entity " + entity.name() + " would not hold a column a workflow watches", namedGone,
                unseenGone, it -> " — keep the column in the entity, or disable or delete the workflow first"),
            new WatcherRefusal.Kind("entity " + entity.name() + " would make a column a workflow watches a figure "
                + "computed elsewhere", named, unseen, it -> " — a workflow does not watch a metric's columns or a "
                + "formula yet: keep the column as the entity's rows hold it, or disable or delete the workflow first")),
            elsewhere);
    }

    /**
     * Disables each of {@code elsewhere} in the apply that judged it, its entries suspended with the switch, as the
     * Workflow's own disable does, and the reason kept where its tenant lists it. Only as judged: one whose manifest
     * changed since, or that was disabled meanwhile, is left as it is. The ones it disabled, whose chunks the door clears
     * once the apply commits and records in each one's tenant's trail.
     */
    public static List<Elsewhere> disable(Connection c, List<Elsewhere> elsewhere) {
        List<Elsewhere> disabled = new ArrayList<>();
        for (Elsewhere e : elsewhere) {
            if (!WorkflowManifestStore.disableAsJudged(c, e.tenant(), e.workflow(), e.yaml(), e.reason())) continue;
            EntryStore.suspendWorkflow(c, e.tenant(), e.workflow(), e.reason());
            disabled.add(e);
        }
        return disabled;
    }

    /** #2746: {@link RowColumnFit#viewGone}, for the enabled Workflows on the view of a deleted {@code entity}. */
    public static List<Elsewhere> viewGone(Connection c, String entity, long tenant) {
        String view = EntityViewCompiler.VIEW_PREFIX + entity.toLowerCase(Locale.ROOT);
        return disable(c, WorkflowManifestStore.namedOn(c, view, ManifestOwner.of(tenant)).stream()
            .map(w -> new Elsewhere(w.tenant(), w.name(), w.scope(), w.yaml(),
                "entity " + entity + " was deleted" + RowColumnFit.VIEW_GONE_GESTURE)).toList());
    }

    /** One Workflow named, and the column, in structure: never a value. */
    private static String clause(String workflow, Misfit misfit) {
        return "workflow " + workflow + " watches '" + misfit.column() + "', which it would "
            + misfit.metric().map(metric -> "join from metric " + metric).orElse("compute as a formula");
    }
}
