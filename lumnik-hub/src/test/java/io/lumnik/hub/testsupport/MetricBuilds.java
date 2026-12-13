package io.lumnik.hub.testsupport;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MaterializeOutcome;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import java.util.UUID;

/** A materialised metric built and published for one tenant, as the scheduler would, and dropped after a test. */
public final class MetricBuilds {

    private MetricBuilds() {
    }

    /** One build and publish of the tenant's current rows at the metric's current version: the generation's id. */
    public static long publish(AgroalDataSource adminDs, MetricRefreshStore refreshes, MetricMaterializer materializer,
                               long tenant, String metric) {
        int version = (int) scalar(adminDs, "SELECT definition_version FROM core.metric_manifest WHERE name = '" + metric + "'");
        Jdbc.transaction(adminDs, "MetricBuilds.request", c -> {
            refreshes.request(c, tenant, metric, version, "run", null);
        });
        Due due = Jdbc.queryOne(adminDs, "MetricBuilds.due", "SELECT tenant_id, metric, request_seq, definition_version, "
            + "attempts FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
        assertThat(materializer.materialize(due)).isEqualTo(MaterializeOutcome.PUBLISHED);
        return scalar(adminDs, "SELECT id FROM core.metric_generation WHERE tenant_id = " + tenant + " AND metric = '"
            + metric + "' AND current");
    }

    /** The metric's id (V141), as SQL: what a generation written by hand carries beside the name (V143). */
    public static String idOf(String metric) {
        return "(SELECT id FROM core.metric_manifest WHERE name = '" + metric + "')";
    }

    /** The metric's id (V141). */
    public static UUID metricId(AgroalDataSource adminDs, String metric) {
        return Jdbc.queryOne(adminDs, "MetricBuilds.metricId", "SELECT id FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, metric), rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** The metric's views, row (its generations cascade) and definitions, gone. */
    public static void drop(AgroalDataSource adminDs, String metric) {
        execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric) + ", " + MetricCompiler.computeViewName(metric));
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + metric + "'");
        execSql(adminDs, "DELETE FROM core.metric_definition WHERE name = '" + metric + "'");
    }
}
