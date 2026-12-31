package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.view.ClockOperand;
import io.lumnik.hub.event.DeadLetterReplayer;
import io.lumnik.hub.event.DecisionOutbox;
import io.lumnik.hub.event.DecisionOutbox.Decision;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.OutboxKey;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.event.consumer.BatchProcessor;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.view.ViewFilter;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteTable;
import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Outbox consumer "process" — the kind:Process notify rung (É2 §9 rung 2). Sweeps
 * data.row.changed, evaluates each enabled process's when-conditions against the row content
 * (fetched by the table's hash column: _row_hash, or row_hash in a hybrid table), and emits the
 * declared decision.* event into the same outbox when the row ENTERS them (#2287, {@link RowEntryWriter}).
 * dedup_key = process:&lt;name&gt;:&lt;triggering event id&gt; makes a cursor rewind replay-safe (the V24
 * partial unique index). Per-process fail-closed: a broken process logs and never blocks the
 * cursor (the É2 no-head-of-line rule).
 */
@ApplicationScoped
public class ProcessConsumer implements DeadLetterReplayer {

    static final String CONSUMER_NAME = "process";
    /** A dead letter of one Process, and the source of its decisions: {@code process:<name>}. */
    public static final String TARGET_PREFIX = "process:";
    /**
     * The dead letter of the processes on an Entity over the event's table, which could not be looked up (#2633): replayed,
     * those alone are evaluated, the table's own having decided.
     */
    static final String ENTITIES_TARGET = "entities";
    /** A table's own row id: a raw table's and a hybrid's primary key, the subject of a Process on it (#2287). */
    private static final String ROW_ID = "id";
    private static final Logger LOG = Logger.getLogger(ProcessConsumer.class);

    @Inject OutboxSweeper sweeper;
    @Inject ProcessManifestStore store;
    @Inject ObjectMapper json;
    @Inject ProcessClock clock;
    @Inject DynamicTableRegistry tables;
    @Inject EntityProcessTargets entityTargets;
    @Inject FusedRowReader fused;
    @Inject LookupFanOut fanOut;
    @Inject EventDeadLetters deadLetters;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Scheduled(every = "5s", concurrentExecution = SKIP)
    void tick() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER_NAME, 100, this::batchProcessor));
    }

    /** One tenant's table — what a batch looks its processes up by. */
    private record TableOf(long tenantId, String table) {}

    /**
     * A process with its {@code when} or its bands parsed, and its table built: both are done when the process is
     * loaded, not once per row. {@code table} is the declared one, or a {@code when} as its one-band case;
     * {@code lines} are each band's parsed lines, in the table's order.
     *
     * <p>{@code conds} is every line of every band, flattened — for readers that judge one line at a time
     * ({@link AbsentReplay}, the columns read). Never evaluate it as one condition: a table is not the AND of its
     * bands.
     */
    public record Rule(ProcessManifestStore.StoredProcess process, List<ViewFilter> conds, List<List<ViewFilter>> lines,
                       BandTable table) {

        public static Rule of(ProcessManifestStore.StoredProcess p) {
            List<List<ViewFilter>> lines = new ArrayList<>();
            for (BandTable.Band band : p.table().bands()) {
                List<ViewFilter> parsed = new ArrayList<>();
                for (String w : band.when()) parsed.add(ViewFilter.parseProcessCondition(w));
                lines.add(parsed);
            }
            return of(p, lines);
        }

        /** {@code p}'s rule from its bands' lines, already parsed in the table's order: {@code conds} is their union. */
        public static Rule of(ProcessManifestStore.StoredProcess p, List<List<ViewFilter>> lines) {
            List<ViewFilter> conds = new ArrayList<>();
            lines.forEach(conds::addAll);
            return new Rule(p, List.copyOf(conds), List.copyOf(lines), p.table());
        }

        /**
         * The rank the row observes, and the bands' verdicts up to the first that is not {@code FALSE}: all a rank
         * reads. On no band (every one {@code FALSE}) the list is whole.
         */
        public RowEntry.Observed observe(Map<String, Object> row) {
            return observe(row, null);
        }

        /** {@link #observe(Map)} at {@code now}, the instant a line reading the clock compares with (#2409). */
        public RowEntry.Observed observe(Map<String, Object> row, Instant now) {
            List<ProcessRuleEvaluator.Verdict> membership = new ArrayList<>(lines.size());
            for (int i = 0; i < lines.size(); i++) {
                ProcessRuleEvaluator.Verdict v = ProcessRuleEvaluator.verdict(row, lines.get(i), now);
                membership.add(v);
                if (v != ProcessRuleEvaluator.Verdict.FALSE) break;
            }
            return new RowEntry.Observed(BandTable.rank(membership), membership);
        }

        /**
         * The columns each part reads, under the path of the manifest that cites it: a {@code when} Process's three
         * parts, a table's lines, message and fields per band, then the default's message and fields.
         */
        SequencedMap<String, List<String>> readSources() {
            if (!table.declared()) {
                SequencedMap<String, List<String>> sources =
                    MetricJoinEvidence.readSources(conds, process.emitMessage(), process.emitFields());
                ClockOperand hold = hold();
                if (hold == null) return sources;
                // #2435: {held_since} is the Process's own word, not a column; a duration in a column is a column read
                SequencedMap<String, List<String>> held = new LinkedHashMap<>(sources);
                held.computeIfPresent("spec.emit.message", (k, v) ->
                    v.stream().filter(c -> !c.equals(ProcessConditionResolver.HELD_SINCE)).toList());
                if (hold.column() != null) held.put("spec.hold", List.of(hold.column()));
                return held;
            }
            SequencedMap<String, List<String>> sources = new LinkedHashMap<>();
            List<BandTable.Band> declared = table.bands();
            for (int i = 0; i < declared.size(); i++) {
                String at = "spec.bands[" + i + "].";
                sources.put(at + "when", WatchFingerprint.columnsRead(lines.get(i)));
                sources.put(at + "message", MessageTemplate.placeholders(declared.get(i).message()));
                sources.put(at + "fields", declared.get(i).fields());
            }
            BandTable.Band none = table.otherwise();
            sources.put("spec.default.message", MessageTemplate.placeholders(none.message()));
            sources.put("spec.default.fields", none.fields());
            return sources;
        }

        /**
         * Whether time passing can move the Process with no row changing: a line reads the clock (#2409), the Process
         * holds its condition for a duration (#2435), or another holds its decisions (#2425) — a row held while its parent
         * was in its condition decides once the parent has left it, its own row unchanged.
         */
        public boolean readsClock() {
            return process.hold() != null || process.heldBy() != null || readsClockInALine();
        }

        /** Whether a line reads the clock (#2409), a hold aside. */
        public boolean readsClockInALine() {
            return conds.stream().anyMatch(f -> f.clock() != null);
        }

        /** How long the {@code when} must hold before it decides (#2435); null when the Process declares none. */
        public ClockOperand hold() {
            return process.hold() == null ? null : ClockOperand.ago(process.hold());
        }

        /**
         * The step of a subject that kept {@code before}, {@code row} observing {@code observed} at {@code at}: the plain
         * step, or with {@code spec.hold} the held one (#2435) — inside since {@code at} minus the duration, read from
         * {@code row} only for a subject holding and inside: a duration whose column is empty, or holds zero or less
         * ({@code hold: 0m} is refused, #2445 review), cannot be counted, and breaks the hold; nowhere else does it
         * matter. A subject still holding under a Process that no longer holds one (a re-apply resets the watch, #2435)
         * is in no band: the plain step reads it so.
         */
        public RowEntry.Step step(Optional<RowEntry.Kept> before, RowEntry.Observed observed, Map<String, Object> row,
                                  Instant at) {
            ClockOperand hold = hold();
            if (hold == null) return RowEntry.step(before, observed, table);
            return RowEntry.step(before, observed, table, at, () -> {
                Instant by = ProcessRuleEvaluator.bound(hold, row, at);
                return by != null && by.isBefore(at) ? by : null;
            });
        }

        /** Every column the Process reads. */
        public Set<String> columnsRead() {
            Set<String> read = new LinkedHashSet<>();
            readSources().values().forEach(read::addAll);
            return read;
        }
    }

    /**
     * The processes on one Entity that fuses the changed table (#1833): the Entity's view, the match key of the
     * changed source row as that source spells it, and the rules to evaluate on the fused row it belongs to.
     */
    private record EntityListening(FusedRowReader.FusedView view, List<String> keyExprs, List<Rule> rules) {}

    /**
     * The processes on one Entity that JOINS the changed table (#1834): the reaches the changed lookup row has on the
     * Entity (one per join and source that read it), and the rules whose work is to be queued.
     */
    record LookupListening(List<LookupReach> reaches, List<Rule> rules) {}

    /**
     * What listens on a table: the processes on it, those on an Entity fusing or joining it, and its hash column — and what
     * could not be resolved (#2633), by the dead letter each event of the table keeps for it: {@link #ENTITIES_TARGET} when
     * the Entities listening could not be looked up, {@code process:<name>} for each process of an Entity that could not be
     * set up.
     */
    private record Listening(List<Rule> rules, List<EntityListening> entities, List<LookupListening> lookups,
                             String hashColumn, Map<String, RuntimeException> unresolved) {
        boolean none() { return rules.isEmpty() && entities.isEmpty() && lookups.isEmpty(); }

        /** Every process that listens, by name. */
        Set<String> names() {
            return Stream.of(rules.stream(), entities.stream().flatMap(e -> e.rules().stream()),
                    lookups.stream().flatMap(l -> l.rules().stream())).flatMap(r -> r)
                .map(r -> r.process().name()).collect(Collectors.toSet());
        }

        /**
         * What listens, narrowed to the process {@code name} (a replay redoes one Process): what could not be resolved about
         * it — the Entity look-up too, unless {@code name} is one of the table's own.
         */
        Listening narrowedTo(String name) {
            Map<String, RuntimeException> still = new LinkedHashMap<>(unresolved);
            still.keySet().retainAll(named(rules, name).isEmpty() ? List.of(ENTITIES_TARGET, TARGET_PREFIX + name)
                : List.of(TARGET_PREFIX + name));
            return new Listening(named(rules, name),
                entities.stream().map(e -> new EntityListening(e.view(), e.keyExprs(), named(e.rules(), name)))
                    .filter(e -> !e.rules().isEmpty()).toList(),
                lookups.stream().map(l -> new LookupListening(l.reaches(), named(l.rules(), name)))
                    .filter(l -> !l.rules().isEmpty()).toList(),
                hashColumn, still);
        }

        /** What listens through an Entity, the table's own processes left out. */
        Listening overEntities() {
            return new Listening(List.of(), entities, lookups, hashColumn, unresolved);
        }

        private static List<Rule> named(List<Rule> rules, String name) {
            return rules.stream().filter(r -> r.process().name().equals(name)).toList();
        }
    }

    /**
     * The processor of one outbox batch. The processes on a tenant's table are read (and their
     * YAML parsed) at its first event in the batch and reused for the rest of it, never for the
     * next one: a process applied, disabled or deleted is seen from the next batch on, so at most
     * the rest of the current batch is late. The table's hash column is asked of the registry the
     * same way, once per batch, and only for a table some process listens on. What could not be
     * resolved is not reused: the table's next event asks again, so a passing failure costs the
     * letter of one event, not of the rest of the batch (#2633).
     */
    public BatchProcessor batchProcessor() {
        Map<TableOf, Listening> listeningOn = new HashMap<>();
        return new BatchProcessor() {
            @Override
            public boolean waitsForAPausedTenant() {
                return true;
            }

            @Override
            public boolean wants(EventOutboxRow row) {
                return heard(row);
            }

            @Override
            public void accept(EventOutboxRow row) {
                process(row, listeningOn);
            }
        };
    }

    private Listening listening(TableOf t) {
        List<Rule> rules = rulesOf(store.findEnabledFor(t.tenantId(), t.table()));
        Map<String, RuntimeException> unresolved = new LinkedHashMap<>();
        List<EntityListening> entities = entitiesOf(t, unresolved);
        List<LookupListening> lookups = lookupsOf(t, unresolved);
        Listening listening = new Listening(rules, entities, lookups, null, unresolved);
        return listening.none() ? listening
            : new Listening(rules, entities, lookups, tables.rowHashColumn(t.tenantId(), t.table()), unresolved);
    }

    /** The processes on the Entities that fuse {@code t}: per Entity, its view, the match key of {@code t}'s rows, and the rules. */
    private List<EntityListening> entitiesOf(TableOf t, Map<String, RuntimeException> unresolved) {
        return perEntity(t, () -> entityTargets.observing(t.tenantId(), t.table()), unresolved, (targets, rules) -> {
            EntityManifest m = targets.get(0).entity();
            EntityViewCompiler.Sources catalog = fused.catalog(m);
            String bare = m.sources().stream().filter(src -> t.table().equals(src.fqn())).findFirst().orElseThrow().table();
            return Optional.of(new EntityListening(
                new FusedRowReader.FusedView(targets.get(0).process().onTable(), m.match(),
                    EntityViewCompiler.matchColumnTypes(m, catalog)),
                EntityViewCompiler.matchKeyExpressions(m, catalog, bare), rules));
        });
    }

    /** The processes whose Entity joins {@code t}: per Entity, its reaches through that table and the rules to queue. */
    private List<LookupListening> lookupsOf(TableOf t, Map<String, RuntimeException> unresolved) {
        return perEntity(t, () -> entityTargets.joining(t.tenantId(), t.table()), unresolved, (targets, rules) -> {
            EntityManifest m = targets.get(0).entity();
            EntityViewCompiler.Sources catalog = fused.catalog(m);
            List<LookupReach> reaches = Stream.concat(LookupReach.of(m, catalog).stream(),
                    LookupReach.throughEntities(m, catalog, view -> joined(t.tenantId(), view, t.table())).stream())
                .filter(r -> t.table().equals(r.lookupTable())).toList();
            return reaches.isEmpty() ? Optional.empty() : Optional.of(new LookupListening(reaches, rules));
        });
    }

    /**
     * The Entity targets {@code read} answers, each Entity set up by {@code setUp} with its processes' rules. What cannot be
     * resolved goes to {@code unresolved}, never out: the sweeper moves its cursor past an event whatever this throws, so a
     * throw would cost the event to every process of the table, the ordinary ones too (#1844); nor is it "none listens",
     * which no later batch would evaluate again (#2633).
     */
    private <L> List<L> perEntity(TableOf t, Supplier<List<EntityProcessTargets.Target>> read,
                                  Map<String, RuntimeException> unresolved,
                                  BiFunction<List<EntityProcessTargets.Target>, List<Rule>, Optional<L>> setUp) {
        if (unresolved.containsKey(ENTITIES_TARGET)) return List.of();   // the other read reads the same: it failed already
        Map<String, List<EntityProcessTargets.Target>> byEntity = new LinkedHashMap<>();
        try {
            for (EntityProcessTargets.Target target : read.get())
                byEntity.computeIfAbsent(target.entity().name(), k -> new ArrayList<>()).add(target);
        } catch (RuntimeException e) {
            LOG.errorf("the processes on an Entity over %s cannot be looked up (%s) — the event is kept as a dead letter",
                t.table(), e.getClass().getSimpleName());
            LOG.debug("Entity look-up failure", e);
            unresolved.put(ENTITIES_TARGET, e);
            return List.of();
        }
        List<L> out = new ArrayList<>();
        for (List<EntityProcessTargets.Target> targets : byEntity.values()) {
            List<Rule> rules = rulesOf(targets.stream().map(EntityProcessTargets.Target::process).toList());
            if (rules.isEmpty()) continue;
            try {
                setUp.apply(targets, rules).ifPresent(out::add);
            } catch (RuntimeException e) {
                LOG.errorf("the processes on Entity '%s' over %s cannot be set up (%s) — the event is kept as a dead letter"
                    + " of each", targets.get(0).entity().name(), t.table(), e.getClass().getSimpleName());
                LOG.debug("Entity set-up failure", e);
                for (Rule r : rules) unresolved.putIfAbsent(target(r), e);
            }
        }
        return out;
    }

    /**
     * The other Entity behind a joined view, as {@code tenant} reads it, with its sources' catalog (#2438) — when it fuses
     * {@code table}, the changed one: its catalog is read for that alone.
     */
    private Optional<LookupReach.Joined> joined(long tenant, String view, String table) {
        return Optional.ofNullable(entityTargets.joinedEntity(tenant, view)).filter(other -> EntityProcessTargets.fuses(other, table))
            .map(other -> new LookupReach.Joined(other, fused.catalog(other)));
    }

    /** Fail-closed per process: one whose {@code when} cannot be read is left out, never the others with it. */
    private static List<Rule> rulesOf(List<ProcessManifestStore.StoredProcess> procs) {
        List<Rule> out = new ArrayList<>();
        for (ProcessManifestStore.StoredProcess p : procs) {
            try {
                out.add(Rule.of(p));
            } catch (RuntimeException e) {
                LOG.errorf(e, "process '%s' has a when: that cannot be read — skipped", p.name());
            }
        }
        return out;
    }

    /** A row changed, or left its table (#2837): the two events a process is evaluated on. */
    private static boolean heard(EventOutboxRow row) {
        return RowEventGate.DATA_ROW_CHANGED.equals(row.getEventType()) || RowEventGate.ROW_LEFT.equals(row.getEventType());
    }

    private void process(EventOutboxRow row, Map<TableOf, Listening> listeningOn) {
        if (!heard(row)) return;
        TableOf t = new TableOf(row.getTenantId(), row.getEntity());
        Listening on = listeningOn.computeIfAbsent(t, this::listening);
        if (!on.unresolved().isEmpty()) listeningOn.remove(t);
        evaluate(row, on, toOutbox);
        on.unresolved().forEach((target, e) -> deadLetters.record(CONSUMER_NAME, row.getId(), target, e));
    }

    /**
     * @param sink {@link #toOutbox} swallows a process's failure into a dead letter; any other sink lets the first one
     *             through, once every part has run
     */
    private void evaluate(EventOutboxRow row, Listening listening, DecisionSink sink) {
        // a row that left is no row of its table's own processes: RowSubjectSweep forgets it, and it counts as outside
        boolean left = RowEventGate.ROW_LEFT.equals(row.getEventType());
        Listening on = left ? listening.overEntities() : listening;
        if (on.none()) return;

        Long rowId = SourceRows.HYBRID_HASH.equals(on.hashColumn()) ? rowIdOf(row) : null;
        if (SourceRows.HYBRID_HASH.equals(on.hashColumn()) && rowId == null && !left) {
            LOG.debugf("process consumer: event %d on %s carries no row_id — skipped", row.getId(), row.getEntity());
            return;
        }
        FirstFailure failures = new FirstFailure();
        if (!on.rules().isEmpty()) failures.run(() -> onTable(row, on, rowId, sink));
        for (EntityListening e : on.entities()) failures.run(() -> onEntity(row, on, rowId, e, sink));
        for (LookupListening l : on.lookups()) failures.run(() -> onLookup(row, on.hashColumn(), rowId, l, sink));
        failures.rethrow();
    }

    /**
     * The failures of an event's independent parts — the table's own processes, each Entity fusing it, each process queued
     * for one joining it: a part still runs after another failed, and the first failure comes out once all have run, the
     * others suppressed in it. A replay then keeps its letter open without holding back what it can do (#2637 review).
     * An interrupted thread stops at once.
     */
    private static final class FirstFailure {
        private RuntimeException first;

        void run(Runnable part) {
            try {
                part.run();
            } catch (RuntimeException e) {
                keep(e);
            }
        }

        void keep(RuntimeException e) {
            if (first == null) first = e;
            else if (e != first) first.addSuppressed(e);
            if (Thread.currentThread().isInterrupted()) throw first;
        }

        void rethrow() {
            if (first != null) throw first;
        }
    }

    /** What a dead letter names when one Process failed on the event: replayed, only that Process is evaluated. */
    private static String target(Rule r) {
        return TARGET_PREFIX + r.process().name();
    }

    /** A process that failed on an event: said, and kept as a dead letter of its own. */
    private void failedOn(Rule r, long eventId, RuntimeException e) {
        LOG.errorf(e, "process '%s' failed on event %d — kept as a dead letter", r.process().name(), eventId);
        deadLetters.record(CONSUMER_NAME, eventId, target(r), e);
    }

    @Override
    public String consumer() {
        return CONSUMER_NAME;
    }

    /**
     * Redoes the event for the Process the letter names, those on an Entity for {@link #ENTITIES_TARGET}, or all of them
     * when it names none (decisions dedup). A failure is the replay's: it comes out to the caller, who answers it and
     * leaves the letter open, and nothing left to listen is one too — a replay that did nothing must not close the letter.
     * Two exceptions: what resolves is decided before what does not comes out, and an Entity look-up that answers now
     * that none listens has nothing left to redo.
     */
    @Override
    public void replay(EventOutboxRow event, String targetKey) {
        if (!heard(event)) return;
        Listening on = listening(new TableOf(event.getTenantId(), event.getEntity()));
        String name = targetKey.startsWith(TARGET_PREFIX) ? targetKey.substring(TARGET_PREFIX.length()) : null;
        if (name != null) on = on.narrowedTo(name);
        else if (ENTITIES_TARGET.equals(targetKey)) on = on.overEntities();
        if (on.none() && on.unresolved().isEmpty()) {
            if (ENTITIES_TARGET.equals(targetKey)) return;
            throw new IllegalStateException(name == null ? "no process listens on the event any more"
                : "process '" + name + "' no longer listens on the event");
        }
        evaluate(event, on, replayOutbox);
        store.outOfScope(event.getTenantId()).stream().filter(on.names()::contains).findFirst().ifPresent(left -> {
            throw new IllegalStateException("process '" + left + "' decides nothing: its table is not in its scope");   // #2729
        });
        if (!on.unresolved().isEmpty()) throw on.unresolved().values().iterator().next();
    }

    private void onTable(EventOutboxRow row, Listening on, Long rowId, DecisionSink sink) {
        Optional<Long> id = rowIdOf(row.getEntity(), row.getTenantId(), on.hashColumn(), rowId, row.getEntityKey());
        if (id.isEmpty()) {
            LOG.debugf("process consumer: row %s no longer in %s — skipped", row.getEntityKey(), row.getEntity());
            return;
        }
        // the event's version names the row; its rules read it once, their subjects held (#2287, #2292)
        List<RowEntryWriter.Evaluation> es = on.rules().stream().map(r -> RowEntryWriter.Evaluation.onRow(r, id.get(),
            row.getId(), row.getEntity(), on.hashColumn())).toList();
        enter(sink, row.getTenantId(), es,
            fused.withMembers(RowEntryWriter.tableRows(row.getEntity(), row.getTenantId()), row.getTenantId()));
    }

    /**
     * A source row changed: evaluate the fused row it belongs to, read by each evaluation once its subject is held; the
     * fused row decides when it enters the rule (#2287): a change that keeps it inside decides nothing.
     */
    private void onEntity(EventOutboxRow row, Listening on, Long rowId, EntityListening e, DecisionSink sink) {
        String view = e.view().view();
        try {
            Optional<FusedRowReader.FusedKey> key = fused.key(row, e.keyExprs(), on.hashColumn(), rowId);
            if (key.isEmpty()) {
                LOG.debugf("process consumer: row %s of %s belongs to no row of %s — skipped", row.getEntityKey(), row.getEntity(), view);
                return;
            }
            decideOnFused(sink, row.getTenantId(), row.getId(), e.rules(), e.view(), List.of(key.get()));
        } catch (RuntimeException ex) {
            if (!(sink instanceof DecisionSink.Drain)) throw ex;
            for (Rule r : e.rules()) failedOn(r, row.getId(), ex);
        }
    }

    /**
     * A lookup row changed: queue the fan-out over the fused rows it reaches (#1834), one work row per (process, event,
     * reach), and return — the cursor advances at once. The rows are evaluated by {@link LookupFanOut}, a page at a time:
     * a fan-out of 100,000 rows inside the event would hold this consumer's cursor, and its connection, for all of it.
     * A lookup row without a key reaches nothing; one that is gone is out of contract (the view fuses what exists).
     */
    void onLookup(EventOutboxRow row, String hashColumn, Long rowId, LookupListening l, DecisionSink sink) {
        // The sweeper moves its cursor past an event whatever this throws, so nothing here may count on a retry:
        // LookupFanOut.enqueue retries by itself, and a process it gives up on leaves a letter of its own while the
        // others are still queued. During a replay the others are queued too, and the first failure goes out after.
        FirstFailure failures = new FirstFailure();
        for (LookupReach reach : l.reaches()) {
            Optional<FusedRowReader.FusedKey> key;
            try {
                key = fused.key(row, List.of(reach.toKey()), hashColumn, rowId);
            } catch (RuntimeException e) {
                if (sink instanceof DecisionSink.Drain) {
                    for (Rule r : l.rules()) failedOn(r, row.getId(), e);
                } else {
                    failures.keep(e);
                }
                continue;
            }
            if (key.isEmpty()) {
                LOG.debugf("process consumer: lookup row %s of %s has no key — it reaches nothing", row.getEntityKey(), row.getEntity());
                continue;
            }
            for (Rule r : l.rules()) {
                try {
                    fanOut.enqueue(row.getTenantId(), r.process().name(), row.getId(), reach.target(), key.get().values().get(0));
                } catch (RuntimeException e) {
                    if (sink instanceof DecisionSink.Drain) failedOn(r, row.getId(), e);
                    else failures.keep(e);
                }
            }
        }
        failures.rethrow();
    }

    /**
     * Where a row evaluation runs and what its failure does (#2287): the outbox drain's evaluation in a transaction of
     * its own, its failure that Process's dead letter; a dead letter's replay the same, its failure coming out; a
     * fan-out page's on the page's transaction, its failure coming out.
     */
    sealed interface DecisionSink {
        record Drain() implements DecisionSink {}
        record Replay() implements DecisionSink {}
        record OnConnection(Connection c) implements DecisionSink {}
    }

    final DecisionSink toOutbox = new DecisionSink.Drain();
    final DecisionSink replayOutbox = new DecisionSink.Replay();

    /** A sink on {@code c}: the decisions of a page are written in the transaction that advances its cursor. */
    static DecisionSink onConnection(Connection c) {
        return new DecisionSink.OnConnection(c);
    }

    /**
     * Rules against fused rows — an event's rules on its row, or a page's rule on its rows (#2292): each row decides
     * when it enters a rule (#2287), keyed by its match values, the rows read once; a replay of the same event decides
     * nothing twice, the dedup key being (process, source event, canonical key).
     */
    void decideOnFused(DecisionSink sink, long tenantId, long eventId, List<Rule> rules, FusedRowReader.FusedView view,
                       List<FusedRowReader.FusedKey> keys) {
        enter(sink, tenantId, rules.stream().flatMap(r -> keys.stream()
            .map(k -> RowEntryWriter.Evaluation.onFused(r, k, eventId, view.view()))).toList(), fused.rows(view, tenantId));
    }

    /**
     * Rules against one event's or one page's subjects (#2287, #2292): their states and decisions in one transaction —
     * the caller's on a page's connection, else one of its own. Fail-closed per process: a batch of its own that fails
     * rolls back whole, and each Process is evaluated alone — on the outbox's sink a failure is the dead letter of the
     * Process that failed, never a blocked cursor; on a replay's the others keep their decisions and the first failure
     * comes out. On a page's connection a failure comes out to the caller.
     */
    private void enter(DecisionSink sink, long tenantId, List<RowEntryWriter.Evaluation> es, RowEntryWriter.Rows rows) {
        if (es.isEmpty()) return;
        try {
            if (sink instanceof DecisionSink.OnConnection on) evaluateOn(on.c(), tenantId, es, rows);
            else transaction(tenantId, es, rows);
        } catch (RuntimeException failure) {
            if (sink instanceof DecisionSink.OnConnection) throw failure;
            if (es.size() == 1) {
                if (sink instanceof DecisionSink.Replay) throw failure;
                failedOn(es.get(0).rule(), es.get(0).eventId(), failure);
                return;
            }
            FirstFailure failures = new FirstFailure();
            for (RowEntryWriter.Evaluation e : es) {
                try {
                    transaction(tenantId, List.of(e), rows);
                } catch (RuntimeException alone) {
                    if (sink instanceof DecisionSink.Drain) failedOn(e.rule(), e.eventId(), alone);
                    else failures.keep(alone);
                }
            }
            failures.rethrow();   // a replay: the others kept their decisions, the letter stays open
        }
    }

    /** The evaluations in a transaction of their own. */
    private void transaction(long tenantId, List<RowEntryWriter.Evaluation> es, RowEntryWriter.Rows rows) {
        Jdbc.transaction(adminDs, "ProcessConsumer.enter", (Jdbc.TxBody) c -> RowEntryWriter.evaluate(c, json, clock::now, tenantId, es, rows));
    }

    /** The evaluations on a page's connection, in its transaction. */
    private void evaluateOn(Connection c, long tenantId, List<RowEntryWriter.Evaluation> es, RowEntryWriter.Rows rows) {
        try {
            RowEntryWriter.evaluate(c, json, clock::now, tenantId, es, rows);
        } catch (SQLException e) {
            throw new IllegalStateException(Jdbc.failureText("ProcessConsumer.enter", e), e);
        }
    }

    /**
     * One decision per process and source event, on a table: a replay of the event decides nothing twice. Never a
     * deciding run's key (#2304), one per run: such a run keys each row ({@link #runRowDedupKey}).
     */
    static String tableDedupKey(String process, long eventId) {
        return "process:" + process + ":" + eventId;
    }

    /**
     * One decision per process, deciding run and table row (#2409): a run of the clock reads every row of a table under
     * one event, where a live event touches one.
     */
    static String runRowDedupKey(String process, long eventId, long rowId) {
        return OutboxKey.bounded("process:" + process + ":" + eventId + ":" + rowId);
    }

    /** One decision per process, source event and fused row; bounded as every dedup key is (VARCHAR(200)). */
    static String entityDedupKey(String process, long eventId, String canonicalKey) {
        return OutboxKey.bounded("process:" + process + ":" + eventId + ":" + canonicalKey);
    }

    /** The event's {@code row_id}, a JSON string; {@code null} when it has none, or not a number. */
    private static Long rowIdOf(EventOutboxRow row) {
        if (!(row.getPayload().get("row_id") instanceof String id)) return null;
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException notAnId) {
            return null;
        }
    }

    /**
     * The read of one event's row. A hybrid table has no index on its hash: its row is found by primary key, and the
     * hash checks that the event names the row's current version. A dynamic table is read by its hash. Both filter
     * the tenant.
     *
     * @param hashColumn one of the registry's two fixed names, never a caller's text: safe to write into the SQL
     */
    static String fetchSql(String table, String hashColumn) {
        return "SELECT " + ROW_ID + " FROM " + quoteTable(table) + SourceRows.where(hashColumn);
    }

    /**
     * The id of the row the event names, at the version it names; empty when that version is no longer there.
     *
     * @param rowId the hybrid row's id, {@code null} for a dynamic table
     */
    private Optional<Long> rowIdOf(String table, Long tenantId, String hashColumn, Long rowId, String rowHash) {
        return Jdbc.queryOne(adminDs, "ProcessConsumer.fetchRow", fetchSql(table, hashColumn),
            SourceRows.binder(rowId, tenantId, rowHash), rs -> rs.getLong(1));
    }

    /**
     * The decision's key: the declared column's value, rendered as a {@code {col}} is, else the row hash — also when
     * that value is null or blank, so a decision always has a key (#1823).
     */
    static String decisionKey(String column, Map<String, Object> row, String rowHash) {
        if (column == null) return rowHash;
        String value = MessageTemplate.text(row.get(column));
        return Text.blank(value) ? rowHash : value;
    }

    /**
     * One decision, in the words given: a table's decision (#2301) speaks with the {@code message} and {@code fields}
     * of the band it reached, and says that band in {@code band} (null: a {@code when} Process, which has none).
     *
     * @param entity the table, or the Entity's view, the decision is about
     * @param key the decision's key, whole (the outbox column keeps a bounded form of it)
     * @param dedupKey one value per decision: a replay of the same event cannot emit it twice
     * @param evidence what a metric decision cites (#2213), and what a decision on a row freezes (#2411): its values,
     *                 their units and observed-at, its data's date, and what a row of an Entity joining metrics (#2288)
     *                 or computing a formula (#2300) reads of them
     *
     * <p>A Process on a metric writes its decisions here too (#2212), on its evaluation's connection.
     */
    static void emit(ObjectMapper json, Connection c, long tenantId, ProcessManifestStore.StoredProcess p,
                     String message, List<String> fields, Map<String, Object> band,
                     Map<String, Object> content, String entity, String key, String dedupKey,
                     Map<String, Object> evidence) {
        String payload;
        try {
            payload = buildPayload(json, message, fields, p.name(), entity, key, content, band, evidence);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("ProcessConsumer.emit: payload build failed: " + e.getMessage(), e);
        }
        // the payload keeps the key whole; the decision is born in its Process's scope (#2294)
        DecisionOutbox.emit(c, "ProcessConsumer.emit", new Decision(tenantId, p.emitType(), TARGET_PREFIX + p.name(),
            entity, OutboxKey.bounded(key), payload, dedupKey, List.of(p.scope())));
    }

    /** The decision event payload as valid JSON — Jackson-escaped so any message text is safe.
     *  {col} placeholders render from the row; the referenced columns ride along as `fields`
     *  (structured data for webhook consumers — n8n reads data, not text), and so do the declared
     *  {@code extra} ones, which the sentence a human reads need not name (#1365). A table's decision says
     *  its {@code band} after them (#2301), only then. A decision's {@code evidence} comes last: a metric's (#2213),
     *  a row's (#2411). */
    static String buildPayload(ObjectMapper json, String template, List<String> extra, String process,
                               String entity, String entityKey, Map<String, Object> row,
                               Map<String, Object> band, Map<String, Object> evidence)
            throws JsonProcessingException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", MessageTemplate.render(template, row));
        m.put("process", process);
        m.put("entity", entity);
        m.put("entity_key", entityKey);
        Set<String> refs = new LinkedHashSet<>(MessageTemplate.placeholders(template));
        refs.addAll(extra);
        if (!refs.isEmpty()) m.put("fields", MessageTemplate.fields(refs, row));
        if (band != null) m.put("band", band);
        if (evidence != null) m.put("evidence", evidence);
        return json.writeValueAsString(m);
    }

}
