package io.lumnik.hub.testsupport;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;

/**
 * A row Process's watch, as a finished baseline that found nothing inside leaves it (#2287): for a test that writes
 * its Process straight into {@code core.process_manifest}, where no apply takes the baseline.
 */
public final class RowWatchFixture {

    private RowWatchFixture() {}

    public static void observing(AgroalDataSource adminDs, long tenant, String process) {
        set(adminDs, tenant, process, "OBSERVING");
    }

    /** Every row Process without a watch gets one, observing: what a test calls after writing its Processes. */
    public static void observeAll(AgroalDataSource adminDs) {
        Jdbc.update(adminDs, "RowWatchFixture.observeAll", "INSERT INTO core.process_row_watch (process_id, tenant_id, "
                + "phase, baseline_cause, baseline_token) SELECT id, tenant_id, 'OBSERVING', 'test', gen_random_uuid() "
                + "FROM core.process_manifest WHERE on_metric IS NULL ON CONFLICT (process_id, tenant_id) DO NOTHING",
            ps -> {});
    }

    public static void baselining(AgroalDataSource adminDs, long tenant, String process) {
        set(adminDs, tenant, process, "BASELINING");
    }

    private static void set(AgroalDataSource adminDs, long tenant, String process, String phase) {
        Jdbc.update(adminDs, "RowWatchFixture.set", "INSERT INTO core.process_row_watch (process_id, tenant_id, phase, "
                + "baseline_cause, baseline_token) SELECT id, tenant_id, ?, 'test', gen_random_uuid() "
                + "FROM core.process_manifest WHERE tenant_id = ? AND name = ? "
                + "ON CONFLICT (process_id, tenant_id) DO UPDATE SET phase = EXCLUDED.phase",
            ps -> {
                ps.setString(1, phase);
                ps.setLong(2, tenant);
                ps.setString(3, process);
            });
    }
}
