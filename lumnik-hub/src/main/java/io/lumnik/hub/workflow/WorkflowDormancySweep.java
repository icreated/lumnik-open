package io.lumnik.hub.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.entity.TableScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.event.DecisionOutbox;
import io.lumnik.hub.event.DecisionOutbox.Decision;
import io.lumnik.hub.event.OutboxKey;

import static io.lumnik.hub.workflow.WorkflowManifestParser.trimmedSql;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.workflow.WorkflowManifestParser.norm;
import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * The dormancy sweep — the memory of the breathing, read on a clock. For each enabled
 * workflow declaring dormancy: latest version per business key from the dynamic table,
 * reconciled against the observation ledger (V33); non-terminal + observed unchanged past
 * the declared threshold + not yet alerted → one decision.dormant.<workflow> outbox event.
 *
 * <p>Cold start is honest: the first sweep records "since now" for everything — nothing can
 * be dormant before the threshold elapses from OUR first observation. All claims are
 * observation-relative; the hub cannot know what happened before its first breath.
 *
 * <p>A table is read on the admin DS (transactions=disabled — plain JDBC, the #200 lesson). A fused view (#1588)
 * carries no {@code tenant_id}, so it is read on the readonly DS under the tenant, one short transaction per page,
 * as the due sweep reads it.
 * Per-workflow fail-closed: one broken declaration logs and never blocks the others.
 */
@ApplicationScoped
public class WorkflowDormancySweep {

    private static final Logger LOG = Logger.getLogger(WorkflowDormancySweep.class);

    /** Rows the sweep holds at a time: the hub's heap does not depend on how many documents a workflow has. */
    private static final int PAGE = 1_000;
    /** Rows fetched per page (on a fused view a key is never cut, so a page may hold one more key's rows); changed only
     *  by {@link #pageRows}, for the ITs that need a page's end within a few documents. */
    private volatile int pageRows = PAGE;
    private volatile Runnable beforeRead = () -> {};
    private volatile Runnable afterRead = () -> {};
    private volatile Runnable afterPage = () -> {};

    /**
     * The SQLSTATEs that mean <em>the declaration outran the data</em>: the trigger table is gone
     * (42P01), or the status/key column is (42703 — a dropped column, or a {@code spec.on.key}
     * typo, which applies with a clean 200 and only ever shows up here).
     *
     * <p>Two codes, named one by one rather than the whole 42 class. A syntax error is also class
     * 42, and one of those would be OUR defect in the statement this class builds — the last thing
     * that should go quiet.
     */
    private static final Map<String, String> DECLARATION_OUTRAN_DATA = Map.of(
        "42P01", "the table no longer exists",
        "42703", "a declared column no longer exists");

    /** What has already been said, so a standing condition is said ONCE ({@link WorkflowConditions}). */
    private final WorkflowConditions conditions = new WorkflowConditions(LOG, "dormancy");

    @Inject WorkflowSourceHealth sourceHealth;
    @Inject WorkflowRegistry registry;
    @Inject DynamicTableRegistry tables;
    @Inject WorkflowObservationStore observations;
    @Inject ObjectMapper json;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** The catalog as the readonly role sees it, for spec.on.order (#1588) — the role the apply door asks as. */
    @Inject
    @DataSource("readonly")
    AgroalDataSource readonlyDs;

    @Scheduled(every = "${lumnik.workflow.sweep.every:15m}", concurrentExecution = SKIP)
    void tick() {
        sweepNow();
    }

    public void sweepNow() {
        Set<String> swept = new HashSet<>();
        for (long tenant : WorkflowConditions.tenants(adminDs)) {
            for (WorkflowRegistry.Watched w : registry.allParsable(tenant)) {
                WorkflowGraph g = w.graph();
                if (g.dormancy() == null || g.key() == null) continue;
                swept.add(WorkflowConditions.workflowOf(tenant, g.name()));
                try {
                    WorkflowConditions.Standing standing = WorkflowConditions.standing(adminDs, tenant);
                    if (standing.paused()) continue;   // #2869: what was said stays said
                    if (conditions.leftItsScope(adminDs, tenant, g)) {
                        suspendAll(tenant, w);
                        continue;
                    }
                    if (CitedColumns.rebuiltOnce(() -> sweepOne(tenant, w, standing.resumed()))) noteSweepSucceeded(tenant, g);
                } catch (RuntimeException e) {
                    // fail-closed per workflow: never let one broken declaration stop the rest
                    noteSweepFailed(tenant, g, e);
                }
            }
        }
        conditions.forgetUnswept(swept);
    }

    /** The table is out of the scope: no threshold counts this time, on the memory of the Workflow read only. */
    private void suspendAll(long tenant, WorkflowRegistry.Watched w) {
        Jdbc.transaction(adminDs, "WorkflowDormancySweep.suspendAll", c -> {
            if (WorkflowMemory.watched(c, tenant, w.graph().name(), w.guard()))
                observations.suspendAll(c, tenant, w.graph().name(), Instant.now());
        });
    }

    /**
     * What a failed tick says. A declaration the schema no longer matches gets ONE line and then
     * silence; everything else keeps the error it always had, on every tick.
     *
     * <p>The entities campaign of 2026-09-12 deleted a connector under a live kind:Workflow and the
     * sweep logged the same ERROR every fifteen minutes from then on, with no delete for a workflow
     * to make it stop (#492). A missing table is not an incident that repeats — it is a state, and a
     * state is worth saying once.
     *
     * <p>A statement timeout, a revoked grant, an exhausted pool stay loud on purpose: those are
     * transient or operational, an operator is meant to see them recur, and standing down from them
     * would make this fix the reason the next outage passed unnoticed.
     *
     * <p>Package-private for {@code WorkflowDormancySweepQuietTest}.
     */
    void noteSweepFailed(long tenant, WorkflowGraph g, RuntimeException e) {
        String sqlState = Jdbc.sqlStateOf(e);
        if (sqlState == null || !DECLARATION_OUTRAN_DATA.containsKey(sqlState)) {
            LOG.errorf(e, "dormancy sweep failed for tenant %d workflow %s — skipped",
                tenant, g.name());
            return;
        }
        standDownFor(tenant, g, sqlState);
    }

    /** The declaration outran the data: said once per (tenant, workflow), again only when the SQLSTATE changes. */
    private void standDownFor(long tenant, WorkflowGraph g, String sqlState) {
        // Comparing against the PREVIOUS value is what makes a condition that CHANGES (the table
        // came back, but spec.on.key now names a column that is not there) news again instead of
        // being swallowed as "already said" — a_condition_that_changes_is_news_again pins it, and
        // two_tenants_of_the_same_workflow_name_are_two_conditions pins the other half.
        //
        // What is in the key and what is in the value is stated once, in WorkflowConditions. Two rounds
        // of review went on this line because it re-described that memory from recollection and drifted
        // both times; the description that stays right is the one next to the declaration.
        if (!conditions.holds(tenant, g.name(), WorkflowConditions.DECLARATION, sqlState)) return;
        LOG.warnf("dormancy sweep standing down for tenant %d workflow %s: %s (%s.%s, SQLSTATE %s)."
            + " Nothing further will be logged for it until the sweep succeeds again — re-ingest the"
            + " source, or re-apply the workflow against a table that exists.",
            tenant, g.name(), DECLARATION_OUTRAN_DATA.get(sqlState), g.table(), g.column(), sqlState);
    }

    /**
     * A tick that worked. Silent, unless it is the one that ends a stand-down — re-ingesting the
     * source recreates the table and the sweep resumes by itself, which is worth exactly one line.
     * Clearing the mark also re-arms the warning, so a second disappearance is said again instead
     * of inheriting the first one's silence.
     */
    void noteSweepSucceeded(long tenant, WorkflowGraph g) {
        if (conditions.cleared(tenant, g.name(), WorkflowConditions.DECLARATION)) {
            LOG.infof("dormancy sweep resumed for tenant %d workflow %s — %s.%s is readable again",
                tenant, g.name(), g.table(), g.column());
        }
    }

    /** Runs after the catalog is read and before the statement: an IT drops a column there. */
    void beforeRead(Runnable r) {
        beforeRead = r;
    }

    /** Runs after the documents are read and before they are reconciled: an IT lands a newer row there. */
    void afterRead(Runnable r) {
        afterRead = r;
    }

    /** Runs after each page, whether it had anything to write: an IT removes or re-applies the Workflow there. */
    void afterPage(Runnable r) {
        afterPage = r;
    }

    /**
     * One document of a page: its current state, the columns its decision cites, and the ledger's entry for it, null
     * when it was never seen. {@code readable}: false when its current version cannot be told, so it is only suspended.
     */
    private record Seen(String key, String raw, Map<String, Object> context, WorkflowObservationStore.Observation obs,
                        boolean readable) {

        static Seen unreadable(String key, WorkflowObservationStore.Observation obs) {
            return new Seen(key, null, Map.of(), obs, false);
        }
    }

    /**
     * One workflow's tick. False when its relation is not there, so the stand-down this says is not cleared at once
     * by {@link #noteSweepSucceeded}.
     */
    private boolean sweepOne(long tenant, WorkflowRegistry.Watched w, Instant resumed) {
        WorkflowGraph g = w.graph();
        Instant now = Instant.now();
        OrderColumn order = null;
        if (g.order() == null) {
            conditions.releaseOrder(tenant, g.name());
        } else {
            switch (OrderColumn.forSweep(readonlyDs, conditions, tenant, g)) {
                case OrderColumn.Orders o -> order = o.kind();
                case OrderColumn.Refused r -> {
                    return true;   // stood down on the order: nothing is read, nothing is suspended
                }
                case OrderColumn.RelationMissing m -> {
                    standDownFor(tenant, g, "42P01");
                    return false;
                }
            }
        }
        CitedColumns context = CitedColumns.of(readonlyDs, conditions, tenant, g, g.dormancy().columns());
        Supplier<Map<String, Object>> health = sourceHealth.once(tenant, g, now, conditions);
        beforeRead.run();
        if (g.onFusedView()) {
            sweepView(tenant, w, order, context, now, resumed, health);
            return true;
        }

        // A name of its own per sweep: a cursor that failed to close can then never collide with
        // the next DECLARE on the same pooled connection.
        String cursor = "lumnik_dormancy_" + Long.toHexString(System.nanoTime());
        KeySample unreadable = new KeySample();
        try (Connection c = adminDs.getConnection()) {
            declareStream(c, cursor, tenant, g, order, context);
            afterRead.run();   // the held cursor is materialised: what lands now is not in it
            int ledger = 4 + context.columns().size();
            try (Statement st = c.createStatement()) {
                int rows;
                do {
                    // the ledger is read in the scope too: no page is reconciled once the table has left it (#2761)
                    if (conditions.leftItsScope(adminDs, tenant, g)) return true;
                    rows = 0;
                    List<Seen> page = new ArrayList<>();
                    try (ResultSet rs = st.executeQuery("FETCH FORWARD " + pageRows + " FROM " + cursor)) {
                        while (rs.next()) {
                            rows++;
                            if (rs.getBoolean(3)) unreadable.add(rs.getString(1));
                            read(tenant, g, context, rs, ledger).ifPresent(page::add);
                        }
                    }
                    if (!write(tenant, w, page, now, resumed, health)) return true;
                } while (rows == pageRows);
            } finally {
                closeStream(c, cursor);
            }
        } catch (SQLException e) {
            throw new RuntimeException(Jdbc.failureText("WorkflowDormancySweep.sweepOne", e), e);
        }
        conditions.noteKeys(tenant, g.name(), WorkflowConditions.UNREADABLE, unreadable,
            WorkflowConditions.UNREADABLE_WHY);
        // a table breaks every tie by its ingestion: nothing on it is ambiguous, whatever a view said before
        conditions.noteKeys(tenant, g.name(), WorkflowConditions.AMBIGUOUS, new KeySample(),
            WorkflowConditions.AMBIGUOUS_WHY);
        return true;
    }

    /**
     * A fused view's documents, a page of whole keys at a time ({@link ViewDocuments}), each page read on the
     * readonly datasource under the tenant: the view carries no {@code tenant_id}, and no cursor stays open on it.
     * The page's share of the ledger is read and written on the admin datasource.
     */
    private void sweepView(long tenant, WorkflowRegistry.Watched w, OrderColumn order, CitedColumns context,
                           Instant now, Instant resumed, Supplier<Map<String, Object>> health) {
        WorkflowGraph g = w.graph();
        KeySample unreadable = new KeySample();
        KeySample ambiguous = new KeySample();
        ViewDocuments.forEachPage(readonlyDs, tenant, g, order, false, context.expressions(), pageRows, page -> {
            if (!page.isEmpty()) afterRead.run();
            if (conditions.leftItsScope(adminDs, tenant, g)) return;   // as below, page by page
            Map<String, WorkflowObservationStore.Observation> ledger =
                observations.load(tenant, g.name(), page.stream().map(ViewDocuments.Document::key).toList());
            List<Seen> seen = new ArrayList<>();
            for (ViewDocuments.Document d : page) {
                WorkflowObservationStore.Observation obs = ledger.get(d.key());
                switch (ViewDocuments.decide(d, r -> norm(resolve(g, r.raw())))) {
                    case ViewDocuments.Current cur ->
                        seen.add(new Seen(d.key(), cur.row().raw(), context.read(cur.row().extra(), 0), obs, true));
                    case ViewDocuments.Unreadable u -> {
                        unreadable.add(d.key());
                        seen.add(Seen.unreadable(d.key(), obs));
                    }
                    case ViewDocuments.Ambiguous a -> {
                        ambiguous.add(d.key());
                        seen.add(Seen.unreadable(d.key(), obs));
                    }
                }
            }
            write(tenant, w, seen, now, resumed, health);
        });
        conditions.noteKeys(tenant, g.name(), WorkflowConditions.UNREADABLE, unreadable,
            WorkflowConditions.UNREADABLE_WHY);
        conditions.noteKeys(tenant, g.name(), WorkflowConditions.AMBIGUOUS, ambiguous, WorkflowConditions.AMBIGUOUS_WHY);
    }

    /** Rows per page; package-private for the ITs that need a page's end within a few documents. */
    void pageRows(int rows) {
        pageRows = rows;
    }

    /** One row of the stream, with the ledger's entry for it. One that cannot be read is said and left out, never the page. */
    private static Optional<Seen> read(long tenant, WorkflowGraph g, CitedColumns context, ResultSet rs, int ledger)
        throws SQLException {
        String key = rs.getString(1);
        try {
            // doc_key is NULL when the LEFT JOIN found no ledger entry: a document seen for the first time
            WorkflowObservationStore.Observation obs = rs.getString(ledger) == null ? null
                : WorkflowObservationStore.Observation.fromRow(rs, ledger);
            return Optional.of(rs.getBoolean(3) ? Seen.unreadable(key, obs)
                : new Seen(key, rs.getString(2), context.read(rs, 4), obs, true));
        } catch (RuntimeException e) {
            skipped(tenant, g, key, e);
            return Optional.empty();
        }
    }

    private static void skipped(long tenant, WorkflowGraph g, String key, RuntimeException e) {
        LOG.warnf(e, "dormancy: document skipped (tenant %d, workflow %s, key %s)", tenant, g.name(), key);
    }

    /** What a page must write of a document; most documents of most ticks need nothing. */
    private enum Step { FIRST_SEEN, MOVED, RELABELLED, DORMANT, SUSPENDED }

    /** A document to write: the declared code of its state now, and what the ledger's entry means, null when it has none. */
    private record Todo(Seen seen, Step step, String state, String held) {}

    /** What {@code d} needs, empty when the ledger already says it. */
    private static Optional<Todo> todo(WorkflowGraph g, Seen d, Instant now, boolean watchedLongEnough) {
        WorkflowObservationStore.Observation obs = d.obs();
        if (!d.readable()) return obs == null ? Optional.empty() : Optional.of(new Todo(d, Step.SUSPENDED, null, null));
        String state = resolve(g, d.raw());
        if (obs == null) return Optional.of(new Todo(d, Step.FIRST_SEEN, state, null));
        // Compare normalized, not raw: an undeclared value (resolve() left it raw) can
        // reappear with different casing/whitespace on a later ingest ("EN LITIGE" vs
        // "en litige ") — that is dirty data, not movement, and must not reset `since`
        // or clear the alert flag. The stored value itself stays whatever was observed.
        // And compare under the CURRENT declaration (#1367): a raw value the integrator has
        // since declared as an alias is a new meaning, not a movement — relabel, keep the clock.
        String held = resolve(g, obs.state());
        if (!norm(held).equals(norm(state))) return Optional.of(new Todo(d, Step.MOVED, state, held));
        if (watchedLongEnough && obs.alertedAt() == null && now.isAfter(obs.since().plus(g.dormancy().duration())) && !terminal(g, state))
            return Optional.of(new Todo(d, Step.DORMANT, state, held));
        return held.equals(obs.state()) ? Optional.empty() : Optional.of(new Todo(d, Step.RELABELLED, state, held));
    }

    private static boolean terminal(WorkflowGraph g, String state) {
        return g.states().stream().anyMatch(s -> s.terminal() && norm(s.code()).equals(norm(state)));
    }

    /** Writes what the page needs, false when nothing more is to be written: see {@link #writeAll}. */
    private boolean write(long tenant, WorkflowRegistry.Watched w, List<Seen> page, Instant now, Instant resumed,
                          Supplier<Map<String, Object>> health) {
        // #2869: not watched while its tenant was paused: the threshold counts from the return
        boolean watchedLongEnough = resumed == null || now.isAfter(resumed.plus(w.graph().dormancy().duration()));
        List<Todo> todo = page.stream().map(d -> todo(w.graph(), d, now, watchedLongEnough)).flatMap(Optional::stream).toList();
        if (!todo.isEmpty() && !writeAll(tenant, w, todo, now, health)) return false;
        afterPage.run();
        return true;
    }

    /**
     * Writes these documents in one transaction, which holds the Workflow (#2743): a removal or an apply waits for it, and
     * none is written after it, whatever took the name since. False when the Workflow this sweep read is gone, off or
     * changed, or its table out of its scope: nothing was written, and nothing more is to be.
     *
     * <p>When it fails, the documents are written again one at a time, the project's per-row DLQ posture: a poison key is
     * said and skipped. Escaping, it would abandon every document after it — the same ones, on every tick.
     */
    private boolean writeAll(long tenant, WorkflowRegistry.Watched w, List<Todo> todo, Instant now,
                             Supplier<Map<String, Object>> health) {
        WorkflowGraph g = w.graph();
        try {
            // the sources' health judges, locks and commits of its own: asked before the transaction
            if (todo.stream().anyMatch(t -> t.step() == Step.DORMANT)) health.get();
            return Jdbc.transaction(adminDs, "WorkflowDormancySweep.write", (Jdbc.TxFunction<Boolean>) c -> {
                // asked first, before the Workflow's row: an Entity's apply takes its own, then the Workflows' (#2761)
                if (!TableScope.held(c, tenant, g.scope(), g.table())) return false;
                if (!WorkflowMemory.watched(c, tenant, g.name(), w.guard())) return false;
                Map<String, String> firstSeen = new LinkedHashMap<>();
                List<String> suspended = new ArrayList<>();
                for (Todo t : todo) {
                    String key = t.seen().key();
                    switch (t.step()) {
                        case FIRST_SEEN -> firstSeen.put(key, t.state());
                        case SUSPENDED -> suspended.add(key);
                        case MOVED -> observations.recordTransition(c, tenant, g.name(), key, t.held(), t.state(), now);
                        case RELABELLED -> observations.relabel(c, tenant, g.name(), key, t.held());
                        case DORMANT -> {
                            WorkflowObservationStore.Observation obs = t.seen().obs();
                            if (!t.held().equals(obs.state())) observations.relabel(c, tenant, g.name(), key, t.held());
                            emit(c, tenant, g, obs.withState(t.held()), t.seen().context(), health);
                            observations.markAlerted(c, tenant, g.name(), key, now);
                        }
                    }
                }
                observations.insertNew(c, tenant, g.name(), firstSeen, now);
                observations.suspend(c, tenant, g.name(), suspended, now);
                return true;
            });
        } catch (RuntimeException e) {
            if (todo.size() == 1) {
                skipped(tenant, g, todo.getFirst().seen().key(), e);
                return true;
            }
            for (Todo t : todo) if (!writeAll(tenant, w, List.of(t), now, health)) return false;
            return true;
        }
    }

    /** The raw column value resolved to its declared code via trim+lowercase aliases;
     *  kept raw when undeclared — an undeclared value cannot be terminal, so a document
     *  sleeping in an unknown state is detectable. That is the sickest dossier there is. */
    static String resolve(WorkflowGraph g, String raw) {
        return g.resolve(raw).orElse(raw);
    }

    /**
     * Opens the sweep's stream: every document of the workflow with its latest raw state, joined to
     * its ledger entry, as a cursor the DATABASE holds. The hub reads it {@link #pageRows} rows at a
     * time, so its heap does not grow with the number of documents (#905).
     *
     * <p>{@code WITH HOLD} is the point, not decoration; {@code setFetchSize}, which the other
     * streamers use, is not enough here. A plain cursor lives inside its transaction, and that
     * transaction would keep a lock on the source table for as long as the documents take to
     * reconcile — and ingestion issues
     * {@code ALTER TABLE … ADD COLUMN IF NOT EXISTS}, which waits for ACCESS EXCLUSIVE and stalls
     * every later reader behind itself. A held cursor is materialised when its statement commits and
     * the lock goes with it: the table is locked for the database's own read of it (the sort and the
     * copy of the result, which grow with the table), and no longer for the reconciliation, which
     * writes one document at a time and is the slower half.
     */
    private void declareStream(Connection c, String cursor, long tenant, WorkflowGraph g, OrderColumn order,
                               CitedColumns context) throws SQLException {
        // JDBC cannot bind an identifier, so each one is interpolated QUOTED — the escaping is the
        // guard, and the name is whatever the source called it ("Statut Commande", "N° Commande").
        // Bare, those are not a miss but a SYNTAX ERROR, and the per-workflow net above would
        // swallow it as a logged skip: a declared dormancy that never fires, on every tick, forever.
        String key = quoteIdent(g.key());
        String column = quoteIdent(g.column());
        String current = OrderColumn.currentOnTable(order, order == null ? null : quoteIdent(g.order()), key,
            key + "::text AS k, " + column + "::text AS v" + context.projected(), g.table(),
            tables.lastFirst(tenant, g.table()),
            " WHERE tenant_id = ? AND " + key + " IS NOT NULL AND btrim(" + key + "::text) <> '' AND " + column
                + " IS NOT NULL AND " + trimmedSql(column + "::text") + " <> ''");
        String sql = "DECLARE " + cursor + " CURSOR WITH HOLD FOR "
            + "SELECT s.k, s.v, s.unreadable" + context.carried() + ", " + WorkflowObservationStore.Observation.columns("o.")
            + " FROM ("
            + current + ") s "
            + "LEFT JOIN core.workflow_observation o "
            + "ON o.tenant_id = ? AND o.workflow_name = ? AND o.doc_key = s.k";
        // The DECLARE must commit by itself: inside a transaction left open it would keep the table
        // locked, whatever WITH HOLD says. Said here rather than assumed of the pool.
        c.setAutoCommit(true);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, tenant);
            ps.setLong(2, tenant);
            ps.setString(3, g.name());
            ps.execute();
        }
    }

    /** A held cursor outlives its transaction, so it is closed here, not left to the pool's next borrower. */
    private void closeStream(Connection c, String cursor) {
        try (Statement st = c.createStatement()) {
            st.execute("CLOSE " + cursor);
        } catch (SQLException e) {
            LOG.warnf(e, "dormancy: could not close cursor %s — it stays on that session until the session ends", cursor);
        }
    }

    /** The decision, with the columns of the version it is about: in the sentence when cited, in {@code fields}
     *  when cited or declared — absent when neither, so a workflow that cites nothing sends the payload of before. */
    private void emit(Connection c, long tenant, WorkflowGraph g, WorkflowObservationStore.Observation obs,
                      Map<String, Object> context, Supplier<Map<String, Object>> health) {
        String message = DormancyMessage.render(g, obs, context);
        String payload;
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("message", message);
            p.put("workflow", g.name());
            p.put("doc_key", obs.docKey());
            p.put("state", obs.state());
            p.put("since", obs.since().toString());
            p.put("first_observed_at", obs.firstObservedAt().toString());
            p.put("threshold", g.dormancy().after());
            if (!context.isEmpty()) p.put("fields", DecisionContext.fields(context));
            Map<String, Object> evidence = DecisionContext.evidence(g, p, "since", "first_observed_at", "threshold");
            evidence.put("source_health", health.get());
            p.put("evidence", evidence);
            payload = json.writeValueAsString(p);
        } catch (Exception e) {
            throw new RuntimeException("WorkflowDormancySweep.emit: payload build failed", e);
        }
        Decision decision = new Decision(tenant,
            DecisionOutbox.DECISION_PREFIX + "dormant." + g.name(), "workflow:" + g.name(), g.table(),
            OutboxKey.bounded(obs.docKey()), payload,
            OutboxKey.bounded("dormant:" + g.name() + ":" + obs.docKey() + ":" + obs.since().toEpochMilli()),
            List.of(g.scope()));   // born in its scope (#2294)
        DecisionOutbox.emit(c, "WorkflowDormancySweep.emit", decision);
    }

}
