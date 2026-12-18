package io.lumnik.hub.period;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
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
import io.lumnik.hub.testsupport.TestTables;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.UUID;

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

    /** #2304's growth shape: what each customer sold, the quarter to date against the same days of the last one. */
    public static final String PERIODS_METRIC = "pc_croissance";

    private static final String SALES = """
        kind: Entity
        name: PcVente
        scopes: [credit]
        match: [ligne]
        zone: Europe/Paris
        sources:
          - table: t_pc_ventes
            map: { ligne: ligne, client: client, date_piece: date_piece, montant: montant }
        """;

    private static final String PERIODS_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: pc_croissance
        spec:
          scope: credit
          title: Croissance
          source:
            entity: PcVente
          materialize: true
          by: [client]
          measures:
            ca: { sum: montant, unit: EUR }
          periods:
            trimestre: { on: date_piece, period: quarter, compare: to_date, measures: [ca] }
        """;

    private static final String PERIODS_PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pc-croissance }
        spec:
          scope: credit
          on: { event: metric.published, metric: pc_croissance }
          roll: rearm
          when: [ "trimestre_ca_current<{trimestre_ca_previous}" ]
          emit: { type: decision.pc-croissance, message: "{client} : {trimestre_ca_current} €" }
        """;

    /**
     * The sales of C-1 (150 on 5 July, 100 on 5 October) and C-2 (50, then 80), their metric built at a coverage of
     * 10 November 18:00 in Paris — the quarter to date is 1 October to 10 November, 40 days — and a decline tier.
     */
    public void periods() throws Exception {
        periods("2026-11-10T17:00:00Z");
    }

    /** {@link #periods()}, its windows cut at {@code coverage} instead. */
    public void periods(String coverage) throws Exception {
        EntitySourceTableFixture.create(adminDs, T, "t_pc_ventes", "v_pcvente", "ligne", "client", "date_piece date",
            "montant numeric");
        apply(SALES);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(PERIODS_YAML), PERIODS_YAML, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        process("pc-croissance", PERIODS_PROCESS, "on_metric", PERIODS_METRIC);
        execSql(adminDs, "INSERT INTO connector.t_pc_ventes (tenant_id, ligne, client, date_piece, montant) VALUES ("
            + T + ", 'L-1', 'C-1', '2026-07-05', 150), (" + T + ", 'L-2', 'C-1', '2026-10-05', 100), (" + T
            + ", 'L-3', 'C-2', '2026-07-05', 50), (" + T + ", 'L-4', 'C-2', '2026-10-05', 80)");
        // the writer whose completed run attests the sales up to the coverage the windows are cut at
        String writer = UUID.randomUUID().toString();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, "
            + "sync_mode, skip_policy) VALUES ('" + writer + "', " + T + ", 'pc_ventes_writer', 'jdbc-generic', "
            + "'{}'::jsonb, true, ARRAY['credit'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (" + T + ", 'pc:" + writer + "', 'connector', 't_pc_ventes', "
            + "'{}', '" + writer + "')");
        attests(UUID.fromString(writer), coverage);
        MetricBuilds.publish(adminDs, refreshes, materializer, T, PERIODS_METRIC);
    }

    /** A {@code Completed} run of {@code writer}, started at {@code coverage} and attesting the sales up to it. */
    public void attests(UUID writer, String coverage) {
        Instant at = Instant.parse(coverage);
        execSql(adminDs, "INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, source_coverage_at) VALUES (" + T + ", '" + writer + "', "
            + "'Completed', 'Incremental', 'test', '" + at + "', '" + at.plusSeconds(60) + "', '" + at + "')");
    }

    /** The sales writer, as {@link #periods} registered it. */
    private UUID salesWriter() {
        return Jdbc.queryOne(adminDs, "PeriodSourceFixture.writer", "SELECT id FROM connector.connector WHERE "
            + "tenant_id = ? AND name = 'pc_ventes_writer'", ps -> ps.setLong(1, T), rs -> rs.getObject(1, UUID.class))
            .orElseThrow();
    }

    /**
     * The sales writer attests its source up to {@code coverage}, then one build of {@code metric} at it, not yet
     * watched: the id of the event its publication wrote.
     */
    public long coveredTo(String metric, String coverage) {
        attests(salesWriter(), coverage);
        MetricBuilds.publish(adminDs, refreshes, materializer, T, metric);
        return scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + metric + "' AND tenant_id = " + T);
    }

    /**
     * A second writer of the sales, a new feed: it attests up to {@code coverage}, or nothing yet when null — the
     * coverage is the oldest of what the feeds attest. Its id.
     */
    public UUID secondFeed(String coverage) {
        UUID writer = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, "
            + "sync_mode, skip_policy) VALUES ('" + writer + "', " + T + ", 'pc_ventes_writer_2', 'jdbc-generic', "
            + "'{}'::jsonb, true, ARRAY['credit'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (" + T + ", 'pc:" + writer + "', 'connector', 't_pc_ventes', "
            + "'{}', '" + writer + "')");
        if (coverage != null) attests(writer, coverage);
        return writer;
    }

    private static final String SALES_DELIVERED = SALES.replace("montant: montant }", "montant: montant, livre: livre }");

    private static final String WAIT_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: pc_attente
        spec:
          scope: credit
          title: Attente
          source:
            entity: PcVente
          materialize: true
          by: [client]
          measures:
            attente_totale: { sum: attente, unit: days }
            attente_double: { formula: "attente_totale * 2", unit: days }
          durations:
            attente: { from: date_piece, to: livre, open: coverage }
        """;

    private static final String WAIT_PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pc-attente }
        spec:
          scope: credit
          on: { event: metric.published, metric: pc_attente }
          when: [ "attente_totale > 5" ]
          emit: { type: decision.pc-attente, message: "{client} : {attente_totale} j ({attente_double})" }
        """;

    static final String WAIT_METRIC = "pc_attente";

    /**
     * #2330, after {@link #periods()}: the sales carry a delivery date, none delivered, and a metric sums the days each
     * client has waited, an open line counted to the coverage; built, with a tier on it.
     */
    public void waits() throws Exception {
        execSql(adminDs, "ALTER TABLE connector.t_pc_ventes ADD COLUMN livre date");
        apply(SALES_DELIVERED);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(WAIT_YAML), WAIT_YAML, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        process("pc-attente", WAIT_PROCESS, "on_metric", WAIT_METRIC);
        MetricBuilds.publish(adminDs, refreshes, materializer, T, WAIT_METRIC);
    }

    /** The clients joining #2304's window, each with a row Process on a quarter to date behind the last one's. */
    private static final String CLIENTS = """
        kind: Entity
        name: PcClient
        scopes: [credit]
        match: [client]
        sources:
          - table: t_pc_clients
            map: { client: client }
        joins:
          - metric: pc_croissance
            on: { client: client }
            map: { trimestre_ca_current: ca_trim, trimestre_ca_previous: ca_trim_prec, trimestre_days: jours_trim }
        formulas:
          recul: { formula: "ca_trim - ca_trim_prec", unit: EUR }
        """;

    private static final String CLIENTS_PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pc-client }
        spec:
          scope: credit
          on: { event: data.row.changed, table: connector.v_pcclient }
          when: [ "ca_trim<{ca_trim_prec}", "jours_trim>=20" ]
          emit: { type: decision.pc-client, message: "{client} : {recul} €" }
        """;

    /**
     * {@link #periods()}, and the Entity of clients C-1, C-2 and C-9 (who sold nothing) joining its window, with the
     * Process on the decline.
     */
    public void windowed() throws Exception {
        clients("2026-11-10T17:00:00Z");
        process("pc-client", CLIENTS_PROCESS, "on_table", "connector.v_pcclient");
    }

    /** {@link #periods(String)} at {@code coverage}, and the Entity of clients C-1, C-2 and C-9 joining its window. */
    public void clients(String coverage) throws Exception {
        periods(coverage);
        EntitySourceTableFixture.create(adminDs, T, "t_pc_clients", "v_pcclient", "client");
        RegisteredTables.register(adminDs, T, "t_pc_clients");
        apply(CLIENTS);
        execSql(adminDs, "INSERT INTO connector.t_pc_clients (tenant_id, client) VALUES (" + T + ", 'C-1'), (" + T
            + ", 'C-2'), (" + T + ", 'C-9')");
    }

    /** The clients' Entity applied again, unchanged: its view made again, another relation under its name. */
    public void clientsAppliedAgain() {
        apply(CLIENTS);
    }

    /** The clients' Entity applied again, its join of the window mapping {@code more} as well ({@code column: name}). */
    public void clientsAlsoJoining(String more) {
        apply(CLIENTS.replace("trimestre_days: jours_trim }", "trimestre_days: jours_trim, " + more + " }"));
    }

    /** The clients' table gains a status, {@code ok} for each client, and their Entity, applied again, maps it. */
    public void clientsWithStatus() {
        execSql(adminDs, "ALTER TABLE connector.t_pc_clients ADD COLUMN statut text");
        execSql(adminDs, "UPDATE connector.t_pc_clients SET statut = 'ok'");
        apply(CLIENTS.replace("map: { client: client }", "map: { client: client, statut: statut }"));
    }

    /** An Entity applied as the hub's own, as this fixture applies its own. */
    public void applyEntity(String yaml) {
        apply(yaml);
    }

    /** A metric applied as the hub's own, as this fixture applies its own. */
    public void applyMetric(String yaml) {
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    public void clean() {
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_pcclient");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'pcclient'");
        TestTables.dropHeld(adminDs, "connector", "t_pc_clients");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_pc_clients'");
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = '" + PERIODS_METRIC + "'");
        execSql(adminDs, "DELETE FROM core.close_snapshot_subject WHERE name LIKE 'pc-%'");
        execSql(adminDs, "DELETE FROM core.close_snapshot WHERE name LIKE 'pc-%'");
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name LIKE 'pc-%'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type LIKE 'decision.pc-%' OR (event_type = "
            + "'metric.published' AND entity_key IN ('" + METRIC + "', '" + PERIODS_METRIC + "'))");
        // its runs and tables, and those of a second feed
        execSql(adminDs, "DELETE FROM connector.connector WHERE name IN ('pc_ventes_writer', 'pc_ventes_writer_2')");
        MetricBuilds.drop(adminDs, PERIODS_METRIC);
        MetricBuilds.drop(adminDs, WAIT_METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_pcvente");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'pcvente'");
        TestTables.dropHeld(adminDs, "connector", "t_pc_ventes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_pc_ventes'");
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

    /** #2301's band table on the orders: palier-2 owes above 1000 with a due date, palier-1 above 100. */
    static final String TABLE = "pc-table";

    private static final String TABLE_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pc-table }
        spec:
          scope: credit
          on: { event: data.row.changed, table: connector.v_pccommande }
          bands:
            - name: palier-2
              when: [ "echu>1000", "echeance>=2026-01-01" ]
              message: "{commande} au palier 2"
            - name: palier-1
              when: [ "echu>100" ]
              message: "{commande} au palier 1 : {echu} €"
          default: { name: hors-palier, message: "{commande} sort", fields: [client] }
          emit: { type: decision.pc-table, key: commande }
        """;

    /** The band table {@link #TABLE}, applied on the orders' view. */
    public void bandTable() {
        process(TABLE, TABLE_YAML, "on_table", VIEW);
    }

    static final String METRIC_TABLE = "pc-m-table";

    /** #2301's band table on the metric: gold above 1000, silver above 100; the default shows the disputed count. */
    private static final String METRIC_TABLE_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pc-m-table }
        spec:
          scope: credit
          on: { event: metric.published, metric: pc_echu }
          bands:
            - name: gold
              when: [ "echu>1000" ]
              message: "{client} : {echu} € ({_disputed} contested)"
            - name: silver
              when: [ "echu>100" ]
              message: "{client} : {echu} €"
          default: { name: standard, message: "{client} : {echu} €" }
          emit: { type: decision.pc-m-table }
        """;

    /** The band table {@link #METRIC_TABLE}, applied on the metric. */
    public void metricBandTable() {
        process(METRIC_TABLE, METRIC_TABLE_YAML, "on_metric", METRIC);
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
