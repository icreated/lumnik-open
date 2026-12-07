package io.lumnik.hub.export;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.format.ColumnFormatter;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2288: an Export over an Entity that joins a metric writes the joined columns, and says which result of the metric
 * its rows were read from — in the statement that read them, never asked again afterwards. A snapshot that reads no
 * joined column, or keeps no row, read no result.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntitySnapshotOnAMetricJoinIT {

    private static final long T = 1L;
    private static final String METRIC = "esm_echu";

    private static final String INVOICES = """
        kind: Entity
        name: EsmFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_esm_factures
            map: { facture: facture, client: client, solde: solde }
        """;

    private static final String METRIC_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: esm_echu
        spec:
          scope: credit
          title: Échu
          source:
            entity: EsmFacture
          materialize: true
          by: [client]
          measures:
            echu: { sum: solde, unit: EUR }
        """;

    private static final String ORDERS = """
        kind: Entity
        name: EsmCommande
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_esm_commandes
            map: { commande: commande, client: client }
        joins:
          - metric: esm_echu
            on: { client: client }
            map: { echu: echu }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject EntitySnapshotStreamer streamer;

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, T, "t_esm_factures", "v_esmfacture", "facture", "client", "solde numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_esm_commandes", "v_esmcommande", "commande", "client");
        RegisteredTables.register(adminDs, T, "t_esm_factures");
        RegisteredTables.register(adminDs, T, "t_esm_commandes");
        apply(INVOICES);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(METRIC_YAML), METRIC_YAML, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        apply(ORDERS);
        execSql(adminDs, "INSERT INTO connector.t_esm_commandes (tenant_id, commande, client) VALUES (" + T
            + ", 'O-1', 'C-1')");
        execSql(adminDs, "INSERT INTO connector.t_esm_factures (tenant_id, facture, client, solde) VALUES (" + T
            + ", 'F-1', 'C-1', 500)");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, METRIC);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_esmcommande");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'esmcommande'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND entity_key = '"
            + METRIC + "'");
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_esmfacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'esmfacture'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_esm_factures, connector.t_esm_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_esm_factures', 't_esm_commandes')");
    }

    private void apply(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    }

    private record Read(SnapshotStats stats, String csv) {}

    private Read snapshot(List<String> columns, List<ExportManifest.Filter> filter) {
        EntityManifest entity = new EntityManifestParser().parse(ORDERS);
        SnapshotShape shape = new SnapshotShape(columns, columns,
            Collections.nCopies(columns.size(), ColumnFormatter.IDENTITY), filter);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SnapshotStats stats = QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, T);
                return streamer.stream(c, entity, shape, List.of("commande"), ExportManifest.Format.DEFAULT, out);
            }
        });
        return new Read(stats, out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aSnapshotWritingAJoinedColumnRecordsTheResultItRead() {
        Read read = snapshot(List.of("commande", "echu"), List.of());

        long generation = scalar(adminDs, "SELECT id FROM core.metric_generation WHERE tenant_id = " + T + " AND metric = '"
            + METRIC + "' AND current");
        Instant asOf = Jdbc.queryOne(adminDs, "EntitySnapshotOnAMetricJoinIT.asOf", "SELECT as_of FROM "
            + "core.metric_generation WHERE id = ?", ps -> ps.setLong(1, generation), rs -> Jdbc.instant(rs, 1)).orElse(null);
        assertThat(read.csv()).contains("\"O-1\",\"500\"");
        assertThat(read.stats().metricsRead()).containsExactly(new MetricRead(METRIC, generation, 1, asOf));
    }

    @Test
    void aSnapshotFilteredOnAJoinedColumnRecordsWhatItRead() {
        Read read = snapshot(List.of("commande"), List.of(new ExportManifest.Filter("echu", List.of("500"))));
        assertThat(read.csv()).contains("\"O-1\"");
        assertThat(read.stats().metricsRead()).extracting(MetricRead::metric).containsExactly(METRIC);
    }

    @Test
    void aSnapshotWritingNoJoinedColumnRecordsNothing() {
        assertThat(snapshot(List.of("commande", "client"), List.of()).stats().metricsRead()).isEmpty();
    }

    /**
     * A metric with no current result for the tenant: its joined columns would be empty in the file, said by nothing.
     * The run asks before it writes, and names the metric; one that writes no joined column does not ask.
     */
    @Test
    void aSnapshotOfAMetricWithNoResultYetIsSaidBeforeAnythingIsWritten() {
        execSql(adminDs, "DELETE FROM core.metric_generation WHERE tenant_id = " + T + " AND metric = '" + METRIC + "'");
        EntityManifest entity = new EntityManifestParser().parse(ORDERS);
        Optional<String> joined = QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, T);
                return EntitySnapshotStreamer.metricWithNoResult(c, T, EntitySnapshotStreamer.metricsRead(entity, shape(List.of("commande", "echu"))));
            }
        });
        assertThat(joined).contains(METRIC);
        Optional<String> own = QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, T);
                return EntitySnapshotStreamer.metricWithNoResult(c, T, EntitySnapshotStreamer.metricsRead(entity, shape(List.of("commande", "client"))));
            }
        });
        assertThat(own).isEmpty();
    }

    @Test
    void aSnapshotOfAMetricWithItsResultHasNothingToSay() {
        EntityManifest entity = new EntityManifestParser().parse(ORDERS);
        Optional<String> none = QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, T);
                return EntitySnapshotStreamer.metricWithNoResult(c, T, EntitySnapshotStreamer.metricsRead(entity, shape(List.of("commande", "echu"))));
            }
        });
        assertThat(none).isEmpty();
    }

    private static SnapshotShape shape(List<String> columns) {
        return new SnapshotShape(columns, columns, Collections.nCopies(columns.size(), ColumnFormatter.IDENTITY), List.of());
    }

    @Test
    void aSnapshotThatKeepsNoRowRecordsNothing() {
        Read read = snapshot(List.of("commande", "echu"), List.of(new ExportManifest.Filter("commande", List.of("none"))));
        assertThat(read.stats().rowCount()).isZero();
        assertThat(read.stats().metricsRead()).isEmpty();
    }
}
