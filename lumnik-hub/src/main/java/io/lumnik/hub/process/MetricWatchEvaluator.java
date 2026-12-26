package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.OutboxKey;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.process.MetricDecisionEvidence.Citation;
import io.lumnik.hub.process.MetricProcessFit.Fit;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.MetricProcessFit.Unfit;
import io.lumnik.hub.process.ProcessManifestStore.Watching;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.process.watch.PublishedPoints;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.process.watch.WatchTransition;
import io.lumnik.hub.process.watch.WatchTransition.Action;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import io.lumnik.hub.process.watch.WatchTransition.Next;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Evaluates one Process watching a metric (#2212, spec §9), in one transaction: the watch's row lock serialises the
 * evaluations, baselines and re-applies of one watch, and the decisions commit with the observation they change, or
 * neither does. The publish lock is never taken: the generation and its points come from one statement's snapshot
 * ({@link PublishedPoints}). A Process that no longer fits the metric is suspended with its reason, never a failure.
 */
@ApplicationScoped
public class MetricWatchEvaluator {

    /** The changes handed to the store at a time. */
    static final int CHUNK = 1000;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessManifestStore store;
    @Inject MetricProcessFit fit;
    @Inject ObjectMapper json;

    /**
     * The consumer's and the recheck's evaluation, in a transaction of its own; it ends the recheck obligation it
     * answers. {@code NONE} without a write for a Process that is gone or disabled: its observations are kept, unread.
     * A manifest that cannot be read throws: the caller keeps it as this Process's failure.
     */
    public Action evaluate(long tenant, UUID process) {
        return evaluate(tenant, process, CHUNK);
    }

    /** {@link #evaluate(long, UUID)}, the changes written {@code chunk} at a time (a test makes a generation span several). */
    Action evaluate(long tenant, UUID process, int chunk) {
        Optional<Action> done;
        do {
            done = attempt(tenant, process, chunk);
        } while (done.isEmpty());   // each time, an apply on another metric committed while this one waited
        return done.get();
    }

    /**
     * One evaluation, or none, nothing written, when the Process was applied on another metric between the read that says
     * which one to hold and the watch's lock (#2761): the metric held would not be the one evaluated, and holding the
     * other one now would take it after the watch, the order a metric's apply does not.
     */
    private Optional<Action> attempt(long tenant, UUID process, int chunk) {
        return Jdbc.transaction(adminDs, "MetricWatchEvaluator.evaluate", (Jdbc.TxFunction<Optional<Action>>) c -> {
            // its metric before its watch: a decision is written in the scope the metric is in
            Optional<String> held = store.findWatching(c, tenant, process).map(seen -> seen.process().onMetric());
            held.ifPresent(metric -> MetricStore.hold(c, tenant, metric));
            // the lock first, the Process after: a re-apply or a disable committed while this waited is what it reads
            Optional<Watch> locked = ProcessWatchStore.lock(c, tenant, process);
            Optional<Watching> p = store.findWatching(c, tenant, process);
            // gone, disabled, or applied again on a table: nothing to evaluate, its observations kept or dropped by the door
            if (p.isEmpty() || !p.get().process().enabled() || p.get().process().onMetric() == null)
                return Optional.of(Action.NONE);
            if (!held.equals(Optional.of(p.get().process().onMetric()))) return Optional.empty();
            Fit f = fit.check(c, tenant, p.get().process());
            Watch w;
            if (locked.isPresent()) {
                w = locked.get();
            } else if (f instanceof Fits fits) {
                // written by the door; absent only if it never ran: start one (its insert holds the row to the commit)
                w = Watch.fresh(fits.fingerprint());
                ProcessWatchStore.save(c, tenant, process, w);
            } else {
                return Optional.of(Action.NONE);   // no watch to suspend
            }
            Action action = run(c, tenant, p.get(), f, w, chunk);
            ProcessWatchStore.rechecked(c, tenant, process);
            return Optional.of(action);
        });
    }

    /**
     * The door's baseline (spec §8), on the caller's transaction, the Process already written there. False when
     * {@code cause} is null and the stored watch compares with the Process as it now is: an identical re-apply keeps
     * every observation and evaluates nothing. Otherwise the watch starts again — fresh, or reset with {@code cause}
     * (null: the part that changed) — takes the available generation as its silent baseline, if there is one, and
     * writes the recheck obligation that covers a publish this snapshot did not see. The caller runs the recheck after
     * its commit.
     */
    public boolean reset(Connection c, long tenant, Watching p, Fits f, String cause) {
        WatchFingerprint current = f.fingerprint();
        Optional<Watch> existing = ProcessWatchStore.lock(c, tenant, p.id());
        String changed = existing.map(w -> current.change(w.fingerprint())).orElse(null);
        if (cause == null && existing.isPresent() && changed == null) return false;
        Watch start = existing.isEmpty() ? Watch.fresh(current) : Watch.reset(current, cause != null ? cause : changed);
        ProcessWatchStore.save(c, tenant, p.id(), start);
        run(c, tenant, p, f, start, CHUNK);
        ProcessWatchStore.requireRecheck(c, tenant, p.id());
        return true;
    }

    /**
     * An enable that finds the Process unfit (spec §12): what it saw before the disable is forgotten all the same — its
     * rows go, its watch starts again with {@code cause} and no generation evaluated — so that, once the metric fits
     * again, its first generation is a silent baseline, never a comparison with rows from before. The recheck that
     * follows the caller's commit suspends it with its reason.
     */
    public void forget(Connection c, long tenant, Watching p, String cause) {
        Optional<Watch> existing = ProcessWatchStore.lock(c, tenant, p.id());
        if (existing.isEmpty()) return;   // never observed: nothing to forget
        ProcessWatchStore.clear(c, tenant, p.id());
        ProcessWatchStore.save(c, tenant, p.id(), Watch.reset(existing.get().fingerprint(), cause));
        ProcessWatchStore.requireRecheck(c, tenant, p.id());
    }

    /**
     * The step on the available generation, its points folded into rows and decisions, then the watch written — only
     * when the step changed it: most evaluations of a publication are nothing for most Processes.
     */
    private Action run(Connection c, long tenant, Watching p, Fit f, Watch w, int chunk) {
        Next next = switch (f) {
            case Unfit u -> WatchTransition.step(w, u.reason(), null, w.fingerprint(), new LinkedHashMap<>(), null);
            case Fits fits -> {
                List<String> keys = MetricColumns.keys(fits.v());
                try (PublishedPoints points = PublishedPoints.open(c, tenant, fits.metric().name(),
                    fits.metric().definitionVersion())) {
                    Next step = WatchTransition.step(w, null, points.generation(), fits.fingerprint(),
                        fits.anchors(points), p.process().roll());
                    Changes changes = new Changes(c, tenant, p, fits, points, step.watch(), chunk);
                    switch (step.action()) {
                        case BASELINE -> {
                            ProcessWatchStore.clear(c, tenant, p.id());
                            WatchTransition.baseline(keys, fits.rule(), points, changes);
                        }
                        case COMPARE -> WatchTransition.compare(ProcessWatchStore.rows(c, tenant, p.id()),
                            w.lastGeneration(), keys, fits.rule(), points, changes);
                        case REARM -> {
                            // a new period: no row, every subject outside since the last generation, so each one
                            // inside now enters here, and one unknown now is bridged from it
                            ProcessWatchStore.clear(c, tenant, p.id());
                            WatchTransition.compare(new HashMap<>(), w.lastGeneration(), keys, fits.rule(), points,
                                changes);
                        }
                        case NONE -> { }
                    }
                    changes.flush();
                    yield step;
                }
            }
        };
        if (!next.watch().equals(w)) ProcessWatchStore.save(c, tenant, p.id(), next.watch());
        return next.action();
    }

    /**
     * What a generation changes, written as it comes: each decision at once (an entry, or a table's rise or decided
     * descent, #2301: about the metric's published view, keyed by its group and generation, citing its evidence), the
     * rows a chunk at a time.
     * {@code next} is the watch the step leads to: the period an entry is cited in (#2304) is the one this generation
     * stands in, a roll's included. The metric's citation is this evaluation's: built at its first decision that
     * unfolds a formula, then kept for the others.
     */
    private final class Changes implements Consumer<Change> {
        private final Connection c;
        private final long tenant;
        private final Watching p;
        private final Fits fits;
        private final PublishedPoints points;
        private final Watch next;
        private final Citation citation;
        private final String entity;
        private final int chunk;
        private final List<Change> pending = new ArrayList<>();

        Changes(Connection c, long tenant, Watching p, Fits fits, PublishedPoints points, Watch next, int chunk) {
            this.c = c;
            this.tenant = tenant;
            this.p = p;
            this.fits = fits;
            this.points = points;
            this.next = next;
            this.citation = MetricDecisionEvidence.citation(fits.v());
            this.entity = MetricCompiler.VIEW_PREFIX + fits.metric().name();
            this.chunk = chunk;
        }

        @Override
        public void accept(Change change) {
            if (change instanceof Change.Decide e) {
                long generation = points.generation().id();   // a decision comes from a comparison: one is available
                String dedup = ProcessConsumer.TARGET_PREFIX + p.process().name() + ":metric-gen:" + generation + ":"
                    + e.subject().digest();
                // a table speaks with the band it decides on (#2301); a when Process, its one band, as it always did
                BandTable table = fits.rule().table();
                BandTable.Band shown = BandDecision.shown(table, e.now());
                Map<String, Object> band = table.declared()
                    ? BandDecision.of(table, fits.rule().lines(), e.before(), e.now(), e.point()) : null;
                // the payload keeps the subject whole; the outbox's key columns hold it bounded
                ProcessConsumer.emit(json, c, tenant, p.process(), shown.message(), shown.fields(), band, e.point(),
                    entity, e.subject().canonical(), OutboxKey.bounded(dedup),
                    MetricDecisionEvidence.withHeldBy(MetricDecisionEvidence.of(fits, citation, p.process(), generation,
                        points.asOf(), points.computedAt(), points.coverageAsOf(), e, next.periodGeneration(),
                        next.periodStarted()), points.heldBy()));
            }
            pending.add(change);
            if (pending.size() >= chunk) flush();
        }

        void flush() {
            if (pending.isEmpty()) return;
            ProcessWatchStore.apply(c, tenant, p.id(), pending);
            pending.clear();
        }
    }
}
