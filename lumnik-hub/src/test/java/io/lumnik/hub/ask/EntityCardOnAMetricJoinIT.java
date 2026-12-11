package io.lumnik.hub.ask;

import static io.lumnik.hub.testsupport.EntityFormulaFixture.PAYMENTS;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.SALES;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * #2288: the chat's card lists an Entity's columns joined from a metric — typed as the view gives them, described by
 * their metric's definition, the figure of the row's group — and says where each comes from, for the guards that read a
 * metric's measures by their origin. #2300: and its formulas, each the figure its Entity declares, composed from metrics.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityCardOnAMetricJoinIT {

    private static final long T = 1L;
    private static final String METRIC = "ecj_echu";
    private static final UUID ORDERS_WRITER = UUID.fromString("23490000-0000-0000-0000-0000000000a1");

    private static final String INVOICES = """
        kind: Entity
        name: EcjFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_ecj_factures
            map: { facture: facture, client: client, solde: solde }
        """;

    private static final String METRIC_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: ecj_echu
        spec:
          scope: credit
          title: Échu
          source:
            entity: EcjFacture
          materialize: true
          by: [client]
          measures:
            echu: { sum: solde, unit: EUR }
        """;

    private static final String ORDERS = """
        kind: Entity
        name: EcjCommande
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_ecj_commandes
            map: { commande: commande, client: client }
        joins:
          - metric: ecj_echu
            on: { client: client }
            map: { echu: echu }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject EntitySchemaBuilder cards;
    @Inject AskToSqlAgent agent;
    @Inject EntityRegistry registry;
    @Inject SchemaCardStore store;
    @InjectMock @Analytic ChatPort chatPort;

    private EntityFormulaFixture formulas;

    @BeforeEach
    void seed() throws Exception {
        formulas = new EntityFormulaFixture(adminDs, entities, registry, metrics, store);
        clean();
        EntitySourceTableFixture.create(adminDs, T, "t_ecj_factures", "v_ecjfacture", "facture", "client", "solde numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_ecj_commandes", "v_ecjcommande", "commande", "client");
        RegisteredTables.register(adminDs, T, "t_ecj_factures");
        RegisteredTables.register(adminDs, T, "t_ecj_commandes");
        apply(INVOICES);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(METRIC_YAML), METRIC_YAML, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        apply(ORDERS);
        execSql(adminDs, "INSERT INTO connector.t_ecj_commandes (tenant_id, commande, client) VALUES (" + T
            + ", 'O-1', 'C-1')");
        execSql(adminDs, "INSERT INTO connector.t_ecj_factures (tenant_id, facture, client, solde) VALUES (" + T
            + ", 'F-1', 'C-1', 500)");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, METRIC);
    }

    @AfterEach
    void clean() {
        formulas.drop();
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_ecjcommande");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'ecjcommande'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND entity_key = '"
            + METRIC + "'");
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_ecjfacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'ecjfacture'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_ecj_factures, connector.t_ecj_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_ecj_factures', 't_ecj_commandes')");
        execSql(adminDs, "DELETE FROM connector.connector_run WHERE connector_id = '" + ORDERS_WRITER + "'");
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + ORDERS_WRITER + "'");
    }

    private void apply(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    }

    /**
     * A question that reads a joined column learns, in its rows' snapshot, whether the metric has a result: with none,
     * every joined value is empty, and the answer says the metric is being computed — never « none ».
     */
    @Test
    void aReadOfAJoinedColumnKnowsWhetherItsMetricHasAResult() {
        SchemaCard card = new SchemaCard("credit", cards.resolve(T, "credit"));
        String sql = "SELECT commande, echu FROM connector.v_ecjcommande";
        assertThat(agent.read(T, Optional.empty(), sql, card, Set.of(), Set.of(), Set.of(METRIC)).joined().get(METRIC)
            .computing()).isFalse();
        execSql(adminDs, "DELETE FROM core.metric_generation WHERE tenant_id = " + T + " AND metric = '" + METRIC + "'");
        assertThat(agent.read(T, Optional.empty(), sql, card, Set.of(), Set.of(), Set.of(METRIC)).joined().get(METRIC)
            .computing()).isTrue();
    }

    /**
     * #2349: an answer that reads a joined column is as old as the result it read, never dated by the orders' newer
     * file alone.
     */
    @Test
    void anAnswerReadingAJoinedColumnIsAsOldAsItsResult() {
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + ORDERS_WRITER + "', " + T + ", 'ecj-orders', 'csv-file', '{}'::jsonb, true, "
            + "ARRAY['credit'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (" + T + ", 'w2349', 'connector', 't_ecj_commandes', '{}', '"
            + ORDERS_WRITER + "')");
        execSql(adminDs, "INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, "
            + "started_at, ended_at, source_coverage_at) VALUES (" + T + ", '" + ORDERS_WRITER + "', 'Completed', "
            + "'Incremental', 'test', '2026-12-09T06:00:00Z', '2026-12-09T06:01:00Z', '2026-12-09T06:00:00Z')");
        execSql(adminDs, "UPDATE core.metric_generation SET as_of = '2026-12-07T06:00:00Z' WHERE tenant_id = " + T
            + " AND metric = '" + METRIC + "' AND current");
        store.save(T, "legacy-erp", new SchemaCard("credit", cards.resolve(T, "credit")));
        Mockito.when(chatPort.chat(Mockito.anyString()))
            .thenReturn("SELECT commande, echu FROM connector.v_ecjcommande").thenReturn("O-1 : 500 EUR échus.");

        AskResult r = agent.ask(T, "credit", "Quel est l'échu de chaque commande ?", "fr");

        assertThat(r.abstained()).as(r.answer()).isFalse();
        assertThat(r.dataAsOf()).isEqualTo("2026-12-07T06:00:00Z");
    }

    @Test
    void theCardListsTheJoinedColumnAndWhereItComesFrom() {
        SchemaCard.Table orders = cards.resolve(T, "credit").stream()
            .filter(t -> t.name().equals("connector.v_ecjcommande")).findFirst().orElseThrow();
        SchemaCard.Column echu = orders.columns().stream().filter(c -> c.name().equals("echu")).findFirst().orElseThrow();
        assertThat(echu.pgType()).isEqualTo("numeric");
        assertThat(echu.description()).contains("Échu").contains("sum(solde)").contains("client");
        assertThat(orders.joined()).containsExactly(new SchemaCard.Joined("echu", METRIC, "Échu", List.of("client"),
            List.of("client"), "sum(solde) (EUR)", false));
        assertThat(orders.columns()).extracting(SchemaCard.Column::name).doesNotContain("_ecj_echu_generation");
    }

    /**
     * #2300: a formula over a metric with no result reads empty on every row. An answer that reads it says, by its title,
     * that the metric is being computed — never rows of nothing — and the card says what it is composed from.
     */
    @Test
    void aFormulaOverAMetricBeingComputedSaysSo() throws Exception {
        formulas.seed(List.of(T));
        formulas.apply(commercial(TAUX));
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T
            + ", 'M-1', 'V-01')");
        execSql(adminDs, "INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + T
            + ", 'L-1', 'V-01', 100000)");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, SALES);   // ef_encaisse applied, not computed yet
        List<SchemaCard.Table> tables = cards.resolve(T, "ventes");
        store.save(T, "legacy-erp", new SchemaCard("ventes", tables));
        Mockito.when(chatPort.chat(Mockito.anyString()))
            .thenReturn("SELECT commercial, taux_encaisse FROM connector.v_efcommercial").thenReturn("V-01 : 0 %.");

        AskResult r = agent.ask(T, "ventes", "Quel est le taux d'encaissement de chaque commercial ?", "fr");

        assertThat(r.answer()).startsWith("L'indicateur « Encaissé » est en cours de calcul")
            .endsWith("reposez la question dans un instant.");
        assertThat(r.abstained()).isTrue();
        assertThat(r.rows()).as("never rows of nothing").isEmpty();
        SchemaCard.Table commercials = tables.stream().filter(t -> t.name().equals("connector.v_efcommercial"))
            .findFirst().orElseThrow();
        assertThat(commercials.composed()).extracting(SchemaCard.Composed::column, SchemaCard.Composed::metrics)
            .containsExactly(tuple("taux_encaisse", List.of(PAYMENTS, SALES)));
    }

    /**
     * #2300: both metrics computed, a read of the formula row by row runs as written and is answered from its rows —
     * the guards that refuse its sum let a filter on it through.
     */
    @Test
    void aFormulaOverComputedMetricsIsReadRowByRow() throws Exception {
        formulas.seed(List.of(T));
        formulas.apply(commercial(TAUX));
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T
            + ", 'M-1', 'V-01'), (" + T + ", 'M-2', 'V-02')");
        // V-01: 85750 / (100000 - 2000) = 87.5 %; V-02: 38000 / 40000 = 95.0 %
        execSql(adminDs, "INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + T
            + ", 'L-1', 'V-01', 100000), (" + T + ", 'L-2', 'V-01', -2000), (" + T + ", 'L-3', 'V-02', 40000)");
        execSql(adminDs, "INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES (" + T
            + ", 'P-1', 'V-01', 85750), (" + T + ", 'P-2', 'V-02', 38000)");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, SALES);
        MetricBuilds.publish(adminDs, refreshes, materializer, T, PAYMENTS);
        store.save(T, "legacy-erp", new SchemaCard("ventes", cards.resolve(T, "ventes")));
        Mockito.when(chatPort.chat(Mockito.anyString()))
            .thenReturn("SELECT commercial, taux_encaisse FROM connector.v_efcommercial WHERE taux_encaisse >= 90")
            .thenReturn("V-02 : 95 %.");

        AskResult r = agent.ask(T, "ventes", "Quels commerciaux ont un taux d'encaissement d'au moins 90 % ?", "fr");

        assertThat(r.abstained()).as(r.answer()).isFalse();
        assertThat(r.answer()).isEqualTo("V-02 : 95 %.");
        assertThat(r.sql()).contains("taux_encaisse >= 90");
        assertThat(r.rows()).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("commercial", "V-02");
            assertThat((BigDecimal) row.get("taux_encaisse")).isEqualByComparingTo("95.0");
        });
    }
}
