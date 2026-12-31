package io.lumnik.hub.tenant;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.identity.tenant.Tenant;
import io.lumnik.identity.tenant.TenantRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import javax.sql.DataSource;

/**
 * Whether a tenant is paused (#2869): deactivated by the hub's operator, its data kept. The one place the question is
 * asked. A door asks {@link #isPaused}; what starts work by itself (a schedule, a queue) asks it in the statement that
 * picks the work ({@link #active}), so a tenant paused a moment ago is not picked. What picks several pieces of work, then
 * starts them one by one, asks again before each ({@link #pausedNow}): the pause may come between two. Work already
 * started ends: a delivery after the document it is sending.
 *
 * <p>What waits is kept, and is not older for the time the pause took: {@link #since}, {@link #purgeable}.
 *
 * <p>{@code PausedTenantInventoryTest} holds every {@code @Scheduled} class to an answer.
 */
@ApplicationScoped
public class PausedTenants {

    /** What a paused tenant's callers are told. */
    public static final String REFUSAL = "tenant is deactivated";

    @Inject TenantRepository tenants;

    /** Read at every call, never cached: the pause holds from the next request on. A tenant with no row is not paused. */
    public boolean isPaused(long tenantId) {
        return TenantScope.get(tenantId, () -> QuarkusTransaction.joiningExisting().call(
            () -> tenants.findByIdOptional(tenantId).map(Tenant::isArchived).orElse(false)));
    }

    /** {@link #isPaused} for the hub's own work, on its cross-tenant datasource. */
    public static boolean pausedNow(DataSource admin, long tenantId) {
        return Jdbc.exists(admin, "PausedTenants.pausedNow",
            "SELECT 1 FROM identity.tenant WHERE id = ? AND archived_at IS NOT NULL", ps -> ps.setLong(1, tenantId));
    }

    /** The SQL condition: the tenant {@code tenantColumn} names is not paused. */
    public static String active(String tenantColumn) {
        return "NOT EXISTS (SELECT 1 FROM identity.tenant paused WHERE paused.id = " + tenantColumn
            + " AND paused.archived_at IS NOT NULL)";
    }

    /** The SQL value: {@code instantColumn}, or the end of its tenant's last pause when that is later. */
    public static String since(String instantColumn, String tenantColumn) {
        return "greatest(" + instantColumn + ", " + resumed(tenantColumn) + ")";
    }

    /** The SQL value: when the tenant last came back, null when it was never paused. */
    public static String resumed(String tenantColumn) {
        return "(SELECT resumed.resumed_at FROM identity.tenant resumed WHERE resumed.id = " + tenantColumn + ")";
    }

    /**
     * The SQL condition a retention purge adds: the tenant is not paused, nor came back within the last {@code days} (an
     * SQL expression), time enough for what waited to leave.
     */
    public static String purgeable(String tenantColumn, String days) {
        return "NOT EXISTS (SELECT 1 FROM identity.tenant paused WHERE paused.id = " + tenantColumn
            + " AND (paused.archived_at IS NOT NULL OR paused.resumed_at >= NOW() - make_interval(days => " + days + ")))";
    }
}
