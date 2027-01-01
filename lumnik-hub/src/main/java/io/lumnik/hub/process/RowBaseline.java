package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.metric.MetricWatermark;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.process.RowWatchStore.Parked;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteTable;
import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * A row Process's silent baseline, and its boundary with the events (#2287). While the watch is {@code BASELINING} the
 * evaluations park their subjects ({@link RowEntryWriter}); this worker:
 * <ol>
 *   <li><b>claims</b> a watch whose lease is free or ran out, minting a new token — a worker that outlived its lease
 *   holds a token no batch accepts — and resumes after the last row a committed page read, its subjects and parked
 *   rows kept (#2292): the watch has been baselining since its first page, so every change since is parked. A claim
 *   that finds another relation under the name than the one read (a table made again, an Entity's view rebuilt)
 *   starts over from the first row — a silent baseline with its subjects and parked rows forgotten, a deciding run
 *   (below) with both kept;</li>
 *   <li><b>waits</b>, before its first page, for the writes already in flight on what it reads (#2876): they asked who
 *   listens before the Process was there, and raise no event;</li>
 *   <li><b>pages</b> the table or the view in key order, judges each row with the Process's condition and writes
 *   {@code INSIDE} or {@code UNKNOWN} where nothing is kept yet; each page renews the lease, checks the token and keeps
 *   where its read stopped in one statement, so a long baseline never looks dead, a stale one writes nothing, and a
 *   failed page moves nothing: a run that fails resumes after its last committed page. The first page of a read from
 *   the first row records the anchors the baseline begins from (#2304), failing as any page does;</li>
 *   <li><b>pre-drains</b> the parked subjects a page at a time — the full transition on what each row is now,
 *   decisions allowed — while the evaluations keep parking;</li>
 *   <li><b>flips</b>, in one short transaction holding the watch: the tail parked since, replayed; then
 *   {@code OBSERVING}.</li>
 * </ol>
 * What the baseline's read saw is the starting point; every change after it is evaluated against it, its event
 * processed before the flip (parked, replayed) or after (live).
 *
 * <p>#2304: a <b>deciding run</b> is this worker's run of a watch whose {@code run_event} is set — a new period under
 * {@code rearm}, or what a row with no group reads changed for the condition. Its pages decide, and decide on none of
 * what their read returned: each holds the subjects whose step can move on what it read, reads their rows again under
 * the holds and decides each as a parked one is decided, keyed on the run's event, so a page read again decides
 * nothing twice. What a page read is its starting point, every change after it parked and replayed as above. A replay
 * owed while the run reads is taken at its flip: instead of observing, the run reads again from the first row, under
 * the event that asked for it.
 */
@ApplicationScoped
public class RowBaseline {

    private static final Logger LOG = Logger.getLogger(RowBaseline.class);

    /**
     * How a run's pages write, as its watch's {@code run_event} says (#2304): a silent baseline's keep what they judged;
     * a deciding run's decide, keyed on the event that started it.
     */
    sealed interface Mode {
        record Silent() implements Mode {}
        record Deciding(long event) implements Mode {}

        /** The mode of a watch whose {@code run_event} is {@code runEvent}: silent when it is null. */
        static Mode of(Long runEvent) {
            return runEvent == null ? new Silent() : new Deciding(runEvent);
        }
    }

    /**
     * One claim: a watch, the token its writes must carry, where its read stopped (null: at the start), how its pages
     * write, and whether it found another relation under the name than the one read ({@code moved}).
     */
    record Claim(long tenant, UUID process, UUID token, List<String> after, Mode mode, boolean moved) {}

    /** What a step left: more to do, done, or a stale run that must stop (another token is the watch's now). */
    enum Step { MORE, DONE, STALE }

    /** What a row Process reads: its rule, its table, the Entity's view (null for a table), the table's hash column. */
    record Reading(long tenant, ProcessConsumer.Rule rule, String table, FusedRowReader.FusedView view,
                   EntityViewCompiler.KeysPage keys, String hashColumn, Validity validity) {}

    /** A baseline in progress: its claim, what it reads, and where the read is. */
    static final class Run {
        final Claim claim;
        final Reading reading;
        Long afterId;
        FusedRowReader.FusedKey afterKey;
        /** Whether a silent page of this run was written: only the first, of a claim from the first row, records anchors. */
        boolean paged;

        Run(Claim claim, Reading reading) {
            this.claim = claim;
            this.reading = reading;
        }

        /** Where the read is, as the watch keeps it: the last row's id, or its match values; null at the start. */
        List<String> position() {
            return afterKey != null ? afterKey.values() : afterId != null ? List.of(Long.toString(afterId)) : null;
        }
    }

    /**
     * The claim, with the relation its watch reads now, by name: a read position kept from another relation (a table
     * made again, an Entity's view rebuilt — every apply of the Entity makes it again) is dropped, and the claim says so
     * ({@code moved}). The watch is picked in a {@code MATERIALIZED} CTE, so it is evaluated once whatever the plan: a claim
     * leases one watch (#2304, ruling 16). Joined to the update's rows instead, the pick was read again for each watch
     * scanned when the statistics said there were few — each read skipping the watches this statement had just leased, and
     * leasing the next one under a token no worker held. The pick takes only a watch whose Process is on a table: a
     * metric's has no table name, which {@code format} refuses, and an older such watch chosen would stall the younger ones.
     * The relation is read once, for that one manifest (#2323): a second {@code MATERIALIZED} CTE finds the picked
     * Process by id (the pick's columns as scalars, so the manifests are filtered, never joined whole) and resolves its name, so the update reads it neither three times (the {@code SET}, the {@code CASE},
     * the {@code RETURNING}: against another relation than the one stored while a view is rebuilt meanwhile, so
     * {@code moved} would not tell what was kept) nor for every Process of every tenant.
     * The lease is a column of the pick, so the parameters keep their order: the lease, then the Process asked for.
     */
    static final String CLAIM_SQL = "WITH pick AS MATERIALIZED (SELECT make_interval(secs => ?) AS lease, process_id, tenant_id "
        + "FROM core.process_row_watch WHERE phase = 'BASELINING' AND (leased_until IS NULL OR leased_until < now()) "
        + "AND " + RowWatchStore.ENABLED + " AND " + RowWatchStore.ON_A_TABLE + " AND " + RowWatchStore.FILLED + " "
        + "AND (?::uuid IS NULL OR process_id = ?::uuid) "
        + "ORDER BY updated_at LIMIT 1 FOR NO KEY UPDATE SKIP LOCKED), "
        + "r AS MATERIALIZED (SELECT m.id, m.tenant_id, (SELECT lease FROM pick) AS lease, to_regclass(format('%I.%I', split_part(m.on_table, '.', 1), "
        + "substr(m.on_table, strpos(m.on_table, '.') + 1)))::oid AS relation FROM core.process_manifest m "
        + "WHERE m.id = (SELECT process_id FROM pick) AND m.tenant_id = (SELECT tenant_id FROM pick)) "
        + "UPDATE core.process_row_watch w SET baseline_token = gen_random_uuid(), "
        + "leased_until = now() + r.lease, updated_at = now(), baseline_cause = " + RowWatchStore.CLAIMED_CAUSE + ", baseline_relation = r.relation, "
        + "baseline_after = CASE WHEN w.baseline_relation IS NOT DISTINCT FROM r.relation THEN w.baseline_after END "
        + "FROM r WHERE r.id = w.process_id AND r.tenant_id = w.tenant_id "
        + "RETURNING w.tenant_id, w.process_id, w.baseline_token, w.baseline_after, "
        + "old.baseline_relation IS NOT NULL AND old.baseline_relation IS DISTINCT FROM r.relation, w.run_event";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessManifestStore store;
    @Inject FusedRowReader fused;
    @Inject MatchIndexes matchIndexes;
    @Inject DynamicTableRegistry tables;
    @Inject ObjectMapper json;
    @Inject MetricJoinWatch joins;
    @Inject ProcessClock clock;

    /** How long a claim holds without a page; each page renews it. */
    @ConfigProperty(name = "lumnik.process.baseline.lease", defaultValue = "PT2M")
    Duration lease;

    @ConfigProperty(name = "lumnik.process.baseline.page-size", defaultValue = "500")
    int pageSize;

    /**
     * How many pages a door reads before it answers (#2287 review): a table that fits is observing when the apply
     * returns, so a run right after it is no part of the starting point; a larger one goes on in the background. 0: none.
     */
    @ConfigProperty(name = "lumnik.process.baseline.pages-at-apply", defaultValue = "10")
    int pagesAtApply;

    /**
     * Run in a deciding page's transaction once its decisions are written, before it commits: nothing, but what
     * RowProcessRollIT makes fail there, to read the page again.
     */
    Runnable decided = () -> { };

    @Scheduled(every = "${lumnik.process.baseline.every:2s}", concurrentExecution = SKIP)
    void tick() {
        try {
            TenantContext.runAsSystem(this::runAll);
        } catch (RuntimeException e) {
            LOG.error("RowBaseline: a pass failed; the next one retries", e);
        }
    }

    /** Every claimable baseline, to its end. A run that fails keeps its lease: it is taken again once the lease runs out. */
    void runAll() {
        runFor(null);
    }

    /** {@link #runAll()}, of one Process's watch only when {@code process} is set: what a test drives. */
    void runFor(UUID process) {
        for (Optional<Claim> claim = claim(process); claim.isPresent(); claim = claim(process)) {
            try {
                Run r = start(claim.get());
                if (writesOver(r)) run(r);
            } catch (RuntimeException e) {
                failed(claim.get(), e);   // taken again once its lease runs out
            }
        }
    }

    /**
     * The baseline of a Process a door has just reset (an apply, an enable), taken now when it fits in
     * {@link #pagesAtApply} pages; true when the Process observes on return. One that does not fit gives its claim back
     * and is taken again by the worker, after the door's last page (#2292). Never the door's failure: a failure is said
     * on the watch.
     */
    boolean takeNow(UUID process) {
        if (pagesAtApply <= 0) return false;
        Optional<Claim> claim = claim(process);
        if (claim.isEmpty()) return false;
        try {
            Run r = start(claim.get());
            if (!writesOver(r)) return false;
            Step s = Step.MORE;
            for (int i = 0; i < pagesAtApply && s == Step.MORE; i++) s = page(r);
            if (s == Step.MORE) {
                Jdbc.transaction(adminDs, "RowBaseline.release", c -> {
                    RowWatchStore.release(c, r.reading.tenant(), process, r.claim.token());
                });
                return false;
            }
            if (s == Step.STALE) return false;
            do { s = drain(r); } while (s == Step.MORE);
            return s == Step.DONE && flip(r) == Step.DONE;
        } catch (RuntimeException e) {
            failed(claim.get(), e);   // the worker takes it again
            return false;
        }
    }

    /**
     * Why a baseline failed, kept on the watch for {@code lm process list} until it ends: in structure, never a row's
     * value (#1090) — our own refusals say what is missing; the relation or a match column gone (42P01, 42703: the
     * declaration outran the data, as the workflow dormancy sweep calls it) is said in words, with what to do (#2291);
     * anything else as a reader is told it ({@link Jdbc#forReader}), never a Java class. A gone relation stands and is
     * tried again at every lease: logged once, when said anew. Any other failure is logged every time, with its stack — a
     * worker's whose lease another claim took (its reason no longer recorded) too. True when the reason is said anew.
     */
    boolean failed(Claim cl, RuntimeException e) {   // package-private: RowBaselineIT drives a zombie's failure
        String outran = outranData(cl, e);
        String reason = e instanceof IllegalStateException && e.getCause() == null ? e.getMessage()
            : outran != null ? outran
            : "its starting point could not be read: " + Jdbc.forReader(Jdbc.failureText("RowBaseline.baseline", e));
        boolean said = true;   // unrecorded: said anew, as far as the log knows
        try {
            said = Jdbc.transaction(adminDs, "RowBaseline.failed", c -> {
                return RowWatchStore.failed(c, cl.tenant(), cl.process(), cl.token(), reason);
            });
        } catch (RuntimeException again) {
            LOG.warnf(again, "RowBaseline: the failure of process %s could not be recorded", cl.process());
        }
        if (outran == null) {
            LOG.errorf(e, "RowBaseline: the baseline of process %s failed — it is taken again once its lease runs out",
                cl.process());
        } else if (said) {
            LOG.warnf("RowBaseline: the baseline of process %s cannot be taken: %s — it is tried again at each lease",
                cl.process(), reason);
        } else {
            LOG.debugf("RowBaseline: the baseline of process %s still cannot be taken: %s", cl.process(), reason);
        }
        return said;
    }

    /**
     * What a gone relation or match column means for this Process, in words: an Entity's view is rebuilt by applying the
     * Entity again, a table by the run of its connector; null for any other failure.
     */
    private String outranData(Claim cl, RuntimeException e) {
        String state = Jdbc.sqlStateOf(e);
        if (!"42P01".equals(state) && !"42703".equals(state)) return null;
        boolean view = Jdbc.queryOne(adminDs, "RowBaseline.watched", "SELECT on_table FROM core.process_manifest "
            + "WHERE tenant_id = ? AND id = ?", ps -> {
                ps.setLong(1, cl.tenant());
                ps.setObject(2, cl.process());
            }, rs -> EntityViewCompiler.entityNameFromView(rs.getString(1)) != null).orElse(false);
        if ("42P01".equals(state))
            return view ? "the Entity view it watches no longer exists — apply the Entity again"
                : "the table it watches no longer exists";
        return view ? "a match column of its Entity no longer exists — apply the Entity again"
            : "a column of the table it watches no longer exists";
    }

    /** How long a baseline waits, all its tables together, for the writes under way before it gives way to the others. */
    private static final Duration PATIENCE = Duration.ofSeconds(1);

    /** How long it then leaves them: more than it waits, or one long write would keep this worker from every other baseline. */
    private static final Duration LEFT_ALONE = Duration.ofSeconds(5);

    /**
     * Whether every write that began before this silent baseline has ended, in each table it reads: such a write asked who
     * listens before the Process was there, so its rows come with no event, and only this read can see them (#2876). When one
     * has not, the claim is given back for a moment, unread. A claim that resumes has waited already.
     */
    private boolean writesOver(Run r) {
        if (r.claim.after() != null || !(r.claim.mode() instanceof Mode.Silent)) return true;
        Reading rd = r.reading;
        String entity = EntityViewCompiler.entityNameFromView(rd.table());
        List<String> read = entity == null ? List.of(rd.table()) : Jdbc.transaction(adminDs, "RowBaseline.tables", c -> {
            return MetricWatermark.reads(c, rd.tenant(), entity).map(MetricWatermark.Reads::tables).orElse(List.of());
        });
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        if (read.stream().allMatch(table -> RowEventGate.writesOver(adminDs, rd.tenant(), table,
                Duration.ofMillis(Math.max(1, (deadline - System.nanoTime()) / 1_000_000))))) return true;
        Jdbc.transaction(adminDs, "RowBaseline.postpone", c -> {
            RowWatchStore.postpone(c, rd.tenant(), r.claim.process(), r.claim.token(), LEFT_ALONE);
        });
        return false;
    }

    private void run(Run r) {
        Step s;
        do { s = page(r); } while (s == Step.MORE);
        if (s == Step.STALE) return;
        do { s = drain(r); } while (s == Step.MORE);
        if (s == Step.DONE) flip(r);
    }

    /** The oldest claimable watch, claimed with a new token: a baseline resumes where its last committed page stopped. */
    Optional<Claim> claim() {
        return claim(null);
    }

    /** {@link #claim()}, of one Process's watch only when {@code process} is set: a test drives one baseline among others. */
    Optional<Claim> claim(UUID process) {
        return Jdbc.transaction(adminDs, "RowBaseline.claim", c -> {
            Optional<Claim> claim = Jdbc.queryOne(c, "RowBaseline.claim", CLAIM_SQL, ps -> {
                    ps.setLong(1, lease.toSeconds());
                    ps.setObject(2, process);
                    ps.setObject(3, process);
                }, rs -> new Claim(rs.getLong(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                    texts(rs.getArray(4)), Mode.of(rs.getObject(6, Long.class)), rs.getBoolean(5)));
            // what a silent baseline read and parked was of the other relation: it starts over, as after a reset. A run
            // that decides (#2304) keeps both: it reads an Entity's view only, whose subjects are its match key's
            // values, which a view made again under the same key keeps (another key resets the watch); it reads again
            // from the first row, its position dropped above, and finds inside what is inside
            claim.filter(cl -> cl.moved() && cl.mode() instanceof Mode.Silent)
                .ifPresent(cl -> RowWatchStore.restart(c, cl.tenant(), cl.process()));
            return claim;
        });
    }

    /** A text array as a list, its nulls kept; null for none. */
    private static List<String> texts(Array a) throws SQLException {
        return a == null ? null : Arrays.asList((String[]) a.getArray());
    }

    /**
     * The claimed watch's baseline, after the last row a committed page read (#2292), or from its start. A run that
     * decides reads an Entity's view (#2304), its roll needing a joined window, or the rows of a Process that reads the
     * clock (#2409); any other on a table fails here, unread — the mode is its watch's, the relation its Process's, and
     * only together do they say it.
     */
    Run start(Claim cl) {
        Run r = new Run(cl, reading(cl.tenant(), cl.process()));
        if (cl.mode() instanceof Mode.Deciding && r.reading.view() == null && !r.reading.rule().readsClock())
            throw new IllegalStateException("a run that decides reads an Entity's view, or the clock, not a table");
        if (cl.after() != null) {
            if (r.reading.view() != null) r.afterKey = new FusedRowReader.FusedKey(cl.after());
            else r.afterId = Long.parseLong(cl.after().get(0));
        }
        return r;
    }

    /** What a row Process reads: its rule, its table, and the Entity's view when it is one. */
    Reading reading(long tenant, UUID process) {
        ProcessManifestStore.StoredProcess p = Jdbc.transaction(adminDs, "RowBaseline.process", c -> {
            return store.findWatching(c, tenant, process).orElseThrow(
                () -> new IllegalStateException("the watch's process is gone")).process();
        });
        EntityManifest entity = EntityViewCompiler.entityNameFromView(p.onTable()) == null ? null
            : matchIndexes.storedEntity(tenant, p.onTable()).orElseThrow(
                () -> new IllegalStateException("no Entity is stored under " + p.onTable()));
        EntityViewCompiler.Sources sources = entity == null ? null : fused.catalog(entity);
        FusedRowReader.FusedView view = entity == null ? null
            : new FusedRowReader.FusedView(p.onTable(), entity.match(), EntityViewCompiler.matchColumnTypes(entity, sources));
        return new Reading(tenant, ProcessConsumer.Rule.of(p), p.onTable(), view,
            entity == null ? null : EntityViewCompiler.keysPage(entity, sources),
            view == null ? tables.rowHashColumn(tenant, p.onTable()) : null,
            Validity.of(entity));
    }

    /** One page: {@link #read}, then {@link #write}. */
    Step page(Run r) {
        return write(r, read(r));
    }

    /** The next page of the read in key order, the run's read position moved past it. */
    List<Row> read(Run r) {   // package-private, as write: RowProcessRollIT steps between them
        return r.reading.view() != null ? viewPage(r) : tablePage(r);
    }

    /** A page read, written as its run's mode says. */
    Step write(Run r, List<Row> page) {
        return switch (r.claim.mode()) {
            case Mode.Silent silent -> writeSilent(r, page);
            case Mode.Deciding deciding -> writeDeciding(r, page, deciding.event());
        };
    }

    /**
     * A silent baseline's page: what its read judged, written where nothing is kept. Its first page from the first row
     * also records the anchors the baseline begins from (#2304), whatever reset it: in the page's transaction, so a
     * failure there is the baseline's, said on its watch — worked out under the watch's hold and set by its renewal, one
     * write of the watch (ruling 28).
     */
    private Step writeSilent(Run r, List<Row> page) {
        Reading rd = r.reading;
        UUID process = r.claim.process();
        Map<RowSubject, Kept> judged = judged(rd, page, clock.now());
        boolean first = r.claim.after() == null && !r.paged;   // a claim from the first row, no page written yet
        r.paged = true;
        Function<Connection, List<RowAnchor>> anchors = !first ? c -> null : c -> {
            RowWatchStore.keyShareProcess(c, rd.tenant(), process);   // its row before its watch (ruling 29)
            return RowWatchStore.firstPageAnchors(c, rd.tenant(), process, r.claim.token())
                .flatMap(held -> joins.runAnchors(c, rd.tenant(), process, held)).orElse(null);
        };
        return inPage(r, page, anchors, (c, held) -> RowWatchStore.baseline(c, rd.tenant(), process, judged));
    }

    /**
     * Each row of {@code page} the rule observes in a band, inside with that band's name (none for a {@code when}
     * Process), or unknown; one in no band keeps nothing.
     */
    private static Map<RowSubject, Kept> judged(Reading rd, List<Row> page, Instant now) {
        Map<RowSubject, Kept> judged = new LinkedHashMap<>();
        ProcessConsumer.Rule rule = rd.rule();
        BandTable table = rule.table();
        for (Row row : page) {
            Integer rank = rule.observe(rd.validity().masked(row.content(), now), now).rank();
            if (rank == null) judged.put(row.subject(), new Kept(State.UNKNOWN, null));
            else if (rank < table.bands().size())
                judged.put(row.subject(), new Kept(State.INSIDE, table.bands().get(rank).name()));
        }
        return judged;
    }

    /**
     * A deciding run's page (#2304) decides on none of what its read returned: the subjects it decides are decided as
     * the parked ones are, held, their rows read again under the holds, each keyed on the run's event — a page read
     * again (a failed write, a claim after a lease ran out) emits the same decisions, which exist once. It records no
     * anchors: a deciding run's are its step's.
     *
     * <p>Those are the subjects whose step can move on what the read saw: decide, or change the state kept, read in one
     * query. The others are left as a silent page leaves them: the watch is {@code BASELINING} from its first page to
     * its flip, so a change of one after the read parks it, and the drain or the flip decides it on what its row is
     * then.
     */
    private Step writeDeciding(Run r, List<Row> page, long event) {
        Reading rd = r.reading;
        UUID process = r.claim.process();
        // the scopes with the anchors, before the renewal locks the watch: a silent page decides nothing and holds none
        AtomicReference<HeldScopes> scopes = new AtomicReference<>();
        Function<Connection, List<RowAnchor>> before = c -> {
            scopes.set(heldScopes(c, rd));
            return null;
        };
        return inPage(r, page, before, (c, anchors) -> {
            Optional<ProcessConsumer.Rule> rule = storedRule(c, rd, process);
            if (rule.isPresent()) decide(c, rd, process, anchors, rule.get(),
                moving(c, rd, process, rule.get(), page, clock.now()).stream()
                    .map(row -> inRun(rd, row.subject(), event)).toList(), scopes.get());
            decided.run();
        });
    }

    /** The rows of {@code page} whose step under {@code rule} can move on what was read: decide, or change a state. */
    private static List<Row> moving(Connection c, Reading rd, UUID process, ProcessConsumer.Rule rule, List<Row> page,
                                    Instant now) {
        Map<String, Kept> kept = RowWatchStore.states(c, rd.tenant(), process, page.stream().map(Row::subject).toList());
        List<Row> moving = new ArrayList<>();
        for (Row row : page) {
            Optional<Kept> before = Optional.ofNullable(kept.get(row.subject().digest()));
            Map<String, Object> judged = rd.validity().masked(row.content(), now);
            RowEntry.Step step = rule.step(before, rule.observe(judged, now), judged, now);
            if (step.decide() || !step.next().equals(before)) moving.add(row);
        }
        return moving;
    }

    /**
     * What a page writes, on its transaction's connection, once its lease is renewed and its token checked;
     * {@code anchors}: the watch's, as the renewal read them.
     */
    @FunctionalInterface
    private interface PageWrite {
        void write(Connection c, List<RowAnchor> anchors) throws SQLException;
    }

    /**
     * {@code write} in one transaction that renews the lease, checks the token and keeps where the read stopped: nothing
     * written when another token is the watch's (the run is stale); otherwise done after a page shorter than a full one.
     */
    private Step inPage(Run r, List<Row> page, PageWrite write) {
        return inPage(r, page, c -> null, write);
    }

    /** {@link #inPage(Run, List, PageWrite)}, the renewal also setting the anchors {@code anchors} gives (null: none). */
    private Step inPage(Run r, List<Row> page, Function<Connection, List<RowAnchor>> anchors, PageWrite write) {
        return Jdbc.transaction(adminDs, "RowBaseline.page", c -> {
            Optional<List<RowAnchor>> renewed = RowWatchStore.renew(c, r.reading.tenant(), r.claim.process(),
                r.claim.token(), lease, r.position(), anchors.apply(c));
            if (renewed.isEmpty()) return Step.STALE;
            write.write(c, renewed.get());
            return page.size() < pageSize ? Step.DONE : Step.MORE;
        });
    }

    /** A row a page read: its subject, and its content as an evaluation reads it. */
    record Row(RowSubject subject, Map<String, Object> content) {}

    private List<Row> viewPage(Run r) {
        List<Row> out = new ArrayList<>();
        for (FusedRowReader.Fused f : fused.page(r.reading.view(), r.reading.keys(), r.afterKey, pageSize, r.reading.tenant())) {
            out.add(new Row(RowSubject.ofMatch(f.key().values()), f.content()));
            r.afterKey = f.key();
        }
        return out;
    }

    private List<Row> tablePage(Run r) {
        long after = r.afterId == null ? 0 : r.afterId;
        List<Map<String, Object>> rows = Jdbc.query(adminDs, "RowBaseline.tablePage", "SELECT * FROM "
                + quoteTable(r.reading.table()) + " WHERE tenant_id = ? AND id > ? ORDER BY id LIMIT ?",
            ps -> {
                ps.setLong(1, r.reading.tenant());
                ps.setLong(2, after);
                ps.setInt(3, pageSize);
            }, SourceRows::toMap);
        List<Row> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            out.add(new Row(RowSubject.ofRow(id), row));
            r.afterId = id;
        }
        return out;
    }

    /** A page of the parked subjects replayed, while the evaluations keep parking. */
    Step drain(Run r) {
        return Jdbc.transaction(adminDs, "RowBaseline.drain", c -> {
            HeldScopes scopes = heldScopes(c, r.reading);
            if (!carriesItsTable(c, r.reading, scopes)) return Step.STALE;
            Optional<List<RowAnchor>> renewed = RowWatchStore.renew(c, r.reading.tenant(), r.claim.process(),
                r.claim.token(), lease, null, null);
            if (renewed.isEmpty()) return Step.STALE;
            return replay(c, r, pageSize, renewed.get(), scopes) < pageSize ? Step.DONE : Step.MORE;
        });
    }

    /**
     * The tail parked since the last page, replayed under the watch's lock; then the Process observes, its run's event
     * cleared — or, a replay owed meanwhile (#2304), the run reads again from the first row under the event that asked
     * for it, its claim given back: more to do.
     */
    Step flip(Run r) {
        return Jdbc.transaction(adminDs, "RowBaseline.flip", c -> {
            HeldScopes scopes = heldScopes(c, r.reading);
            if (!carriesItsTable(c, r.reading, scopes)) return Step.STALE;
            Optional<RowWatchStore.Watch> w = RowWatchStore.lock(c, r.reading.tenant(), r.claim.process());
            if (w.isEmpty() || w.get().phase() != RowWatchStore.Phase.BASELINING
                || !w.get().token().equals(r.claim.token())) return Step.STALE;
            while (replay(c, r, pageSize, w.get().anchors(), scopes) == pageSize) {
                // the watch is held: nothing parks meanwhile, and a row skipped is not parked again: the tail ends
            }
            // held since its read: no replay can be owed meanwhile (onJoiner locks the watch as this does)
            if (w.get().replayEvent() != null)
                return RowWatchStore.reread(c, r.reading.tenant(), r.claim.process(), r.claim.token()) ? Step.MORE
                    : Step.STALE;
            return RowWatchStore.observe(c, r.reading.tenant(), r.claim.process(), r.claim.token()) ? Step.DONE
                : Step.STALE;
        });
    }

    /** Out of its scope, the run stops with its subjects still parked: the baseline waits for the table to be back (#2729). */
    private static boolean carriesItsTable(Connection c, Reading rd, HeldScopes scopes) {
        return scopes.carries(c, rd.tenant(), rd.rule().process().scope(), rd.rule().process().onTable());
    }

    /** What the Process reads, held in its scope for a transaction that decides: its first statement (#2761). */
    private static HeldScopes heldScopes(Connection c, Reading rd) {
        return HeldScopes.of(c, rd.tenant(), List.of(rd.rule().process()));
    }

    /**
     * Up to {@code limit} parked subjects, taken off the parking first (an evaluation that parks one again meanwhile
     * waits, then parks it anew), held, their rows read once, each evaluated on what its row is then, keyed on its first
     * event; a row gone is outside.
     */
    private int replay(Connection c, Run r, int limit, List<RowAnchor> anchors, HeldScopes scopes) throws SQLException {
        Reading rd = r.reading;
        List<Parked> parked = RowWatchStore.unpark(c, rd.tenant(), r.claim.process(), limit);
        if (parked.isEmpty()) return 0;
        Optional<ProcessConsumer.Rule> rule = storedRule(c, rd, r.claim.process());
        if (rule.isPresent()) decide(c, rd, r.claim.process(), anchors, rule.get(), parked.stream()
            .map(p -> evaluation(rd, p.subject(), p.eventId())).toList(), scopes);
        return parked.size();
    }

    /**
     * The rule as it is stored now, as a live evaluation asks it (#2291): one re-applied meanwhile decides with its
     * stored rule, one turned off or gone decides nothing (its next enable takes a new baseline).
     */
    private static Optional<ProcessConsumer.Rule> storedRule(Connection c, Reading rd, UUID process) {
        return RowWatchStore.revision(c, rd.tenant(), process)
            .flatMap(now -> RowEntryWriter.storedRule(c, rd.tenant(), process, rd.rule(), now));
    }

    /**
     * {@code es} decided under {@code rule}, the one stored now ({@link #storedRule}). Held as every holder of several
     * holds them ({@link RowEntryWriter#decide}): two never wait on each other in a circle. {@code anchors} are the
     * watch's, read under the hold the caller has on it (#2304).
     */
    private void decide(Connection c, Reading rd, UUID process, List<RowAnchor> anchors, ProcessConsumer.Rule rule,
                        List<RowEntryWriter.Evaluation> es, HeldScopes scopes) throws SQLException {
        RowEntryWriter.decide(c, json, clock::now, rd.tenant(), es.stream()
            .map(e -> new RowEntryWriter.Held(process, e.under(rule), anchors)).toList(), rows(rd), scopes);
    }

    /**
     * A subject's evaluation keyed on {@code eventId}, as the live one of that event would be: a parked subject's first
     * event, or a deciding run's (#2304) — a page read again emits the decisions it emitted, which exist once.
     */
    private static RowEntryWriter.Evaluation evaluation(Reading rd, RowSubject s, long eventId) {
        if (rd.view() != null)
            return RowEntryWriter.Evaluation.onFused(rd.rule(), s.fusedKey().orElseThrow(), eventId, rd.table());
        return RowEntryWriter.Evaluation.onRow(rd.rule(), s.rowId().orElseThrow(), eventId, rd.table(), rd.hashColumn());
    }

    /**
     * A subject a deciding run decides, keyed on the run's event: a fused row as {@link #evaluation} keys it, a table's
     * row by its id as well (#2409) — the run reads every row under one event.
     */
    private static RowEntryWriter.Evaluation inRun(Reading rd, RowSubject s, long event) {
        if (rd.view() != null) return evaluation(rd, s, event);
        return RowEntryWriter.Evaluation.inRun(rd.rule(), s.rowId().orElseThrow(), event, rd.table(), rd.hashColumn());
    }

    /** How a row Process's rows are read in a batch: its Entity's view, or its table on the holding connection. */
    RowEntryWriter.Rows rows(Reading rd) {
        return rd.view() != null ? fused.rows(rd.view(), rd.tenant())
            : fused.withMembers(RowEntryWriter.tableRows(rd.table(), rd.tenant()), rd.tenant());
    }
}
