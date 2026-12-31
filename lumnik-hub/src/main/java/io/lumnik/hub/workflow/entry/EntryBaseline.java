package io.lumnik.hub.workflow.entry;

import io.lumnik.hub.tenant.PausedTenants;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.EventOutboxRow.Position;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.watch.WatchTransition.Watch.State;
import io.lumnik.hub.workflow.OrderColumn;
import io.lumnik.hub.workflow.WorkflowDataTruth;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowRegistry;
import io.lumnik.hub.workflow.entry.EntryStore.Watch;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * An entry's epoch, from its start to the moment it observes live (#2232, export-on-workflow-entry spec §8). The invariant:
 * every write committed after the baseline's snapshot is evaluated against the baseline, in order, and none the
 * snapshot already holds is evaluated again.
 * <ol>
 *   <li>The baseline waits for the runs in flight on the table once the epoch's start is committed, and only those —
 *   asked in a transaction of their own, before the snapshot's: a chunk that read the row-event gate before that
 *   commit wrote its rows without the carried values, and they are committed then.</li>
 *   <li>One {@code REPEATABLE READ} transaction reads every document's current version and records it, {@code INSIDE},
 *   {@code OUTSIDE} or {@code UNKNOWN}, silently, with the snapshot it read in.</li>
 *   <li>Holding the consumer's cursor, the events the consumer passed while the watch was unknown and the snapshot does
 *   not see are evaluated in order; then the watch observes.</li>
 * </ol>
 * Each tick first asks whether the table can still see a document come back ({@link EntryEpochs#reconcileWriters}),
 * then whether each watch matches its declaration ({@link EntryEpochs#reconcile}).
 */
@ApplicationScoped
public class EntryBaseline {

    private static final Logger LOG = Logger.getLogger(EntryBaseline.class);
    private static final int FETCH = 1000;

    @Inject WorkflowRegistry registry;
    @Inject EntryEpochs epochs;
    @Inject EntryEvaluator evaluator;
    @Inject EntryWriters writers;
    @Inject DynamicTableRegistry tables;
    @Inject EventDeadLetters deadLetters;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final WorkflowManifestParser parser = new WorkflowManifestParser();

    private record Watched(long tenant, String table) {}

    @Scheduled(every = "${lumnik.workflow.entries.baseline-every:10s}", concurrentExecution = SKIP)
    void sweep() {
        TenantContext.runAsSystem(() -> {
            // the tables a Workflow with entries watches, by tenant: only those manifests are parsed
            Map<Long, Set<String>> watched = Jdbc.query(adminDs, "EntryBaseline.tenants", "SELECT DISTINCT tenant_id, "
                    + "on_table FROM core.workflow_manifest WHERE enabled AND entries_key IS NOT NULL AND "
                    + PausedTenants.active("core.workflow_manifest.tenant_id"), ps -> { },
                    rs -> new Watched(rs.getLong(1), rs.getString(2))).stream()
                .collect(Collectors.groupingBy(Watched::tenant, Collectors.mapping(Watched::table, Collectors.toSet())));
            watched.forEach((tenant, onTables) -> {
                for (WorkflowGraph g : registry.withEntries(tenant, onTables::contains)) sweep(tenant, g);
            });
        });
    }

    /**
     * One Workflow listed by the tick. The listing is read before the sweep of every Workflow ahead of it: an apply or a
     * {@code lm workflow rm} may have committed since, or its tenant been paused. So the manifest is read again, under its row lock, and the sweep
     * goes on with the graph as it is now — or not at all.
     */
    void sweep(long tenant, WorkflowGraph listed) {
        try {
            Optional<WorkflowGraph> current = Jdbc.transaction(adminDs, "EntryBaseline.reconcile", c -> {
                Optional<WorkflowGraph> now = Jdbc.queryOne(c, "EntryBaseline.manifest", "SELECT yaml_text FROM "
                        + "core.workflow_manifest WHERE tenant_id = ? AND name = ? AND enabled AND "
                        + PausedTenants.active("core.workflow_manifest.tenant_id") + " FOR SHARE", ps -> {
                        ps.setLong(1, tenant);
                        ps.setString(2, listed.name());
                    }, rs -> rs.getString(1))
                    .flatMap(this::graphOf).filter(graph -> !graph.entries().isEmpty());
                now.ifPresent(graph -> epochs.reconcile(c, tenant, graph));
                return now;
            });
            if (current.isEmpty()) return;
            WorkflowGraph g = current.get();
            epochs.reconcileWriters(tenant, g);
            // only the entries still unknown: an observing one costs no lock
            Set<String> unknown = EntryStore.statesOf(adminDs, tenant).stream()
                .filter(s -> s.workflow().equals(g.name()) && State.UNKNOWN.name().equals(s.state()))
                .map(EntryStore.EntryState::entry).collect(Collectors.toSet());
            for (EntryDef e : g.entries())
                if (unknown.contains(e.name())) takeBaseline(tenant, g, e).ifPresent(s -> catchUp(tenant, g, e, s));
        } catch (RuntimeException ex) {
            LOG.errorf(ex, "workflow entries of '%s' (tenant %d): the sweep failed — tried again next tick",
                listed.name(), tenant);
        }
    }

    /** The stored manifest's graph; empty when it no longer parses (the registry says so when it skips one). */
    private Optional<WorkflowGraph> graphOf(String yaml) {
        try {
            return Optional.of(WorkflowGraph.from(parser.parse(yaml)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Steps 1 and 2: the snapshot of the entry's baseline, when it is taken (now, or already) and its catch-up is due;
     * empty while it waits for a run, or when there is nothing to do.
     */
    Optional<String> takeBaseline(long tenant, WorkflowGraph g, EntryDef e) {
        askAwaited(tenant, g, e);
        return Jdbc.transaction(adminDs, "EntryBaseline.takeBaseline", c -> {
            Jdbc.repeatableRead(c);
            Optional<Watch> locked = EntryStore.lockWatch(c, tenant, g.name(), e.name());
            if (locked.isEmpty() || locked.get().state() != State.UNKNOWN) return Optional.<String>empty();
            Watch w = locked.get();
            // the graph must be the epoch's: a stale one would take, or catch up, an epoch it does not describe
            if (!w.fingerprint().equals(EntryFingerprint.of(g, e))) return Optional.<String>empty();
            if (w.snapshot() != null) return Optional.of(w.snapshot());
            if (w.awaitedRuns() == null || inFlight(c, tenant, w.awaitedRuns())) return Optional.<String>empty();
            String snapshot = Jdbc.queryOne(c, "EntryBaseline.snapshot", "SELECT pg_current_snapshot()::text",
                ps -> { }, rs -> rs.getString(1)).orElseThrow();
            EntryStore.deleteDocs(c, tenant, g.name(), e.name());
            recordCurrentVersions(c, tenant, g, e);
            EntryStore.baselined(c, tenant, g.name(), e.name(), snapshot);
            return Optional.of(snapshot);
        });
    }

    /**
     * Step 1, once per epoch: the runs writing the table now, asked after the epoch's start committed, in a transaction
     * that commits before the baseline's snapshot is taken — so a run not named here had ended before that snapshot.
     */
    private void askAwaited(long tenant, WorkflowGraph g, EntryDef e) {
        Jdbc.transaction(adminDs, "EntryBaseline.askAwaited", c -> {
            Optional<Watch> w = EntryStore.lockWatch(c, tenant, g.name(), e.name());
            if (w.isPresent() && w.get().state() == State.UNKNOWN && w.get().awaitedRuns() == null)
                EntryStore.await(c, tenant, g.name(), e.name(), writers.runsInFlight(tenant, g.table()));
        });
    }

    private static boolean inFlight(Connection c, long tenant, List<UUID> runs) {
        return !runs.isEmpty() && Jdbc.exists(c, "EntryBaseline.inFlight", "SELECT 1 FROM connector.connector_run "
            + "WHERE tenant_id = ? AND id = ANY (?) AND status IN " + EntryWriters.IN_FLIGHT, ps -> {
                ps.setLong(1, tenant);
                ps.setArray(2, ps.getConnection().createArrayOf("uuid", runs.toArray()));
            });
    }

    /**
     * Each document's current version, the last one written (an entry declares no {@code spec.on.order}), recorded
     * silently with its canonical state; the table may not exist yet. A server-side cursor, so a large table is never
     * held in memory, interleaved with the batched inserts on the same transaction.
     */
    private void recordCurrentVersions(Connection c, long tenant, WorkflowGraph g, EntryDef e) throws SQLException {
        if (!WorkflowDataTruth.relationExists(c, g.table())) return;
        String key = quoteIdent(g.key());
        String current = OrderColumn.currentOnTable(null, null, key,
            key + "::text AS k, " + quoteIdent(g.column()) + "::text AS v", g.table(),
            tables.lastFirst(tenant, g.table()),
            " WHERE tenant_id = ? AND " + key + " IS NOT NULL AND btrim(" + key + "::text) <> ''");
        String cursor = "lumnik_entry_baseline_" + Long.toHexString(System.nanoTime());
        try (PreparedStatement declare = c.prepareStatement("DECLARE " + cursor + " NO SCROLL CURSOR FOR " + current);
             PreparedStatement put = c.prepareStatement("INSERT INTO core.workflow_entry_doc (tenant_id, workflow_name, "
                 + "entry_name, doc_digest, doc_key, state, last_state) VALUES (?, ?, ?, ?, ?, ?, ?)");
             Statement fetch = c.createStatement()) {
            declare.setLong(1, tenant);
            declare.execute();
            int read;
            do {
                read = 0;
                try (ResultSet rs = fetch.executeQuery("FETCH " + FETCH + " FROM " + cursor)) {
                    while (rs.next()) {
                        read++;
                        String doc = rs.getString(1);
                        Optional<String> code = g.resolve(rs.getString(2));
                        Verdict v = EntryEvaluation.verdictOf(e, code);
                        put.setLong(1, tenant);
                        put.setString(2, g.name());
                        put.setString(3, e.name());
                        put.setString(4, AuditRecorder.sha256(doc));
                        put.setString(5, doc);
                        put.setString(6, EntryEvaluation.baselineState(v).name());
                        put.setString(7, code.orElse(null));
                        put.addBatch();
                    }
                }
                put.executeBatch();
            } while (read == FETCH);
            fetch.execute("CLOSE " + cursor);
        }
    }

    /** Step 3: the events the consumer passed while the watch was unknown, that the snapshot does not see; then live. */
    void catchUp(long tenant, WorkflowGraph g, EntryDef e, String snapshot) {
        Jdbc.transaction(adminDs, "EntryBaseline.catchUp", c -> {
            // the consumer's cursor, held: no event passes between this catch-up and the watch observing
            Position cursor = Jdbc.queryOne(c, "EntryBaseline.cursor", "SELECT last_xact_id, last_event_id FROM "
                    + "core.event_consumer WHERE consumer_name = ? FOR UPDATE",
                ps -> ps.setString(1, WorkflowEntryConsumer.CONSUMER_NAME),
                rs -> new Position(rs.getLong(1), rs.getLong(2))).orElse(Position.ORIGIN);
            List<String> passed = Jdbc.query(c, "EntryBaseline.passed", "SELECT to_jsonb(o)::text "
                    + "FROM core.event_outbox o WHERE o.tenant_id = ? AND o.event_type = ? AND lower(o.entity) = lower(?) "
                    + "AND o.carried IS NOT NULL AND o.xact_id >= pg_snapshot_xmin(?::pg_snapshot)::text::bigint "
                    + "AND (o.xact_id, o.id) <= (?, ?) "
                    + "AND NOT pg_visible_in_snapshot(o.xact_id::text::xid8, ?::pg_snapshot) ORDER BY o.xact_id, o.id",
                ps -> {
                    ps.setLong(1, tenant);
                    ps.setString(2, RowEventGate.DATA_ROW_CHANGED);
                    ps.setString(3, g.table());
                    ps.setString(4, snapshot);
                    ps.setLong(5, cursor.xact());
                    ps.setLong(6, cursor.id());
                    ps.setString(7, snapshot);
                }, rs -> rs.getString(1));
            for (String row : passed) {
                EventOutboxRow event = EventOutboxRow.restored(row);
                try {
                    evaluator.evaluate(tenant, g, e, event, true);
                } catch (RuntimeException ex) {
                    // as the live consumer keeps it: one event never holds the entry unknown forever; a replay redoes it
                    LOG.errorf(ex, "workflow '%s' failed on event %d in its catch-up — kept as a dead letter", g.name(),
                        event.getId());
                    QuarkusTransaction.requiringNew().run(() -> deadLetters.record(WorkflowEntryConsumer.CONSUMER_NAME,
                        event.getId(), WorkflowEntryConsumer.TARGET_PREFIX + g.name(), ex));
                }
            }
            // observe only the epoch this catch-up read: a restart meanwhile begins another one
            Optional<Watch> w = EntryStore.lockWatch(c, tenant, g.name(), e.name());
            if (w.isPresent() && w.get().state() == State.UNKNOWN && snapshot.equals(w.get().snapshot())
                && w.get().fingerprint().equals(EntryFingerprint.of(g, e)))
                EntryStore.observe(c, tenant, g.name(), e.name());
        });
    }
}
