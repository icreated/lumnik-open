package io.lumnik.hub.entity;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.EntitySchemaBuilder;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricCompiler;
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
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2288: an Entity joins a materialised metric. Its rows carry the metric's values for their group, typed, read from the
 * tenant's current generation, with that generation's id, version, as of and computed at — under RLS, each tenant its
 * own; no generation reads NULL, a generation without the key's point reads 0 for a sum or a count.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityMetricJoinIT {

    private static final long T2 = 2L;
    private static final long T3 = 3L;
    private static final String METRIC = "emj_echu";

    @Inject AgroalDataSource defaultDs;
    @Inject @DataSource("ask") AgroalDataSource askDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject EntitySchemaBuilder cards;

    private static final String INVOICES = """
        kind: Entity
        name: EmjFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_emj_factures
            map: { facture: facture, client: client, solde: solde }
        """;

    private static String metric(String by, String key) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: credit
              title: Échu
              source:
                entity: %s
              materialize: true
              by: [%s]
              measures:
                echu: { sum: solde, unit: EUR }
                factures: { count: rows }
                plus_gros: { max: solde, unit: EUR }
            """.formatted(METRIC, key, by);
    }

    private static final String ORDERS = """
        kind: Entity
        name: EmjCommande
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_emj_commandes
            map: { commande: commande, client: client }
        joins:
          - metric: emj_echu
            on: { client: client }
            map: { echu: echu, factures: factures, plus_gros: plus_gros }
        """;

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, T2, "t_emj_factures", "v_emjfacture", "facture", "client", "solde numeric");
        EntitySourceTableFixture.create(adminDs, T2, "t_emj_commandes", "v_emjcommande", "commande", "client");
        for (long t : new long[] {T2, T3}) {
            RegisteredTables.register(adminDs, t, "t_emj_factures");
            RegisteredTables.register(adminDs, t, "t_emj_commandes");
        }
        apply(INVOICES);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(metric("client", "EmjFacture")),
            metric("client", "EmjFacture"), null, DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        apply(ORDERS);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_emjcommande");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'emjcommande'");
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_emjfacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'emjfacture'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_emj_factures, connector.t_emj_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_emj_factures', 't_emj_commandes')");
    }

    private void apply(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    }

    private void invoice(long tenant, String facture, String client, String solde) {
        execSql(adminDs, "INSERT INTO connector.t_emj_factures (tenant_id, facture, client, solde) VALUES (" + tenant
            + ", '" + facture + "', '" + client + "', " + solde + ")");
    }

    private void order(long tenant, String commande, String client) {
        execSql(adminDs, "INSERT INTO connector.t_emj_commandes (tenant_id, commande, client) VALUES (" + tenant + ", '"
            + commande + "', '" + client + "')");
    }

    private long build(long tenant) {
        return MetricBuilds.publish(adminDs, refreshes, materializer, tenant, METRIC);
    }

    /** The order's row as {@code tenant} reads the Entity's view, under row-level security. */
    private Map<String, Object> row(long tenant, String commande) {
        return Jdbc.transaction(defaultDs, "EntityMetricJoinIT.row", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            return Jdbc.queryOne(c, "EntityMetricJoinIT.read", "SELECT * FROM connector.v_emjcommande WHERE commande = ?",
                ps -> ps.setString(1, commande), rs -> {
                    Map<String, Object> out = new HashMap<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++)
                        out.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    return out;
                }).orElseThrow();
        });
    }

    @Test
    void aRowCarriesItsGroupsValuesAndTheGenerationItWasReadFrom() {
        invoice(T2, "F-1", "C-201", "6400.00");
        invoice(T2, "F-2", "C-201", "7200.00");
        order(T2, "O-2", "C-201");
        long generation = build(T2);

        Map<String, Object> r = row(T2, "O-2");
        assertThat((BigDecimal) r.get("echu")).isEqualByComparingTo("13600.00");
        assertThat(((Number) r.get("factures")).longValue()).isEqualTo(2);
        assertThat((BigDecimal) r.get("plus_gros")).isEqualByComparingTo("7200.00");
        assertThat(((Number) r.get("_emj_echu_generation")).longValue()).isEqualTo(generation);
        assertThat(((Number) r.get("_emj_echu_definition_version")).intValue()).isEqualTo(1);
        assertThat(r.get("_emj_echu_computed_at")).isNotNull();
        assertThat(r).containsKey("_emj_echu_as_of");
    }

    /** #2288 PR 3: the chat's card lists the joined columns, never the reserved ones that say which result was read. */
    @Test
    void theAskCardListsAMetricsColumnsAndNotItsReservedOnes() {
        SchemaCard.Table orders = cards.resolve(T2, "credit").stream()
            .filter(t -> t.name().equals(EntitySchemaBuilder.cardTableName("EmjCommande"))).findFirst().orElseThrow();
        assertThat(orders.columns()).extracting(SchemaCard.Column::name).containsExactly("commande", "client", "echu",
            "factures", "plus_gros");
        assertThat(orders.joined()).extracting(SchemaCard.Joined::column).containsExactly("echu", "factures", "plus_gros");
    }

    @Test
    void noCurrentGenerationReadsNullEverywhere() {
        order(T2, "O-2", "C-201");
        Map<String, Object> r = row(T2, "O-2");
        assertThat(r).containsKeys("echu", "factures", "_emj_echu_generation");
        assertThat(r.get("echu")).isNull();
        assertThat(r.get("factures")).as("no generation: never an invented zero").isNull();
        assertThat(r.get("_emj_echu_generation")).isNull();
    }

    @Test
    void aKeyWithoutAPointReadsZeroForSumAndCountAndItsGeneration() {
        invoice(T2, "F-1", "C-201", "6400.00");
        order(T2, "O-9", "C-999");   // no invoice of C-999: no point in the generation
        long generation = build(T2);

        Map<String, Object> r = row(T2, "O-9");
        assertThat((BigDecimal) r.get("echu")).isEqualByComparingTo("0");
        assertThat(((Number) r.get("factures")).longValue()).isZero();
        assertThat(r.get("plus_gros")).as("a max over nothing stays unknown").isNull();
        assertThat(((Number) r.get("_emj_echu_generation")).longValue()).isEqualTo(generation);
    }

    @Test
    void severalPointsOnOneKeyReadUnknownAndNeverDuplicateTheRow() {
        invoice(T2, "F-1", "1", "100");
        invoice(T2, "F-2", "1.0", "40");   // two groups of the metric, one key once normalised
        order(T2, "O-1", "1");
        build(T2);

        long rows = Jdbc.transaction(defaultDs, "EntityMetricJoinIT.count", c -> {
            TenantRlsScope.applyToOwnTransaction(c, T2);
            return Jdbc.queryOne(c, "EntityMetricJoinIT.n", "SELECT count(*) FROM connector.v_emjcommande WHERE commande = 'O-1'",
                ps -> {}, rs -> rs.getLong(1)).orElseThrow();
        });
        assertThat(rows).isEqualTo(1);
        assertThat(row(T2, "O-1").get("echu")).as("which of the two? unknown, never a guess").isNull();
    }

    @Test
    void aRowWithoutAKeyReadsUnknownNotZero() {
        invoice(T2, "F-1", "C-201", "100");
        execSql(adminDs, "INSERT INTO connector.t_emj_commandes (tenant_id, commande, client) VALUES (2, 'O-0', NULL)");
        build(T2);

        Map<String, Object> r = row(T2, "O-0");
        assertThat(r.get("echu")).isNull();
        assertThat(r.get("factures")).as("a row that meets no group by its key is not a group of nothing").isNull();
    }

    @Test
    void theAskReaderCompilesTheEntitysSourcesWithoutReadingTheMetric() {
        EntityManifest orders = new EntityManifestParser().parse(ORDERS);
        Jdbc.transaction(askDs, "EntityMetricJoinIT.ask", c -> {
            TenantRlsScope.applyToOwnTransaction(c, T2);
            EntityViewCompiler.sources(c, orders);
        });
    }

    /**
     * A read of one row looks its point up by the generation's index, whatever the metric's size: never a scan, a
     * normalisation or a grouping of every point of the generation (#2290 review).
     */
    @Test
    void aReadOfOneRowLooksItsPointUpByIndex() {
        execSql(adminDs, "INSERT INTO connector.t_emj_factures (tenant_id, facture, client, solde) SELECT 2, 'F-' || g, "
            + "'C-' || g, g FROM generate_series(1, 5000) g");
        order(T2, "O-1", "C-42");
        build(T2);
        execSql(adminDs, "ANALYZE core.metric_point");
        execSql(adminDs, "ANALYZE core.metric_generation");

        String plan = Jdbc.transaction(defaultDs, "EntityMetricJoinIT.plan", c -> {
            TenantRlsScope.applyToOwnTransaction(c, T2);
            return String.join("\n", Jdbc.query(c, "EntityMetricJoinIT.explain",
                "EXPLAIN SELECT * FROM connector.v_emjcommande WHERE commande = 'O-1'", ps -> {}, rs -> rs.getString(1)));
        });
        assertThat(plan).contains("metric_point_join_key_idx").doesNotContain("Seq Scan on metric_point");
        assertThat((BigDecimal) row(T2, "O-1").get("echu")).isEqualByComparingTo("42");
    }

    @Test
    void aGenerationComputedBeforeItsKeysWereStoredReadsAbsentAndIsComputedAgain() {
        invoice(T2, "F-1", "C-201", "6400.00");
        order(T2, "O-2", "C-201");
        build(T2);
        // as a generation built before join keys were stored
        execSql(adminDs, "UPDATE core.metric_generation SET joinable = false WHERE metric = '" + METRIC + "'");
        execSql(adminDs, "UPDATE core.metric_point SET join_key = NULL");

        assertThat(row(T2, "O-2").get("echu")).as("absent, never an invented 0").isNull();
        apply(ORDERS);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.metric_refresh WHERE metric = '" + METRIC + "'"))
            .as("the join asks for a result it can read").isPositive();
    }

    @Test
    void anotherTenantsPointsNeverJoin() {
        invoice(T2, "F-1", "C-201", "6400.00");
        order(T2, "O-2", "C-201");
        order(T3, "O-2", "C-201");
        build(T2);

        assertThat(row(T3, "O-2").get("echu")).as("tenant 3 has no generation").isNull();
        assertThat((BigDecimal) row(T2, "O-2").get("echu")).isEqualByComparingTo("6400.00");
    }

    @Test
    void aNewGenerationIsReadWithoutReapplyingTheEntity() {
        invoice(T2, "F-1", "C-201", "6400.00");
        order(T2, "O-2", "C-201");
        build(T2);
        invoice(T2, "F-2", "C-201", "1500.00");
        long second = build(T2);

        Map<String, Object> r = row(T2, "O-2");
        assertThat((BigDecimal) r.get("echu")).isEqualByComparingTo("7900.00");
        assertThat(((Number) r.get("_emj_echu_generation")).longValue()).isEqualTo(second);
    }

    @Test
    void aNumericKeyMeetsWhateverItsText() {
        // the invoices' client as a number, the orders' as the text an ERP wrote: 201 and 201.0 are one key
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_emjcommande, " + MetricCompiler.viewName(METRIC) + ", "
            + MetricCompiler.computeViewName(METRIC) + ", connector.v_emjfacture");
        execSql(adminDs, "ALTER TABLE connector.t_emj_factures ALTER COLUMN client TYPE numeric USING client::numeric");
        apply(INVOICES);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(metric("client", "EmjFacture")),
            metric("client", "EmjFacture"), null, DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
        apply(ORDERS);
        execSql(adminDs, "INSERT INTO connector.t_emj_factures (tenant_id, facture, client, solde) VALUES (2, 'F-1', 201, 500)");
        order(T2, "O-1", "201.0");
        build(T2);

        assertThat((BigDecimal) row(T2, "O-1").get("echu")).isEqualByComparingTo("500");
    }
}
