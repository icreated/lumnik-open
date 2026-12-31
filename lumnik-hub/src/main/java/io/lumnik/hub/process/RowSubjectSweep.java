package io.lumnik.hub.process;

import io.lumnik.hub.tenant.PausedTenants;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * A row that disappears is outside (#2287). No event reaches a table's own Processes when a refresh removes a row, so a
 * subject would outlive its row, and the row, back inside, would not be an entry. This sweep forgets the subjects of an observing
 * row Process whose row is gone, a page at a time: each subject held as an evaluation holds it (so an evaluation of a
 * row re-created meanwhile waits, then finds no state, and decides: back inside is an entry), then its row looked for.
 * A baselining watch is left alone: its baseline owns its subjects until it flips.
 */
@ApplicationScoped
public class RowSubjectSweep {

    private static final Logger LOG = Logger.getLogger(RowSubjectSweep.class);

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowBaseline baseline;

    @ConfigProperty(name = "lumnik.process.subject-sweep.page-size", defaultValue = "500")
    int pageSize;

    @Scheduled(every = "${lumnik.process.subject-sweep.every:10m}", concurrentExecution = SKIP)
    void tick() {
        try {
            TenantContext.runAsSystem(() -> {
                for (Watched w : observing(null)) sweep(w);
            });
        } catch (RuntimeException e) {
            LOG.error("RowSubjectSweep: a pass failed; the next one retries", e);
        }
    }

    /** One Process's sweep: what a test drives. */
    void sweepFor(UUID process) {
        for (Watched w : observing(process)) sweep(w);
    }

    private record Watched(long tenant, UUID process) {}

    /** The observing watches of every tenant, or of one Process. */
    private List<Watched> observing(UUID process) {
        return Jdbc.query(adminDs, "RowSubjectSweep.observing", "SELECT tenant_id, process_id FROM core.process_row_watch "
                + "WHERE phase = 'OBSERVING' AND " + PausedTenants.active("core.process_row_watch.tenant_id") + " AND (?::uuid IS NULL OR process_id = ?::uuid)",
            ps -> {
                ps.setObject(1, process);
                ps.setObject(2, process);
            }, rs -> new Watched(rs.getLong(1), rs.getObject(2, UUID.class)));
    }

    private void sweep(Watched w) {
        try {
            RowBaseline.Reading reading = baseline.reading(w.tenant(), w.process());
            String after = "";
            int swept = 0;
            for (Optional<Page> page = page(reading, w.process(), after); page.isPresent();
                 page = page(reading, w.process(), after)) {
                swept += page.get().swept();
                if (page.get().size() < pageSize) break;
                after = page.get().last();
            }
            if (swept > 0) LOG.debugf("RowSubjectSweep: process %s forgot %d subject(s) whose row is gone", w.process(), swept);
        } catch (RuntimeException e) {
            LOG.errorf(e, "RowSubjectSweep: the sweep of process %s failed — the next pass retries", w.process());
        }
    }

    /** What a page did: how many subjects it read, the last one's digest, how many it forgot. */
    private record Page(int size, String last, int swept) {}

    /** Empty when the watch no longer observes (a reset, a baseline): its subjects are its baseline's then. */
    private Optional<Page> page(RowBaseline.Reading r, UUID process, String after) {
        long tenant = r.tenant();
        return Jdbc.transaction(adminDs, "RowSubjectSweep.page", c -> {
            Optional<RowWatchStore.Watch> watch = RowWatchStore.share(c, tenant, process);
            if (watch.isEmpty() || watch.get().phase() != RowWatchStore.Phase.OBSERVING) return Optional.<Page>empty();
            List<RowSubject> subjects = RowWatchStore.subjectsAfter(c, tenant, process, after, pageSize);
            if (subjects.isEmpty()) return Optional.of(new Page(0, after, 0));
            for (RowSubject s : subjects) RowWatchStore.lockSubject(c, process, s);   // in digest order, as every holder
            Map<String, Map<String, Object>> now = baseline.rows(r).read(c, subjects);
            List<RowSubject> gone = subjects.stream().filter(s -> !now.containsKey(s.digest())).toList();
            RowWatchStore.forget(c, tenant, process, gone);
            return Optional.of(new Page(subjects.size(), subjects.get(subjects.size() - 1).digest(), gone.size()));
        });
    }
}
