package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.event.EventOutboxRow.Position;
import io.lumnik.hub.workflow.entry.EntryWriters;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Whether the kind:Process policies have evaluated the rows a run wrote (#1351) — the barrier a
 * script needs before reading "no new decision" as "no decision", without reading the outbox.
 *
 * <p>Two marks, neither a clock (V76). The run's {@code outbox_high_water}, recorded when it ends:
 * the {@code process} consumer has read its rows once its cursor reaches it. The mark is the
 * tenant's, so the answer can come late, never early. And the run's {@code process_set}, recorded
 * when it starts: the cursor says the rows were read, not by which Processes, so the answer is about
 * the processes reading the run's table only while their fingerprint is the one the run started
 * under. Which tables those are is taken once, at the start ({@code process_readers}, V139, #2391),
 * and every read compares over the same ones: a Process on another table is none of them, and an
 * Entity applied later does not turn a final answer into another. A row the cursor passed but a Process holds parked
 * (its watch baselining: a reset, a clock's run, #2409) is not decided yet, so the run is not evaluated while a Process
 * on its readers holds any (#2422), nor while one it passed waits since the tenant's pause (#2869): late again, never early. Only the boolean leaves the hub, never an outbox id.
 */
@ApplicationScoped
public class RunEvaluation {

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Inject ProcessManifestStore processes;
    @Inject EntityProcessTargets targets;

    /**
     * The tables whose processes read a run of {@code endpoint}, as they stand now (#2391): what its start records in
     * {@code process_readers}, and binds into its fingerprint. Null when the table it writes is not known: every row
     * process of the tenant.
     */
    public List<String> readersAtStart(Connector c, ConnectorEndpoint endpoint) {
        String table = EntryWriters.tableOf(c, endpoint);
        return table == null ? null : targets.readersOf(c.getTenantId(), table);
    }

    /** The processes on {@code readers} as one value; null readers: every row process of the tenant. */
    public ProcessManifestStore.ProcessSet processSet(long tenantId, List<String> readers) {
        return processes.processSet(tenantId, readers);
    }

    /** What one request needs for every run it returns: the cursor, and one read per list of readers its runs hold. */
    public Snapshot snapshot(long tenantId) {
        // A plain read, not OutboxSweeper's em.find: that one takes the row lock the sweep holds.
        Position cursor = Jdbc.queryOne(adminDs, "RunEvaluation.cursor",
                "SELECT last_xact_id, last_event_id FROM core.event_consumer WHERE consumer_name = ?",
                ps -> ps.setString(1, ProcessConsumer.CONSUMER_NAME),
                rs -> new Position(rs.getLong(1), rs.getLong(2))).orElse(Position.ORIGIN);
        // One read of each per distinct list of readers on the page, kept for the request; a null key: every row process.
        Map<List<String>, ProcessManifestStore.ProcessSet> byReaders = new HashMap<>();
        Map<List<String>, Boolean> parkedByReaders = new HashMap<>();
        boolean held = held(tenantId);
        return new Snapshot(readers -> byReaders.computeIfAbsent(readers, r -> processSet(tenantId, r)),
            readers -> parkedByReaders.computeIfAbsent(readers, r -> held || processes.anyParked(tenantId, r)), cursor);
    }

    /** Whether events of the tenant still wait since its pause (#2869): the cursor has passed them, and no process read them. */
    private boolean held(long tenantId) {
        return Jdbc.exists(adminDs, "RunEvaluation.held", "SELECT 1 FROM core.event_held WHERE consumer_name = ? AND tenant_id = ?", ps -> {
            ps.setString(1, ProcessConsumer.CONSUMER_NAME);
            ps.setLong(2, tenantId);
        });
    }

    /**
     * The cursor and the run's mark are places in the outbox's reading order, (xact_id, id) — V85. {@code processes}
     * gives the processes on a run's stored {@code process_readers} as they stand now; {@code parked}, whether one of
     * them holds a subject parked.
     */
    public record Snapshot(Function<List<String>, ProcessManifestStore.ProcessSet> processes,
                           Function<List<String>, Boolean> parked, Position cursor) {
        /**
         * {@code null} when no enabled Process reads the run's table (nothing to evaluate — never claim an
         * evaluation that did not happen), when those processes changed since the run started (one may
         * never have seen the rows), or when the run predates V76; {@code false} while the run is
         * queued or writing.
         */
        public Boolean evaluated(ConnectorRun run) {
            ProcessManifestStore.ProcessSet readers = processes.apply(run.getProcessReaders());
            if (!readers.anyEnabled()) return null;
            if (run.getStartedAt() == null) return false;
            if (!readers.fingerprint().equals(run.getProcessSet())) return null;
            if (run.getEndedAt() == null) return false;
            if (run.getOutboxHighWater() == null) return null;
            // A run that ended before V85 wrote its rows at xact 1, the value every older row carries.
            long xact = run.getOutboxHighWaterXact() != null ? run.getOutboxHighWaterXact() : 1L;
            if (cursor.compareTo(new Position(xact, run.getOutboxHighWater())) < 0) return false;
            // read, but a subject held parked is not decided yet — any: its place against the mark cannot be read
            return !parked.apply(run.getProcessReaders());
        }
    }
}
