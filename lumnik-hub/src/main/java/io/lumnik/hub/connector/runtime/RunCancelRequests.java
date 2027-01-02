package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.lumnik.hub.run.RunLock;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * A run's cancel, asked of a hub that does not run it (#2894): written on the run's row, and read by the hub that does.
 * {@link ConnectorEngine#cancel} knows the runs of its own process only, so with several hubs on one database a cancel was
 * refused each time the load balancer picked another one.
 */
@ApplicationScoped
public class RunCancelRequests {

    private static final String ASK = "UPDATE connector.connector_run SET cancel_requested_at = now() "
        + "WHERE id = ? AND tenant_id = ? AND status = '" + ConnectorRunStatus.RUNNING.sqlValue() + "'";

    private static final String ASKED =
        "SELECT id FROM connector.connector_run WHERE id = ANY(?) AND cancel_requested_at IS NOT NULL";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ConnectorEngine engine;

    /**
     * Asks the hub that runs {@code runId} to cancel it. A run holds its endpoint's {@link RunLock} for its whole life, on
     * any hub: a free one means that nobody would read the ask.
     *
     * @return {@code false} when no hub runs it, or it ended meanwhile
     */
    public boolean ask(UUID runId, long tenantId, UUID endpointId) {
        if (endpointId == null || !held(endpointId)) return false;   // no endpoint: a run from before V17, no owner left
        return Jdbc.update(adminDs, "RunCancelRequests.ask", ASK, ps -> {
            ps.setObject(1, runId);
            ps.setLong(2, tenantId);
        }) == 1;
    }

    private boolean held(UUID endpointId) {
        try {
            return !RunLock.runIfAbandoned(adminDs, endpointId, () -> true);
        } catch (SQLException e) {
            throw new IllegalStateException("the lock of endpoint " + endpointId + " could not be read", e);
        }
    }

    /** Cancels the runs of this hub that another one was asked to cancel. */
    @Scheduled(every = "${lumnik.run-cancel.every:2s}", concurrentExecution = SKIP)
    public void read() {
        List<UUID> mine = engine.uncancelledRuns();
        if (mine.isEmpty()) return;
        Jdbc.query(adminDs, "RunCancelRequests.read", ASKED,
            ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", mine.toArray())),
            rs -> rs.getObject(1, UUID.class)).forEach(engine::cancel);
    }
}
