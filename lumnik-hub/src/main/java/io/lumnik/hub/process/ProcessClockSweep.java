package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Time passes (#2409). A row Process whose line reads the clock ({@code observed_at<now-12h}) can enter its condition
 * with no row changing, and one holding its condition for a duration (#2435) can hold it long enough: no event reaches
 * either. Nor does a span (#2455) whose latest reading now holds further: its stream's « data as of » moves when a run
 * ends, often with no new row, or after the event its new row raised. Each tick, every observing watch whose Process
 * reads the clock, or is on an Entity with spans, starts a
 * deciding run ({@link RowWatchStore#replay}, #2304): {@link RowBaseline} reads every row and decides each that entered,
 * while the live changes park and are replayed at its flip. A watch still baselining, or still running, is left to the
 * next tick.
 *
 * <p>The run is keyed on the tick: minus its epoch second. An outbox id is positive, so the two never meet; a page read
 * again decides nothing twice. A decision lands within about one tick after it became true, plus the run.
 */
@ApplicationScoped
public class ProcessClockSweep {

    private static final Logger LOG = Logger.getLogger(ProcessClockSweep.class);

    /** The cause a clock's run is started under. */
    static final String CAUSE = "the clock";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessClock clock;

    @Scheduled(every = "${lumnik.process.clock-sweep.every:1m}", concurrentExecution = SKIP)
    void tick() {
        try {
            TenantContext.runAsSystem(() -> sweepFor(null));
        } catch (RuntimeException e) {
            LOG.error("ProcessClockSweep: a pass failed; the next one retries", e);
        }
    }

    /** Every observing watch's run whose Process reads the clock, or one Process's only: what a test drives. */
    void sweepFor(UUID process) {
        long tick = tick(clock.now());
        for (Watched w : observing(process)) {
            try {
                Jdbc.transaction(adminDs, "ProcessClockSweep.start", c -> {
                    start(c, w, tick);
                    return null;
                });
            } catch (RuntimeException e) {
                LOG.errorf(e, "ProcessClockSweep: process %s could not start its run — the next tick retries", w.process());
            }
        }
    }

    /** A run's key: minus the tick's epoch second, never an outbox id. */
    public static long tick(Instant at) {
        return -at.getEpochSecond();
    }

    /** {@code spans}: on an Entity whose manifest declares spans, which every pass judges again. */
    private record Watched(long tenant, UUID process, boolean spans) {}

    /**
     * The observing watches of enabled row Processes of every tenant, or of one Process: those whose manifest writes the
     * word {@code now}, {@code hold} (#2435) or {@code held_by} (#2425) — a cheap first cut, so a tick parses only
     * those; {@link #start} judges the condition itself — and those on the view of an Entity with spans (#2455).
     */
    private List<Watched> observing(UUID process) {
        // a view calls table_as_of exactly when its Entity declares spans (EntitySpanSql): the catalog says which
        String spans = "EXISTS (SELECT 1 FROM core.process_manifest n JOIN pg_catalog.pg_rewrite r "
            + "ON r.ev_class = to_regclass(n.on_table) JOIN pg_catalog.pg_depend d ON d.objid = r.oid "
            + "AND d.classid = 'pg_catalog.pg_rewrite'::regclass AND d.refclassid = 'pg_catalog.pg_proc'::regclass "
            + "AND d.refobjid = 'connector.table_as_of(regclass)'::regprocedure "
            + "WHERE n.id = core.process_row_watch.process_id AND n.tenant_id = core.process_row_watch.tenant_id)";
        return Jdbc.query(adminDs, "ProcessClockSweep.observing", "SELECT tenant_id, process_id, " + spans
                + " FROM core.process_row_watch WHERE phase = 'OBSERVING' AND " + RowWatchStore.ENABLED + " AND "
                + RowWatchStore.ON_A_TABLE + " AND (EXISTS (SELECT 1 FROM core.process_manifest n WHERE "
                + "n.id = core.process_row_watch.process_id AND n.tenant_id = core.process_row_watch.tenant_id "
                + "AND n.yaml_text ~ '\\m(now|hold|held_by)\\M') OR " + spans + ")"
                + " AND (?::uuid IS NULL OR process_id = ?::uuid)",
            ps -> {
                ps.setObject(1, process);
                ps.setObject(2, process);
            }, rs -> new Watched(rs.getLong(1), rs.getObject(2, UUID.class), rs.getBoolean(3)));
    }

    /**
     * The run of one watch, when its Process reads the clock and it still observes once locked: the Process's row held
     * first, then the watch, the order every door takes them in, then the Process read under the hold.
     */
    private static void start(Connection c, Watched w, long tick) {
        RowWatchStore.keyShareProcess(c, w.tenant(), w.process());
        Optional<RowWatchStore.Watch> watch = RowWatchStore.lock(c, w.tenant(), w.process());
        if (watch.isEmpty() || watch.get().phase() != RowWatchStore.Phase.OBSERVING) return;
        Optional<ProcessConsumer.Rule> rule = RowWatchStore.storedProcess(c, w.tenant(), w.process())
            .filter(ProcessManifestStore.StoredProcess::enabled).map(ProcessConsumer.Rule::of);
        // a Process that only holds (#2435) has nothing the clock can move while no subject holds: entering is an event's;
        // one another holds (#2425) is judged again at each pass, a row held then to decide once its parent has left;
        // one on spans (#2455) too, their latest readings holding as far as their streams now attest
        if (rule.isPresent() && (w.spans() || rule.get().readsClock() && (rule.get().readsClockInALine()
                || rule.get().process().heldBy() != null || RowWatchStore.anyHolding(c, w.tenant(), w.process()))))
            RowWatchStore.replay(c, w.tenant(), w.process(), watch.get().fingerprint(), CAUSE, tick);
    }
}
