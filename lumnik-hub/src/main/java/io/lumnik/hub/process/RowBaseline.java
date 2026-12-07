package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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
 *   starts over, its subjects and parked rows forgotten;</li>
 *   <li><b>pages</b> the table or the view in key order, judges each row with the Process's condition and writes
 *   {@code INSIDE} or {@code UNKNOWN} where nothing is kept yet; each page renews the lease, checks the token and keeps
 *   where its read stopped in one statement, so a long baseline never looks dead, a stale one writes nothing, and a
 *   failed page moves nothing: a run that fails resumes after its last committed page;</li>
 *   <li><b>pre-drains</b> the parked subjects a page at a time — the full transition on what each row is now,
 *   decisions allowed — while the evaluations keep parking;</li>
 *   <li><b>flips</b>, in one short transaction holding the watch: the tail parked since, replayed; then
 *   {@code OBSERVING}.</li>
 * </ol>
 * What the baseline's read saw is the starting point; every change after it is evaluated against it, its event
 * processed before the flip (parked, replayed) or after (live).
 */
@ApplicationScoped
public class RowBaseline {

    private static final Logger LOG = Logger.getLogger(RowBaseline.class);

    /** One claim: a watch, the token its writes must carry, and where its read stopped (null: at the start). */
    record Claim(long tenant, UUID process, UUID token, List<String> after) {}

    /** What a step left: more to do, done, or a stale run that must stop (another token is the watch's now). */
    enum Step { MORE, DONE, STALE }

    /** What a row Process reads: its rule, its table, the Entity's view (null for a table), the table's hash column. */
    record Reading(long tenant, ProcessConsumer.Rule rule, String table, FusedRowReader.FusedView view, String hashColumn) {}

    /** A baseline in progress: its claim, what it reads, and where the read is. */
    static final class Run {
        final Claim claim;
        final Reading reading;
        Long afterId;
        FusedRowReader.FusedKey afterKey;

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
     * made again, an Entity's view rebuilt) is dropped, and the claim says so ({@code moved}).
     */
    private static final String CLAIM_SQL = "UPDATE core.process_row_watch w SET baseline_token = gen_random_uuid(), "
        + "leased_until = now() + make_interval(secs => ?), updated_at = now(), baseline_relation = r.relation, "
        + "baseline_after = CASE WHEN w.baseline_relation IS NOT DISTINCT FROM r.relation THEN w.baseline_after END "
        + "FROM (SELECT process_id, tenant_id "
        + "FROM core.process_row_watch WHERE phase = 'BASELINING' AND (leased_until IS NULL OR leased_until < now()) "
        + "AND " + RowWatchStore.ENABLED + " "
        + "AND (?::uuid IS NULL OR process_id = ?::uuid) "
        + "ORDER BY updated_at LIMIT 1 FOR NO KEY UPDATE SKIP LOCKED) pick, LATERAL (SELECT to_regclass(format('%I.%I', "
        + "split_part(m.on_table, '.', 1), substr(m.on_table, strpos(m.on_table, '.') + 1)))::oid AS relation "
        + "FROM core.process_manifest m WHERE m.id = pick.process_id AND m.tenant_id = pick.tenant_id) r "
        + "WHERE w.process_id = pick.process_id AND w.tenant_id = pick.tenant_id "
        + "RETURNING w.tenant_id, w.process_id, w.baseline_token, w.baseline_after, "
        + "old.baseline_relation IS NOT NULL AND old.baseline_relation IS DISTINCT FROM r.relation";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessManifestStore store;
    @Inject FusedRowReader fused;
    @Inject MatchIndexes matchIndexes;
    @Inject DynamicTableRegistry tables;
    @Inject ObjectMapper json;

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
                run(start(claim.get()));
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
            boolean[] moved = {false};
            Optional<Claim> claim = Jdbc.queryOne(c, "RowBaseline.claim", CLAIM_SQL, ps -> {
                    ps.setLong(1, lease.toSeconds());
                    ps.setObject(2, process);
                    ps.setObject(3, process);
                },
                rs -> {
                    moved[0] = rs.getBoolean(5);
                    return new Claim(rs.getLong(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        texts(rs.getArray(4)));
                });
            // what was read and parked was of the other relation: the baseline starts over, as after a reset
            if (moved[0]) claim.ifPresent(cl -> RowWatchStore.restart(c, cl.tenant(), cl.process()));
            return claim;
        });
    }

    /** A text array as a list, its nulls kept; null for none. */
    private static List<String> texts(Array a) throws SQLException {
        return a == null ? null : Arrays.asList((String[]) a.getArray());
    }

    /** The claimed watch's baseline, after the last row a committed page read (#2292), or from its start. */
    Run start(Claim cl) {
        Run r = new Run(cl, reading(cl.tenant(), cl.process()));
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
        FusedRowReader.FusedView view = entity == null ? null : new FusedRowReader.FusedView(p.onTable(), entity.match(),
            EntityViewCompiler.matchColumnTypes(entity, fused.catalog(entity)));
        return new Reading(tenant, ProcessConsumer.Rule.of(p), p.onTable(), view,
            view == null ? tables.rowHashColumn(tenant, p.onTable()) : null);
    }

    /** One page of the read, judged and written where nothing is kept; the lease renewed, the token checked. */
    Step page(Run r) {
        Reading rd = r.reading;
        List<Judged> page = rd.view() != null ? viewPage(r) : tablePage(r);
        Map<RowSubject, State> judged = new LinkedHashMap<>();
        for (Judged j : page) {
            switch (ProcessRuleEvaluator.verdict(j.content(), rd.rule().conds())) {
                case TRUE -> judged.put(j.subject(), State.INSIDE);
                case UNKNOWN -> judged.put(j.subject(), State.UNKNOWN);
                case FALSE -> { }
            }
        }
        return Jdbc.transaction(adminDs, "RowBaseline.page", c -> {
            if (!RowWatchStore.renew(c, rd.tenant(), r.claim.process(), r.claim.token(), lease, r.position()))
                return Step.STALE;
            RowWatchStore.baseline(c, rd.tenant(), r.claim.process(), judged);
            return page.size() < pageSize ? Step.DONE : Step.MORE;
        });
    }

    /** A row read: its subject, and its content as an evaluation reads it. */
    private record Judged(RowSubject subject, Map<String, Object> content) {}

    private List<Judged> viewPage(Run r) {
        List<Judged> out = new ArrayList<>();
        for (FusedRowReader.Fused f : fused.page(r.reading.view(), r.afterKey, pageSize, r.reading.tenant())) {
            out.add(new Judged(RowSubject.ofMatch(f.key().values()), f.content()));
            r.afterKey = f.key();
        }
        return out;
    }

    private List<Judged> tablePage(Run r) {
        long after = r.afterId == null ? 0 : r.afterId;
        List<Map<String, Object>> rows = Jdbc.query(adminDs, "RowBaseline.tablePage", "SELECT * FROM "
                + quoteTable(r.reading.table()) + " WHERE tenant_id = ? AND id > ? ORDER BY id LIMIT ?",
            ps -> {
                ps.setLong(1, r.reading.tenant());
                ps.setLong(2, after);
                ps.setInt(3, pageSize);
            }, SourceRows::toMap);
        List<Judged> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            out.add(new Judged(RowSubject.ofRow(id), row));
            r.afterId = id;
        }
        return out;
    }

    /** A page of the parked subjects replayed, while the evaluations keep parking. */
    Step drain(Run r) {
        return Jdbc.transaction(adminDs, "RowBaseline.drain", c -> {
            if (!RowWatchStore.renew(c, r.reading.tenant(), r.claim.process(), r.claim.token(), lease, null))
                return Step.STALE;
            return replay(c, r, pageSize) < pageSize ? Step.DONE : Step.MORE;
        });
    }

    /** The tail parked since the last page, replayed under the watch's lock; then the Process observes. */
    Step flip(Run r) {
        boolean flipped = Jdbc.transaction(adminDs, "RowBaseline.flip", c -> {
            Optional<RowWatchStore.Watch> w = RowWatchStore.lock(c, r.reading.tenant(), r.claim.process());
            if (w.isEmpty() || w.get().phase() != RowWatchStore.Phase.BASELINING
                || !w.get().token().equals(r.claim.token())) return false;
            while (replay(c, r, pageSize) == pageSize) {
                // the watch is held: nothing parks meanwhile, so the tail ends
            }
            return RowWatchStore.observe(c, r.reading.tenant(), r.claim.process(), r.claim.token());
        });
        return flipped ? Step.DONE : Step.STALE;
    }

    /**
     * Up to {@code limit} parked subjects, taken off the parking first (an evaluation that parks one again meanwhile
     * waits, then parks it anew), held, their rows read once, each evaluated on what its row is then; a row gone is
     * outside. Held as every holder of several holds them ({@link RowEntryWriter#decide}): two never wait on each other
     * in a circle.
     */
    private int replay(Connection c, Run r, int limit) throws SQLException {
        Reading rd = r.reading;
        UUID process = r.claim.process();
        List<Parked> parked = RowWatchStore.unpark(c, rd.tenant(), process, limit);
        if (parked.isEmpty()) return 0;
        // the rule as it is stored now, as a live evaluation asks it (#2291): one re-applied meanwhile decides with its
        // stored rule, one turned off or gone decides nothing (its next enable takes a new baseline)
        Optional<ProcessConsumer.Rule> rule = RowWatchStore.revision(c, rd.tenant(), process)
            .flatMap(now -> RowEntryWriter.storedRule(c, rd.tenant(), process, rd.rule(), now));
        if (rule.isEmpty()) return parked.size();
        RowEntryWriter.decide(c, json, rd.tenant(), parked.stream()
            .map(p -> new RowEntryWriter.Held(process, evaluation(rd, p).under(rule.get()))).toList(), rows(rd));
        return parked.size();
    }

    /** A parked subject's evaluation, keyed as the live one of its event would have been. */
    private static RowEntryWriter.Evaluation evaluation(Reading rd, Parked p) {
        if (rd.view() != null)
            return RowEntryWriter.Evaluation.onFused(rd.rule(), p.subject().fusedKey().orElseThrow(), p.eventId(), rd.table());
        return RowEntryWriter.Evaluation.onRow(rd.rule(), p.subject().rowId().orElseThrow(), p.eventId(), rd.table(),
            rd.hashColumn());
    }

    /** How a row Process's rows are read in a batch: its Entity's view, or its table on the holding connection. */
    RowEntryWriter.Rows rows(Reading rd) {
        return rd.view() != null ? fused.rows(rd.view(), rd.tenant()) : RowEntryWriter.tableRows(rd.table(), rd.tenant());
    }
}
