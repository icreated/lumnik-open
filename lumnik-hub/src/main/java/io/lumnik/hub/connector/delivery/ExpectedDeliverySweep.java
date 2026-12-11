package io.lumnik.hub.connector.delivery;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.UUID;

/**
 * Judges expected deliveries (#2274): every connector expecting one (or still observed) is brought up to date by
 * {@link DeliveryJudgment} — the guarantee behind the doors' prompt reconcile, the end of a run ({@link DeliveryRunHook},
 * #2359), and a Workflow decision's sources (#2284). A failure rolls the endpoint back whole: the next sweep replays the
 * same runs to the same result, and the outbox dedup key keeps a decision from being written twice.
 */
@ApplicationScoped
public class ExpectedDeliverySweep {

    private static final Logger LOG = Logger.getLogger(ExpectedDeliverySweep.class);
    private static final String LABEL = "ExpectedDeliverySweep";

    /** Every connector that expects a delivery or still has an observation (expects dropped, reconcile lost). */
    private static final String CONNECTORS_SQL = "SELECT c.tenant_id, c.id, c.name "
        + "FROM connector.connector c "
        + "WHERE (c.type_id = '" + CsvFileConnectorType.TYPE_ID + "' AND c.config->'expects' IS NOT NULL) "
        + "OR EXISTS (SELECT 1 FROM connector.delivery_observation o WHERE o.connector_id = c.id)";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject DeliveryJudgment judgment;

    private record Target(long tenant, UUID connector, String name) {}

    @Scheduled(every = "${lumnik.delivery.sweep.every:15m}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        sweep(Instant.now());
    }

    /** One pass over every connector; each fails on its own. Returns the decisions published. */
    int sweep(Instant now) {
        int opened = 0;
        for (Target t : Jdbc.query(adminDs, LABEL, CONNECTORS_SQL, ps -> { },
            rs -> new Target(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3)))) {
            try {
                opened += judgment.bringUpToDate(t.tenant(), t.connector(), now).opened();
            } catch (RuntimeException e) {
                LOG.warnf(e, "expected delivery: connector %s not judged this pass — the next one will", t.name());
            }
        }
        return opened;
    }
}
