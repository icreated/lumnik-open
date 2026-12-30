package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.MetricExportFixture;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2242, spec 2026-12-01 §6: a metric delivery is reserved by a person, at most one waiting per Export, and taken by
 * the drainer — which leaves it waiting while the metric has no result, closes it when this result was already handled
 * at this address, ends it {@code definition} when the metric no longer holds, and otherwise starts its run, carrying
 * the lineage of the run it retries.
 */
@QuarkusTest
class ExportMetricDeliveryIT extends ExportMetricITSupport {

    @Inject ExportRunReaper reaper;

    @Test
    void aReservedDeliveryIsTakenByAMetricRun() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        UUID id = reserve(null, 0).orElseThrow();
        drainAll();
        String[] taken = delivery(id).split(" ");
        assertThat(taken[0]).isEqualTo("Taken");
        ExportRunView run = view(UUID.fromString(taken[1]));
        assertThat(run.trigger()).isEqualTo(ExportTrigger.METRIC);
        assertThat(run.metric()).isEqualTo(MetricExportFixture.METRIC);
        assertThat(run.entity()).isNull();
        assertThat(run.attempt()).isEqualTo(1);
        assertThat(run.retryOf()).isNull();
        assertThat(Jdbc.queryOne(adminDs, "address", "SELECT destination_sha256 FROM connector.export_run WHERE id = ?",
            ps -> ps.setObject(1, run.id()), rs -> rs.getString(1)).orElseThrow()).isEqualTo(address());
    }

    @Test
    void oneDeliveryWaitsPerExport() {
        assertThat(reserve(null, 0)).isPresent();
        assertThat(reserve(null, 0)).isEmpty();
    }

    @Test
    void noCurrentResultWaits() throws Exception {
        UUID id = reserve(null, 0).orElseThrow();
        drainAll();
        assertThat(delivery(id)).isEqualTo("Pending -");
        assertThat(runs()).isEmpty();
    }

    @Test
    void aResultHandledAtThisAddressClosesTheDeliveryWithNoRun() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        UUID handled = Jdbc.queryOne(adminDs, "handled", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, destination_kind, manifest_sha256, trigger, metric, destination_sha256, artifact_time, "
            + "attempt, status, started_at, ended_at, generation, row_count, byte_count, sha256, location) VALUES (?, "
            + "(SELECT m.id FROM connector.export_manifest m WHERE m.tenant_id = " + TENANT + " AND m.name = '" + EXPORT
            + "'), ?, 'purchasing', 'sftp', 'x', 'metric', ?, ?, now(), 1, 'Completed', now(), now(), ?, 1, "
            + "1, 'x', '/out/x.csv') RETURNING id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
                ps.setString(3, MetricExportFixture.METRIC);
                try {
                    ps.setString(4, address());
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                ps.setLong(5, g);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        UUID id = reserve(null, 0).orElseThrow();
        drainAll();
        assertThat(delivery(id)).isEqualTo("Closed " + handled);
        assertThat(runs()).extracting(ExportRunView::id).containsExactly(handled);
    }

    @Test
    void aMetricGoneWhileWaitingFailsDefinition() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        UUID id = reserve(null, 0).orElseThrow();
        fixture.dropMetric();
        drainAll();
        String[] taken = delivery(id).split(" ");
        assertThat(taken[0]).isEqualTo("Taken");
        ExportRunView run = view(UUID.fromString(taken[1]));
        assertThat(run.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
        assertThat(run.failureReason()).contains("no metric named '" + MetricExportFixture.METRIC + "'");
    }

    @Test
    void aRetryCarriesItsLineage() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        UUID failed = Jdbc.queryOne(adminDs, "failed", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, destination_kind, manifest_sha256, trigger, metric, artifact_time, attempt, status, "
            + "started_at, ended_at, failure_code, failure_reason) VALUES (?, gen_random_uuid(), ?, 'purchasing', 'sftp', "
            + "'x', 'metric', ?, now(), 2, 'Failed', now(), now(), 'publication', 'down') RETURNING id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
                ps.setString(3, MetricExportFixture.METRIC);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        UUID id = reserve(failed, 2).orElseThrow();
        assertThat(delivery(id)).isEqualTo("Pending " + failed);
        drainAll();
        ExportRunView run = view(UUID.fromString(delivery(id).split(" ")[1]));
        assertThat(run.retryOf()).isEqualTo(failed);
        assertThat(run.attempt()).isEqualTo(3);
    }

    /** #2843: a hub that died while it sent a result. Nothing else would send it before the next publication. */
    @Test
    void aReapedRunPutsItsResultBackToWait() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        UUID id = reserve(null, 0).orElseThrow();
        UUID dead = Jdbc.queryOne(adminDs, "dead", "INSERT INTO connector.export_run (tenant_id, export_id, export_name, "
            + "scope, destination_kind, destination_sha256, manifest_sha256, trigger, metric, artifact_time, status, "
            + "started_at) SELECT tenant_id, export_id, export_name, scope, 'sftp', 'x', 'x', 'metric', metric, now(), "
            + "'Running', now() "
            + "FROM connector.export_obligation WHERE id = ? RETURNING id", ps -> ps.setObject(1, id),
            rs -> rs.getObject(1, UUID.class)).orElseThrow();
        Jdbc.update(adminDs, "taken", "UPDATE connector.export_obligation SET status = 'Taken', run_id = ?, attempts = 1 "
            + "WHERE id = ?", ps -> {
                ps.setObject(1, dead);
                ps.setObject(2, id);
            });

        reaper.reap(Instant.now(), Duration.ZERO);
        assertThat(delivery(id)).isEqualTo("Pending " + dead);
        drainAll();

        ExportRunView run = view(UUID.fromString(delivery(id).split(" ")[1]));
        assertThat(run.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(run.retryOf()).isEqualTo(dead);
    }
}
