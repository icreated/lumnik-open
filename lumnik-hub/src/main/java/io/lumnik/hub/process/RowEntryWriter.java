package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.Step;
import io.lumnik.hub.process.RowWatchStore.Phase;
import io.lumnik.hub.process.RowWatchStore.Shared;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteTable;

/**
 * One evaluation of a Process on rows on one subject (#2287), in the caller's transaction: the subject held, its row
 * read as it is then, its state and the decision written together, or neither. Read after the hold, so two
 * evaluations of one subject apply their verdicts in the order they read. While the Process's baseline runs, the
 * subject is parked instead — the baseline has not judged it yet, and the replay that ends the baseline evaluates it.
 */
final class RowEntryWriter {

    private static final Logger LOG = Logger.getLogger(RowEntryWriter.class);

    private RowEntryWriter() {}

    /**
     * What the held subjects' rows are now, read in one batch once every subject is held (#2292): by subject digest, a
     * row that is gone absent (outside). One shape per batch: one table, or one Entity's view.
     */
    @FunctionalInterface
    interface Rows {
        Map<String, Map<String, Object>> read(Connection c, List<RowSubject> subjects) throws SQLException;

        /**
         * The rows of {@code view} whose {@code column} equals {@code key}, at most {@code limit}, as the tenant reads them:
         * a decision's members (#2426), a parent's row (#2425). None by default.
         */
        default List<Map<String, Object>> rowsWhere(String view, String column, String key, int limit) {
            return List.of();
        }
    }

    /**
     * One subject to evaluate: {@code dedupKey} is the decision's one value per event, {@code canonical} the key's
     * fallback on an Entity, {@code hashColumn} where a table row's fallback is read (null on an Entity).
     */
    record Evaluation(ProcessConsumer.Rule rule, RowSubject subject, long eventId, String entity, String dedupKey,
                      String canonical, String hashColumn) {

        /** A table's row: its id the subject, its hash the key's fallback. A live event and a replay key it alike. */
        static Evaluation onRow(ProcessConsumer.Rule r, long id, long eventId, String table, String hashColumn) {
            return new Evaluation(r, RowSubject.ofRow(id), eventId, table,
                ProcessConsumer.tableDedupKey(r.process().name(), eventId), null, hashColumn);
        }

        /** A table's row in a deciding run (#2409): keyed on the run's event and the row, the run reading every row. */
        static Evaluation inRun(ProcessConsumer.Rule r, long id, long eventId, String table, String hashColumn) {
            return new Evaluation(r, RowSubject.ofRow(id), eventId, table,
                ProcessConsumer.runRowDedupKey(r.process().name(), eventId, id), null, hashColumn);
        }

        /** An Entity's fused row: its match key the subject, its canonical key the key's fallback. */
        static Evaluation onFused(ProcessConsumer.Rule r, FusedRowReader.FusedKey key, long eventId, String view) {
            String canonical = key.canonical();
            return new Evaluation(r, RowSubject.ofMatch(key.values()), eventId, view,
                ProcessConsumer.entityDedupKey(r.process().name(), eventId, canonical), canonical, null);
        }

        Evaluation under(ProcessConsumer.Rule current) {
            return new Evaluation(current, subject, eventId, entity, dedupKey, canonical, hashColumn);
        }

        String key(Map<String, Object> content) {
            String fallback = hashColumn == null ? canonical : Objects.toString(content.get(hashColumn), null);
            return ProcessConsumer.decisionKey(rule.process().emitKey(), content, fallback);
        }
    }

    /** A table's rows by their ids, as they are in the caller's transaction, the one that holds their subjects. */
    static Rows tableRows(String table, long tenant) {
        return (c, subjects) -> {
            Map<String, Map<String, Object>> out = new HashMap<>();
            if (subjects.isEmpty()) return out;
            Long[] ids = subjects.stream().map(s -> s.rowId().orElseThrow()).toArray(Long[]::new);
            Jdbc.query(c, "RowEntryWriter.tableRows", "SELECT * FROM " + quoteTable(table)
                + " WHERE tenant_id = ? AND id = ANY (?)", ps -> {
                    ps.setLong(1, tenant);
                    ps.setArray(2, c.createArrayOf("bigint", ids));
                }, rs -> {
                    Map<String, Object> row = SourceRows.toMap(rs);
                    out.put(RowSubject.ofRow(((Number) row.get("id")).longValue()).digest(), row);
                    return row;
                });
            return out;
        };
    }

    /**
     * A subject held for a Process: the evaluation to decide once its row is read, and the anchors its watch holds, read
     * in the holder's transaction with the phase (#2304) — a row out of step with them is neither kept nor decided.
     */
    record Held(UUID process, Evaluation evaluation, List<RowAnchor> anchors) {}

    /**
     * Evaluations of one event or one page (#2292), in the caller's transaction: each Process's phase and revision
     * resolved, the subjects of a baselining one parked, the others held, read once, and decided.
     */
    static void evaluate(Connection c, ObjectMapper json, Supplier<Instant> clock, long tenant, List<Evaluation> es,
                         Rows rows)
            throws SQLException {
        // before any watch: what the Processes read stays in their scopes until this commits (#2761)
        HeldScopes scopes = HeldScopes.of(c, tenant, es.stream().map(e -> e.rule().process()).toList());
        List<Held> held = new ArrayList<>();
        // the watches shared in Process-name order, as a reset of a view's row Processes locks them: never in a circle
        Map<String, List<Evaluation>> byProcess = new TreeMap<>();
        for (Evaluation e : es) byProcess.computeIfAbsent(e.rule().process().name(), k -> new ArrayList<>()).add(e);
        for (List<Evaluation> ofOne : byProcess.values()) held.addAll(resolve(c, tenant, ofOne, scopes));
        decide(c, json, clock, tenant, held, rows, scopes);
    }

    /** One Process's evaluations, its phase judged: none to decide when it parks them, is gone or is off. */
    private static List<Held> resolve(Connection c, long tenant, List<Evaluation> es, HeldScopes scopes) {
        String name = es.get(0).rule().process().name();
        if (leftItsScope(c, tenant, es.get(0).rule().process(), scopes)) return List.of();
        Optional<Shared> shared = RowWatchStore.shareByName(c, tenant, name);
        if (shared.isEmpty()) {
            heal(c, tenant, name, es);
            return List.of();
        }
        UUID process = shared.get().process();
        if (shared.get().watch().phase() == Phase.BASELINING) {
            for (Evaluation e : es) RowWatchStore.park(c, tenant, process, e.subject(), e.eventId());
            return List.of();
        }
        Optional<ProcessConsumer.Rule> rule = storedRule(c, tenant, process, es.get(0).rule(), shared.get().revision());
        if (rule.isEmpty()) return List.of();
        // the anchors of the read that judged the phase: the watch before a roll, or after it, never half of it
        List<RowAnchor> anchors = shared.get().watch().anchors();
        return es.stream().map(e -> new Held(process, e.under(rule.get()), anchors)).toList();
    }

    /**
     * The rule a held one decides under, the Process's stored revision being {@code revisionNow}: the held one when it is
     * that revision; else the stored one (a re-apply, an enable or a disable meanwhile — each one a new revision), none
     * when the Process is gone or off. What a live evaluation and a baseline's replay both ask (#2291).
     */
    static Optional<ProcessConsumer.Rule> storedRule(Connection c, long tenant, UUID process, ProcessConsumer.Rule held,
                                                     long revisionNow) {
        if (revisionNow == held.process().revision()) return Optional.of(held);
        return RowWatchStore.storedProcess(c, tenant, process).filter(ProcessManifestStore.StoredProcess::enabled)
            .map(ProcessConsumer.Rule::of);
    }

    /** The cause of a watch started again for a table that left its Process's scope. */
    static final String LEFT_ITS_SCOPE = "the table left the scope";

    /**
     * Whether the Process's scope no longer carries its table (#2729). Its watch starts again, once: what it kept of
     * its rows is stale from here on, and a row that left its condition and came back meanwhile would be read as never
     * having moved. The baseline is taken when the table is back ({@link RowWatchStore#ENABLED}), silent as an enable's.
     * A held rule older than the stored one is judged on the stored one: it may be applied in the new scope already.
     */
    private static boolean leftItsScope(Connection c, long tenant, ProcessManifestStore.StoredProcess held,
                                        HeldScopes scopes) {
        if (scopes.carries(c, tenant, held.scope(), held.onTable())) return false;
        Optional<UUID> process = RowWatchStore.keySharedRowProcessId(c, tenant, held.name());
        if (process.isEmpty()) return true;   // removed meanwhile, or now on a metric
        Optional<ProcessManifestStore.StoredProcess> now = RowWatchStore.storedProcess(c, tenant, process.get());
        if (now.isPresent() && scopes.carries(c, tenant, now.get().scope(), now.get().onTable())) return false;
        RowWatchStore.lock(c, tenant, process.get()).filter(w -> w.phase() == Phase.OBSERVING)
            .ifPresent(w -> RowWatchStore.reset(c, tenant, process.get(), w.fingerprint(), LEFT_ITS_SCOPE));
        return true;
    }

    /**
     * Those whose Process's scope still carries its table (#2729): asked here, where every decision of a row Process is
     * born, live, from the clock or from a baseline, and held since the transaction began ({@link HeldScopes}).
     */
    private static List<Held> stillInScope(Connection c, long tenant, List<Held> held, HeldScopes scopes) {
        return held.stream().filter(h -> {
            ProcessManifestStore.StoredProcess p = h.evaluation().rule().process();
            return scopes.carries(c, tenant, p.scope(), p.onTable());
        }).toList();
    }

    /**
     * A row Process without a watch (none after V121 and an apply, which write one; a hub of another version could leave
     * one): it starts a baseline now, the subject parked for it, rather than deciding on a guess or never again.
     */
    private static void heal(Connection c, long tenant, String name, List<Evaluation> es) {
        Optional<UUID> process = RowWatchStore.rowProcessId(c, tenant, name);
        if (process.isEmpty()) return;   // removed meanwhile, or now on a metric
        LOG.warnf("process '%s' had no row watch — it takes a baseline now", name);
        RowWatchStore.reset(c, tenant, process.get(), null, "the watch was missing");
        for (Evaluation e : es) RowWatchStore.park(c, tenant, process.get(), e.subject(), e.eventId());
    }

    /**
     * The transitions themselves, the phases already judged: evaluations while observing, or a baseline's replay or
     * deciding page. Each subject held, in {@code (digest, process)} order — one total order for every holder of
     * several, so two never wait on each other in a circle — then the rows read once, after the last hold, then each one
     * decided. A row that is gone is forgotten in silence (#2301): no current value is left to prove a descent, so its
     * return into a band is a rise from no band. A row out of step with its watch's anchors (#2304) is skipped, neither
     * kept nor decided — never parked, a flip would meet it again: only a publication whose step has not run yet, or
     * one moving back, puts a row there, and the run that step starts reads every row.
     *
     * <p>One gap stays, seconds wide: a generation ahead and then one back at the anchor held, both published before the
     * step of the first runs. Generations merge, so the step reads the second, finds nothing to roll and starts no run:
     * an evaluation skipped under the first is not done again, and its row's change waits for that row's next
     * evaluation.
     */
    static void decide(Connection c, ObjectMapper json, Supplier<Instant> clock, long tenant, List<Held> held, Rows rows,
                       HeldScopes scopes) throws SQLException {
        held = stillInScope(c, tenant, held, scopes);
        // a digest is fixed-width hex: its text, then the process's, orders by (digest, process); a subject met twice
        // for one Process in a batch is held and decided once
        Map<String, Held> byOrder = new TreeMap<>();
        for (Held h : held) byOrder.putIfAbsent(h.evaluation().subject().digest() + ":" + h.process(), h);
        List<Held> ordered = List.copyOf(byOrder.values());
        if (ordered.isEmpty()) return;
        List<Optional<Kept>> before = new ArrayList<>();
        for (Held h : ordered) before.add(RowWatchStore.hold(c, tenant, h.process(), h.evaluation().subject()));
        Map<String, Map<String, Object>> now = rows.read(c, ordered.stream().map(h -> h.evaluation().subject())
            .distinct().toList());
        // the clock a line reads (#2409): one instant for the batch, once its subjects are held and their rows read
        Instant at = clock.get();
        // each stored Entity, each citation and each windows text read once per batch
        DecideBatch batch = new DecideBatch(scopes);
        for (int i = 0; i < ordered.size(); i++) {
            Held h = ordered.get(i);
            Evaluation e = h.evaluation();
            Map<String, Object> content = now.get(e.subject().digest());
            if (outOfStep(h, content, batch.windows)) continue;
            if (content == null) {
                if (before.get(i).isPresent()) RowWatchStore.keep(c, tenant, h.process(), e.subject(), Optional.empty());
                continue;
            }
            ProcessConsumer.Rule rule = e.rule();
            // the lines judge each reading past its validity as unknown (#2419); the words and the evidence, the row
            Map<String, Object> judged = batch.validity(c, tenant, e.entity()).masked(content, at);
            RowEntry.Observed observed = rule.observe(judged, at);
            Step step = rule.step(before.get(i), observed, judged, at);
            // #2425: a parent in its condition for this row's key holds the decision — and the step: the row decides at
            // its next evaluation once the parent has left it
            if (step.decide() && ParentHold.holds(c, tenant, rule.process(), content, at, rows, batch)) continue;
            if (!step.next().equals(before.get(i))) RowWatchStore.keep(c, tenant, h.process(), e.subject(), step.next());
            if (step.decide()) {
                // a table speaks with the band it decides on; a when Process, its one band, as it always did
                BandTable table = rule.table();
                BandTable.Band shown = BandDecision.shown(table, observed);
                Map<String, Object> band = table.declared()
                    ? BandDecision.of(table, rule.lines(), before.get(i), observed, judged, at) : null;
                Set<String> cited = table.declared()
                    ? BandDecision.cited(table, rule.lines(), before.get(i), observed) : rule.columnsRead();
                Map<String, Object> evidence = RowEvidence.of(c, tenant, rule, cited, content, batch);
                DecisionMembers members = rule.process().members();
                if (members != null)
                    evidence.put(MemberEvidence.MEMBERS, MemberEvidence.of(c, tenant, rule.process().scope(), members, content, at, rows, batch));
                ProcessConsumer.emit(json, c, tenant, rule.process(), shown.message(), shown.fields(), band,
                    heldSince(content, before.get(i)), e.entity(), e.key(content), e.dedupKey(), evidence);
            }
        }
    }

    /**
     * The row a decision speaks with: as it is, or — the subject decided once its condition held (#2435) — with
     * {@code held_since}, the instant the hub first saw it inside, for the message to name.
     */
    static Map<String, Object> heldSince(Map<String, Object> content, Optional<Kept> before) {
        if (before.isEmpty() || before.get().since() == null) return content;
        Map<String, Object> with = new HashMap<>(content);
        with.put(ProcessConditionResolver.HELD_SINCE, Timestamp.from(before.get().since()));
        return with;
    }

    /**
     * Whether a held row is out of step with its watch (#2304), its windows as {@code windows} reads them. A Process
     * with no roll, a watch with no anchor, or a row gone (outside) pays nothing: no window is read.
     */
    private static boolean outOfStep(Held h, Map<String, Object> content, JoinedWindows.Memo windows) {
        Roll roll = h.evaluation().rule().process().roll();
        if (roll == null || h.anchors().isEmpty() || content == null) return false;
        return RowRoll.outOfStep(h.anchors(), RowAnchor.inRow(content, h.anchors(), windows), roll);
    }
}
