package io.lumnik.hub.period;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.process.LookupFanOut;
import io.lumnik.hub.process.MatchIndexes;
import io.lumnik.hub.process.MetricJoinWatch;
import io.lumnik.hub.process.RowBaseline;
import io.lumnik.hub.process.RowWatchSettling;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * #2302's source of subjects, for tenant 1 in scope {@code credit}: an Entity of orders ({@code PcCommande}, four
 * orders O-1..O-4 of customers C-1..C-4) joining what each customer owes ({@code pc_echu}, materialised); two row
 * Processes ({@code pc-gold}: echu above 1000, {@code pc-silver}: above 100) and one on the metric's groups
 * ({@code pc-m-gold}). A test seeds it, sets what each customer owes, publishes, and cleans it.
 */
@ApplicationScoped
public class PeriodSourceFixture {

    static final long T = 1L;
    static final String METRIC = "pc_echu";
    static final String VIEW = "connector.v_pccommande";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject MetricJoinWatch joins;
    @Inject LookupFanOut fanOut;
    @Inject RowBaseline baseline;
    @Inject MatchIndexes matchIndexes;

    private static final String INVOICES = """
        kind: Entity
        name: PcFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_pc_factures
            map: { facture: facture, client: client, solde: solde }
        """;

    private static final String METRIC_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: pc_echu
        spec:
          scope: credit
          title: Échu
          source:
            entity: PcFacture
          materialize: true
          by: [client]
          measures:
            echu: { sum: solde, unit: EUR }
        """;

    /** A second metric the orders join and no tier reads: never published, it must not hold a close back. */
    private static final String OTHER_METRIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: pc_other
        spec:
          scope: credit
          title: Factures
          source:
            entity: PcFacture
          materialize: true
          by: [client]
          measures:
            nb_factures: { count: rows }
        """;

    private static final String ORDERS = """
        kind: Entity
        name: PcCommande
        scopes: [credit]
        match: [commande]
        columns:
          echeance: { description: "Échéance de la commande" }
        sources:
          - table: t_pc_commandes
            map: { commande: commande, client: client, echeance: echeance }
        joins:
          - metric: pc_echu
            on: { client: client }
            map: { echu: echu }
          - metric: pc_other
            on: { client: client }
            map: { nb_factures: nb_factures }
        """;

    private static String rowProcess(String name, String when) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: credit
              on: { event: data.row.changed, table: connector.v_pccommande }
              when: [ "%s" ]
              emit: { type: decision.%s, message: "{commande} : {echu} € échus", key: commande, fields: [echeance] }
            """.formatted(name, when, name);
    }

    private static final String METRIC_PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pc-m-gold }
        spec:
          scope: credit
          on: { event: metric.published, metric: pc_echu }
          when: [ "echu > 1000" ]
          emit: { type: decision.pc-m-gold, message: "{client} : {echu} €" }
        """;

    public void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, T, "t_pc_factures", "v_pcfacture", "facture", "client", "solde numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_pc_commandes", "v_pccommande", "commande", "client",
            "echeance timestamptz");
        RegisteredTables.register(adminDs, T, "t_pc_factures");
        RegisteredTables.register(adminDs, T, "t_pc_commandes");
        apply(INVOICES);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(METRIC_YAML), METRIC_YAML, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(OTHER_METRIC), OTHER_METRIC, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        apply(ORDERS);
        process("pc-gold", rowProcess("pc-gold", "echu > 1000"), "on_table", VIEW);
        process("pc-silver", rowProcess("pc-silver", "echu > 100"), "on_table", VIEW);
        process("pc-m-gold", METRIC_PROCESS, "on_metric", METRIC);
        RowWatchFixture.observeAll(adminDs);
        RowWatchSettling.ensureReverse(matchIndexes, VIEW);
        for (String[] o : new String[][]{{"O-1", "C-1"}, {"O-2", "C-2"}, {"O-3", "C-3"}, {"O-4", "C-4"}})
            execSql(adminDs, "INSERT INTO connector.t_pc_commandes (tenant_id, commande, client, echeance) VALUES (" + T
                + ", '" + o[0] + "', '" + o[1] + "', '2026-07-01 00:00:00.123456+00')");
    }

    public void clean() {
        execSql(adminDs, "DELETE FROM core.close_snapshot_subject WHERE name LIKE 'pc-%'");
        execSql(adminDs, "DELETE FROM core.close_snapshot WHERE name LIKE 'pc-%'");
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name LIKE 'pc-%'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type LIKE 'decision.pc-%' OR (event_type = "
            + "'metric.published' AND entity_key = '" + METRIC + "')");
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric IN ('" + METRIC + "', 'pc_other')");
        execSql(adminDs, "DROP VIEW IF EXISTS " + VIEW);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'pccommande'");
        MetricBuilds.drop(adminDs, METRIC);
        MetricBuilds.drop(adminDs, "pc_other");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_pcfacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'pcfacture'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_pc_factures, connector.t_pc_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_pc_factures', 't_pc_commandes')");
    }

    private void apply(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    }

    private void process(String name, String yaml, String column, String on) {
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, " + column
            + ", emit_type) VALUES (" + T + ", '" + name + "', '" + yaml.replace("'", "''") + "', 'credit', '" + on
            + "', 'decision." + name + "')");
    }

    public void owes(String client, String amount) {
        execSql(adminDs, "DELETE FROM connector.t_pc_factures WHERE tenant_id = " + T + " AND client = '" + client + "'");
        execSql(adminDs, "INSERT INTO connector.t_pc_factures (tenant_id, facture, client, solde) VALUES (" + T + ", 'F-"
            + client + "', '" + client + "', " + amount + ")");
    }

    /** One build and publication, then the join watch, the baselines it started and the fan-out it queued. */
    public void publish() {
        MetricBuilds.publish(adminDs, refreshes, materializer, T, METRIC);
        long event = scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + METRIC + "' AND tenant_id = " + T);
        joins.onPublished(T, METRIC, event);
        RowWatchSettling.settle(baseline, fanOut);
    }

}
