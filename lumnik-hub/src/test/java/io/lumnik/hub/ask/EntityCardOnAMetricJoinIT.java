package io.lumnik.hub.ask;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2288: the chat's card lists an Entity's columns joined from a metric — typed as the view gives them, described by
 * their metric's definition, the figure of the row's group — and says where each comes from, for the guards that read a
 * metric's measures by their origin.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityCardOnAMetricJoinIT {

    private static final long T = 1L;
    private static final String METRIC = "ecj_echu";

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

    @BeforeEach
    void seed() throws Exception {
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
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_ecjcommande");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'ecjcommande'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND entity_key = '"
            + METRIC + "'");
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_ecjfacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'ecjfacture'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_ecj_factures, connector.t_ecj_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_ecj_factures', 't_ecj_commandes')");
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
}
