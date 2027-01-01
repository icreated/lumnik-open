package io.lumnik.hub.export;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.format.ColumnFormatter;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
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
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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

    private static final String CROISSANCE = "esm_croissance";

    private static final String SALES = """
        kind: Entity
        name: EsmVente
        scopes: [credit]
        match: [ligne]
        zone: Europe/Paris
        sources:
          - table: t_esm_ventes
            map: { ligne: ligne, client: client, date_piece: date_piece, montant: montant }
        """;

    private static final String CROISSANCE_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: esm_croissance
        spec:
          scope: credit
          title: Croissance
          source:
            entity: EsmVente
          materialize: true
          by: [client]
          measures:
            ca: { sum: montant, unit: EUR }
          periods:
            trimestre: { on: date_piece, period: quarter, compare: to_date, measures: [ca] }
        """;

    /** The clients, joining the quarter to date of what each sold: its side, its days and its first day. */
    private static final String CLIENTS = """
        kind: Entity
        name: EsmClient
        scopes: [credit]
        match: [client]
        sources:
          - table: t_esm_clients
            map: { client: client }
        joins:
          - metric: esm_croissance
            on: { client: client }
            map: { trimestre_ca_current: ca_trim, trimestre_days: jours_trim, trimestre_current_start: debut_trim }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject EntitySnapshotStreamer streamer;
    @Inject EntityRegistry registry;
    @Inject SchemaCardStore cards;

    private EntityFormulaFixture formulas;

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
        if (formulas != null) {
            formulas.drop();
            formulas = null;
        }
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_esmclient");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'esmclient'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND entity_key = '"
            + CROISSANCE + "'");
        MetricBuilds.drop(adminDs, CROISSANCE);
        execSql(adminDs, "DELETE FROM connector.connector WHERE name = 'esm_writer'");   // its runs and tables
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_esmvente");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'esmvente'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_esm_ventes, connector.t_esm_clients");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_esm_ventes', 't_esm_clients')");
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
        return snapshot(ORDERS, columns, filter);
    }

    private Read snapshot(String entityYaml, List<String> columns, List<ExportManifest.Filter> filter) {
        EntityManifest entity = new EntityManifestParser().parse(entityYaml);
        SnapshotShape shape = new SnapshotShape(columns, columns,
            Collections.nCopies(columns.size(), ColumnFormatter.IDENTITY), filter, Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SnapshotStats stats = QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, T);
                return streamer.stream(c, entity, shape, List.of(columns.getFirst()),
                    ExportManifest.Format.DEFAULT, out);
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
        assertThat(why()).isEqualTo("metric " + METRIC + " has no result yet");
        execSql(adminDs, "UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'no column solde' WHERE name = '"
            + METRIC + "'");
        assertThat(why()).as("nothing will compute it (#2870)").isEqualTo("metric " + METRIC + " is invalid: no column solde");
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

    private String why() {
        return Jdbc.transaction(adminDs, "why", (Jdbc.TxFunction<String>) c -> MetricStore.withoutResult(c, T, METRIC));
    }

    private static SnapshotShape shape(List<String> columns) {
        return new SnapshotShape(columns, columns, Collections.nCopies(columns.size(), ColumnFormatter.IDENTITY), List.of(),
            Map.of());
    }

    @Test
    void aSnapshotThatKeepsNoRowRecordsNothing() {
        Read read = snapshot(List.of("commande", "echu"), List.of(new ExportManifest.Filter("commande", List.of("none"))));
        assertThat(read.stats().rowCount()).isZero();
        assertThat(read.stats().metricsRead()).isEmpty();
    }

    /** V-01 sold 100000, took 2000 back and was paid 85750: 87.5 %, from two metrics. */
    private String commercialOnAFormula() throws Exception {
        formulas = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        formulas.seed(List.of(T));
        String yaml = EntityFormulaFixture.commercial(EntityFormulaFixture.TAUX);
        formulas.apply(yaml);
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T
            + ", 'M-1', 'V-01')");
        execSql(adminDs, "INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + T
            + ", 'L-1', 'V-01', 100000), (" + T + ", 'L-2', 'V-01', -2000)");
        execSql(adminDs, "INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES (" + T
            + ", 'P-1', 'V-01', 85750)");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.SALES);
        MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.PAYMENTS);
        return yaml;
    }

    @Test
    void anExportOfAFormulaRecordsEveryMetricRead() throws Exception {
        Read read = snapshot(commercialOnAFormula(), List.of("commercial", "taux_encaisse"), List.of());

        assertThat(read.csv()).contains("\"V-01\",\"87.5\"");
        assertThat(read.stats().metricsRead()).extracting(MetricRead::metric)
            .containsExactlyInAnyOrder(EntityFormulaFixture.SALES, EntityFormulaFixture.PAYMENTS);
    }

    @Test
    void anExportFilteringOnAFormulaReadsItsMetrics() throws Exception {
        Read read = snapshot(commercialOnAFormula(), List.of("commercial"),
            List.of(new ExportManifest.Filter("taux_encaisse", List.of("87.5"))));

        assertThat(read.csv()).contains("\"V-01\"");
        assertThat(read.stats().metricsRead()).extracting(MetricRead::metric)
            .containsExactlyInAnyOrder(EntityFormulaFixture.SALES, EntityFormulaFixture.PAYMENTS);
    }

    /**
     * #2304: the sales of C-1 (150 on 5 July, 100 on 5 October), attested up to 10 November, and the clients joining
     * the quarter to date of them.
     */
    private void aWindow() throws Exception {
        EntitySourceTableFixture.create(adminDs, T, "t_esm_ventes", "v_esmvente", "ligne", "client", "date_piece date",
            "montant numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_esm_clients", "v_esmclient", "client");
        RegisteredTables.register(adminDs, T, "t_esm_ventes");
        RegisteredTables.register(adminDs, T, "t_esm_clients");
        apply(SALES);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(CROISSANCE_YAML), CROISSANCE_YAML, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        apply(CLIENTS);
        execSql(adminDs, "INSERT INTO connector.t_esm_clients (tenant_id, client) VALUES (" + T + ", 'C-1')");
        execSql(adminDs, "INSERT INTO connector.t_esm_ventes (tenant_id, ligne, client, date_piece, montant) VALUES ("
            + T + ", 'L-1', 'C-1', '2026-07-05', 150), (" + T + ", 'L-2', 'C-1', '2026-10-05', 100)");
        String writer = UUID.randomUUID().toString();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, "
            + "sync_mode, skip_policy) VALUES ('" + writer + "', " + T + ", 'esm_writer', 'jdbc-generic', '{}'::jsonb, "
            + "true, ARRAY['credit'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (" + T + ", 'esm:" + writer + "', 'connector', 't_esm_ventes', "
            + "'{}', '" + writer + "')");
        execSql(adminDs, "INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, source_coverage_at) VALUES (" + T + ", '" + writer + "', "
            + "'Completed', 'Incremental', 'test', '2026-11-10T17:00:00Z', '2026-11-10T17:01:00Z', "
            + "'2026-11-10T17:00:00Z')");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, CROISSANCE);
    }

    /** #2304: an Export over an Entity joining a window writes its columns, and records the metric it read. */
    @Test
    void anExportWritesAJoinedWindowAndRecordsItsMetric() throws Exception {
        aWindow();
        Read read = snapshot(CLIENTS, List.of("client", "ca_trim", "jours_trim", "debut_trim"), List.of());

        assertThat(read.csv()).contains("\"C-1\",\"100\",\"40\",\"2026-10-01\"");
        assertThat(read.stats().metricsRead()).extracting(MetricRead::metric).containsExactly(CROISSANCE);
    }

    @Test
    void anExportFilteringOnAJoinedWindowReadsItsMetric() throws Exception {
        aWindow();
        Read read = snapshot(CLIENTS, List.of("client"), List.of(new ExportManifest.Filter("jours_trim", List.of("40"))));

        assertThat(read.csv()).contains("\"C-1\"");
        assertThat(read.stats().metricsRead()).extracting(MetricRead::metric).containsExactly(CROISSANCE);
        Read none = snapshot(CLIENTS, List.of("client"), List.of(new ExportManifest.Filter("jours_trim", List.of("39"))));
        assertThat(none.stats().rowCount()).isZero();
    }
}
