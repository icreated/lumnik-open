package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.process.RowEntry.Step;
import io.lumnik.hub.process.RowWatchStore.Phase;
import io.lumnik.hub.process.RowWatchStore.Shared;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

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

    /** A subject held for a Process: the evaluation to decide once its row is read. */
    record Held(UUID process, Evaluation evaluation) {}

    /**
     * Evaluations of one event or one page (#2292), in the caller's transaction: each Process's phase and revision
     * resolved, the subjects of a baselining one parked, the others held, read once, and decided.
     */
    static void evaluate(Connection c, ObjectMapper json, long tenant, List<Evaluation> es, Rows rows)
            throws SQLException {
        List<Held> held = new ArrayList<>();
        // the watches shared in Process-name order, as a reset of a view's row Processes locks them: never in a circle
        Map<String, List<Evaluation>> byProcess = new TreeMap<>();
        for (Evaluation e : es) byProcess.computeIfAbsent(e.rule().process().name(), k -> new ArrayList<>()).add(e);
        for (List<Evaluation> ofOne : byProcess.values()) held.addAll(resolve(c, tenant, ofOne));
        decide(c, json, tenant, held, rows);
    }

    /** One Process's evaluations, its phase judged: none to decide when it parks them, is gone or is off. */
    private static List<Held> resolve(Connection c, long tenant, List<Evaluation> es) {
        String name = es.get(0).rule().process().name();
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
        return es.stream().map(e -> new Held(process, e.under(rule.get()))).toList();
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
     * The transitions themselves, the phases already judged: evaluations while observing, or a baseline's replay. Each
     * subject held, in {@code (digest, process)} order — one total order for every holder of several, so two never wait
     * on each other in a circle — then the rows read once, after the last hold, then each one decided.
     */
    static void decide(Connection c, ObjectMapper json, long tenant, List<Held> held, Rows rows) throws SQLException {
        // a digest is fixed-width hex: its text, then the process's, orders by (digest, process); a subject met twice
        // for one Process in a batch is held and decided once
        Map<String, Held> byOrder = new TreeMap<>();
        for (Held h : held) byOrder.putIfAbsent(h.evaluation().subject().digest() + ":" + h.process(), h);
        List<Held> ordered = List.copyOf(byOrder.values());
        if (ordered.isEmpty()) return;
        List<Optional<State>> before = new ArrayList<>();
        for (Held h : ordered) before.add(RowWatchStore.hold(c, tenant, h.process(), h.evaluation().subject()));
        Map<String, Map<String, Object>> now = rows.read(c, ordered.stream().map(h -> h.evaluation().subject())
            .distinct().toList());
        for (int i = 0; i < ordered.size(); i++) {
            Held h = ordered.get(i);
            Evaluation e = h.evaluation();
            Map<String, Object> content = now.get(e.subject().digest());
            Verdict verdict = content == null ? Verdict.FALSE : ProcessRuleEvaluator.verdict(content, e.rule().conds());
            Step step = RowEntry.step(before.get(i), verdict);
            if (!step.next().equals(before.get(i))) RowWatchStore.keep(c, tenant, h.process(), e.subject(), step.next());
            if (step.decide()) {
                ProcessConsumer.emit(json, c, tenant, e.rule().process(), content, e.entity(), e.key(content), e.dedupKey(),
                    MetricJoinEvidence.of(c, tenant, e.rule(), content));
            }
        }
    }
}
