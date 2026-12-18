package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.entity.JoinedWindows.WindowRead;
import io.lumnik.hub.entity.WatcherRefusal;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.process.ProcessManifestStore.OfTenant;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.tenant.ManifestOwner;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * #2304: whether a row Process's {@code roll} fits what it reads of its Entity — required when it reads a window joined
 * from a periods entry, directly or through a formula, in its condition, its message or its fields; refused when it
 * reads none. One judgment for every door that can leave it unfit: the Process's apply, its enable, and the apply of
 * the Entity it reads, which judges every enabled row Process on its view against the definition it writes. It is
 * decided at those doors only: nothing is judged per row.
 */
public final class RowRollFit {

    private RowRollFit() {
    }

    /** Why a row Process's roll does not fit what it reads. */
    sealed interface Misfit {

        /** What the Process's own doors answer. */
        String sentence();
    }

    /** It reads {@code column}, joined from a metric its tenant cannot read: whether it is a window is unknown. */
    record Unreadable(String path, String column, String metric) implements Misfit {
        @Override
        public String sentence() {
            return MetricProcessFit.JOIN_UNREADABLE.formatted(path, column, metric);
        }
    }

    /** It reads {@code window} and declares no roll. */
    record Unrolled(WindowRead window) implements Misfit {
        @Override
        public String sentence() {
            return MetricProcessFit.ROLL_REQUIRED_JOINED.formatted(window.column(), window.entry(), window.metric());
        }
    }

    /** It declares a roll and reads no window. */
    record Idle() implements Misfit {
        @Override
        public String sentence() {
            return MetricProcessFit.ROLL_DOES_NOTHING;
        }
    }

    /** The windows a row Process reads, in the order it cites them, each once, and why its roll does not fit them. */
    record Fit(List<WindowRead> windows, Optional<Misfit> misfit) {}

    /**
     * The fit of a row Process declaring {@code roll} and reading {@code sources} of {@code entity} — null for a table,
     * which joins nothing — whose joined metrics its tenant reads as {@code joined} ({@link MetricJoinWatch#manifests}).
     * {@code sources} are the columns each part reads, under the path a refusal names
     * ({@link ProcessConsumer.Rule#readSources}).
     */
    static Fit of(Roll roll, EntityManifest entity, SequencedMap<String, List<String>> sources,
                  Map<String, MetricManifest> joined) {
        if (entity == null) return new Fit(List.of(), roll == null ? Optional.empty() : Optional.of(new Idle()));
        // fail closed where it matters: a column read whose metric is unknown may be a window
        Set<String> read = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> source : sources.entrySet()) {
            read.addAll(source.getValue());
            for (String column : entity.withFormulaOperands(source.getValue())) {
                Optional<String> metric = entity.metricOf(column).filter(name -> !joined.containsKey(name));
                if (metric.isPresent())
                    return new Fit(List.of(), Optional.of(new Unreadable(source.getKey(), column, metric.get())));
            }
        }
        List<WindowRead> windows = JoinedWindows.read(entity, read, joined);
        if (windows.isEmpty()) return new Fit(windows, roll == null ? Optional.empty() : Optional.of(new Idle()));
        return new Fit(windows, roll == null ? Optional.of(new Unrolled(windows.getFirst())) : Optional.empty());
    }

    /** The fit of {@code p}, as stored, over {@code entity}, whose joined metrics are read as {@code tenant} reads them. */
    static Fit of(Connection c, MetricStore store, long tenant, StoredProcess p, EntityManifest entity) {
        return of(p, entity, MetricJoinWatch.manifests(c, store, tenant, entity.metricJoins()));
    }

    private static Fit of(StoredProcess p, EntityManifest entity, Map<String, MetricManifest> joined) {
        return of(p.roll(), entity, ProcessConsumer.Rule.of(p).readSources(), joined);
    }

    /**
     * What an Entity's apply leaves of the roll of the enabled row Processes on its view: why its caller's tenant's
     * refuse it (empty: none does), and the Processes of other tenants it leaves unfit, which it disables
     * ({@link #disable}).
     */
    public record Judged(Optional<String> refusal, List<Elsewhere> elsewhere) {

        /** An apply that changes nothing a window is made of: nothing judged. */
        public static final Judged NONE = new Judged(Optional.empty(), List.of());
    }

    /**
     * A Process of another tenant — on a shared Entity, the hub's — that an Entity's apply leaves unfit: its tenant, its
     * name, its scope, the revision it was judged at, and why it is disabled.
     */
    public record Elsewhere(long tenant, String process, String scope, long revision, String reason) {}

    /** What a caller is told of its tenant's unfit Processes in scopes it does not hold: who may apply, nothing of them. */
    static final String UNSEEN = "must be applied by an integrator who holds every scope of its processes";

    /**
     * The roll of each enabled row Process on {@code entity}'s view, judged against {@code entity}, the definition the
     * apply writes, over the joined metrics as its own tenant reads them, on the apply's transaction, which holds the
     * definition exclusive: no Process door writes on it meanwhile. A disabled Process is not judged: its enable is.
     *
     * <p>An unfit Process of the caller's tenant refuses the apply. One the caller sees — in a scope it holds
     * ({@code callerScopes}, null: all; the rule the Process doors read it by) — is named, with the gesture. One in a
     * scope it does not hold is neither named nor counted, its name and existence not the caller's to read: the
     * refusal says once, in structure, that an integrator holding every scope of its Processes must apply it. Nothing
     * is ever disabled across scopes: that would be a write beyond the caller's.
     *
     * <p>Another tenant's — on a shared Entity, the only one another tenant reads, applied by the hub — never refuses
     * it: a tenant must not hold the hub's change of a shared definition. Left unfit, it is {@link Elsewhere}, disabled
     * by the apply, with the reason its tenant reads in its process list, and the answer says nothing of it. The
     * caller's scopes do not bound it: they are names in the caller's tenant, not in another's, and the hub changing a
     * shared definition acts across tenants (rulings 22, 25).
     */
    public static Judged judge(Connection c, MetricStore store, EntityManifest entity, long caller,
                               Set<String> callerScopes) {
        Map<Long, Map<String, MetricManifest>> joinedBy = new HashMap<>();
        return judgeEach(c, entity, caller, callerScopes, p -> of(p.process(), entity, joinedBy.computeIfAbsent(
                p.tenant(), tenant -> MetricJoinWatch.manifests(c, store, tenant, entity.metricJoins()))).misfit()
            .map(misfit -> new Unfit(clause(p.process().name(), misfit), disabledBecause(entity, misfit))),
            "entity " + entity.name() + " would leave the roll of a row process unfit", it -> " — disable " + it
            + ", apply the entity, apply " + it + " again with roll (or without it where it reads no column of a periods "
            + "entry), then enable it");
    }

    /** {@code entity}'s view, as a row Process names the table it watches. */
    static String viewOf(EntityManifest entity) {
        return EntityViewCompiler.VIEW_PREFIX + entity.name().toLowerCase(Locale.ROOT);
    }

    /** A Process an Entity's apply leaves unfit: the clause naming it to its own tenant, the reason another tenant reads. */
    record Unfit(String named, String reason) {}

    /**
     * The rule {@link #judge}, {@link RowColumnFit#judge} and {@link RowUnitFit#judge} share: each enabled row Process on
     * {@code entity}'s view, {@code unfit} asked of it on the apply's transaction. One of the caller's tenant refuses
     * the apply, named when the caller holds its scope ({@code callerScopes}, null: all), said once in structure when
     * not ({@code refused}, {@code gesture}); another tenant's — on a shared Entity, applied by the hub — never refuses
     * it: it is {@link Elsewhere}, disabled by the apply, with its reason.
     */
    static Judged judgeEach(Connection c, EntityManifest entity, long caller, Set<String> callerScopes,
                            Function<OfTenant, Optional<Unfit>> unfit, String refused, UnaryOperator<String> gesture) {
        List<String> named = new ArrayList<>();
        boolean unseen = false;
        List<Elsewhere> elsewhere = new ArrayList<>();
        for (OfTenant p : ProcessManifestStore.enabledOn(c, viewOf(entity), ManifestOwner.of(caller))) {
            Optional<Unfit> u = unfit.apply(p);
            if (u.isEmpty()) continue;
            if (p.tenant() != caller)
                elsewhere.add(new Elsewhere(p.tenant(), p.process().name(), p.process().scope(), p.process().revision(),
                    u.get().reason()));
            else if (callerScopes == null || callerScopes.contains(p.process().scope())) named.add(u.get().named());
            else unseen = true;
        }
        return new Judged(WatcherRefusal.of(UNSEEN, new WatcherRefusal.Kind(refused, named, unseen, gesture)), elsewhere);
    }

    /**
     * Disables each of {@code elsewhere}, in the apply that judged it, right after the judgment and before any reset
     * of the view's watches: each Process's row, then its watch, the order every Process door takes them in, so the
     * apply never holds a watch while it waits on a row a door holds (ruling 26). An apply that does not commit
     * disables nothing; a reset of the view's watches after this leaves a disabled one. Each in the order a reset of the
     * view's watches takes them (tenant, then name's bytes); its watch started again, so no baseline running on it
     * outlives the disable and clears the reason at its end; the reason written where {@code lm process list} reads it,
     * kept until the Process's enable starts it again.
     *
     * <p>Only as judged: the judgment read the rows without locking them, and a door that takes no lock on this Entity —
     * a delete, an apply moving the Process to another relation — may have committed since. One no longer at the
     * revision judged is another Process now, or none: skipped, nothing written.
     */
    public static List<Elsewhere> disable(Connection c, List<Elsewhere> elsewhere) {
        return disable(c, elsewhere, DISABLED);
    }

    /**
     * {@link #disable(Connection, List)}, the reset of each saying {@code cause} caused it. The ones it disabled, which
     * the door records in each one's tenant's trail once the apply commits.
     */
    static List<Elsewhere> disable(Connection c, List<Elsewhere> elsewhere, String cause) {
        List<Elsewhere> disabled = new ArrayList<>();
        for (Elsewhere e : elsewhere) {
            Optional<UUID> id = ProcessManifestStore.disableAsJudged(c, e.tenant(), e.process(), e.revision());
            if (id.isEmpty()) continue;
            disabled.add(e);
            String fingerprint = RowWatchStore.lock(c, e.tenant(), id.get()).map(RowWatchStore.Watch::fingerprint)
                .orElse(null);
            RowWatchStore.failed(c, e.tenant(), id.get(),
                RowWatchStore.reset(c, e.tenant(), id.get(), fingerprint, cause), e.reason());
        }
        return disabled;
    }

    /** What the reset of a Process an Entity's apply disables says caused it. */
    private static final String DISABLED = "an Entity's apply left its roll unfit";

    /** Why an apply of {@code entity} disabled a Process, and the gesture: the apply door's sentence, in structure. */
    private static String disabledBecause(EntityManifest entity, Misfit misfit) {
        return "an apply of entity " + entity.name() + " disabled it: " + misfit.sentence() + " — apply it again"
            + switch (misfit) {
                case Unrolled u -> " with roll";
                case Idle i -> " without roll";
                case Unreadable u -> "";
            } + ", then enable it";
    }

    /** One Process named, and why, in structure: an Entity's column, an entry, a metric — never a value. */
    private static String clause(String process, Misfit misfit) {
        return "process " + process + switch (misfit) {
            case Unrolled u -> " reads " + u.window().column() + ", joined from the periods entry " + u.window().entry()
                + " of " + u.window().metric() + ", without a roll";
            case Idle i -> " declares a roll and would read no column of a periods entry";
            case Unreadable u -> " reads " + u.column() + ", joined from the metric " + u.metric()
                + ", whose definition its tenant cannot read";
        };
    }
}
