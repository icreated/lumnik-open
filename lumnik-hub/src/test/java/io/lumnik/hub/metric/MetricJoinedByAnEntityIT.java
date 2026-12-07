package io.lumnik.hub.metric;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.sql.Connection;
import java.util.List;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2288: a metric an Entity joins keeps what the join reads. Its delete, and a re-apply that would break the join, are
 * a {@code 409} naming the Entity; a re-apply that keeps it is applied, and the Entity reads its next generation
 * without being applied again.
 */
@QuarkusTest
class MetricJoinedByAnEntityIT {

    private static final long T = 2L;
    private static final String METRIC = "mjbe_echu";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject AgroalDataSource defaultDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;

    private static final String INVOICES = """
        kind: Entity
        name: MjbeFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_mjbe_factures
            map: { facture: facture, client: client, solde: solde, statut: statut, echeance: echeance, emise: emise }
        """;

    private static final String ORDERS = """
        kind: Entity
        name: MjbeCommande
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_mjbe_commandes
            map: { commande: commande, client: client, montant: montant }
        joins:
          - metric: mjbe_echu
            on: { client: client }
            map: { echu: echu }
        """;

    private static String metric(String scope, String materialize, String by, String measures, String where) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: mjbe_echu
            spec:
              scope: %s
              title: Échu
              source:
                entity: MjbeFacture
              materialize: %s
              by: %s
            %s  measures:
                %s
            """.formatted(scope, materialize, by, where, measures);
    }

    private static final String ECHU = "echu: { sum: solde, unit: EUR }";

    private static String holding() {
        return metric("credit", "true", "[client]", ECHU, "");
    }

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, T, "t_mjbe_factures", "v_mjbefacture", "facture", "client",
            "solde numeric", "statut", "echeance date", "reste numeric", "emise timestamptz");
        EntitySourceTableFixture.create(adminDs, T, "t_mjbe_commandes", "v_mjbecommande", "commande", "client",
            "montant numeric");
        RegisteredTables.register(adminDs, T, "t_mjbe_factures");
        RegisteredTables.register(adminDs, T, "t_mjbe_commandes");
        entities.apply(new EntityManifestParser().parse(INVOICES), INVOICES, null, T);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(holding()), holding(), null, T))
            .isInstanceOf(MetricApplyResult.Applied.class);
        entities.apply(new EntityManifestParser().parse(ORDERS), ORDERS, null, T);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_mjbecommande, connector.v_mjbelecture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name IN ('mjbecommande', 'mjbelecture')");
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_mjbefacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'mjbefacture'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_mjbe_factures, connector.t_mjbe_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_mjbe_factures', 't_mjbe_commandes')");
    }

    private ValidatableResponse applyMetric(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(yaml).post("/api/metrics/apply").then();
    }

    private void refusedNamingTheEntity(String yaml, String why) {
        applyMetric(yaml).statusCode(409).body("error", Matchers.containsString("MjbeCommande"))
            .body("error", Matchers.containsString(why));
    }

    @Test
    void aDeleteIsRefusedNamingTheEntity() {
        given().header("X-Tenant-Id", String.valueOf(T)).delete("/api/metrics/" + METRIC).then().statusCode(409)
            .body("error", Matchers.containsString("MjbeCommande"));
        assertThat(Jdbc.exists(adminDs, "MetricJoinedByAnEntityIT.kept", "SELECT 1 FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, METRIC))).isTrue();
    }

    @Test
    void aReapplyThatStopsMaterialisingIsRefused() {
        refusedNamingTheEntity(metric("credit", "false", "[client]", ECHU, ""), "materialize");
    }

    @Test
    void aReapplyByAnotherKeyIsRefused() {
        refusedNamingTheEntity(metric("credit", "true", "[statut]", ECHU, ""), "by");
    }

    @Test
    void aReapplyWithoutAMappedMeasureIsRefused() {
        refusedNamingTheEntity(metric("credit", "true", "[client]", "factures: { count: rows }", ""), "echu");
    }

    @Test
    void aReapplyInAnotherScopeIsRefused() {
        String both = INVOICES.replace("scopes: [credit]", "scopes: [credit, sales]");
        entities.apply(new EntityManifestParser().parse(both), both, null, T);   // a metric's scope is one of its entity's
        refusedNamingTheEntity(metric("sales", "true", "[client]", ECHU, ""), "scope");
    }

    @Test
    void aReapplyThatRetypesAMappedMeasureIsRefused() {
        refusedNamingTheEntity(metric("credit", "true", "[client]", "echu: { max: echeance }", ""), "type");
    }

    @Test
    void aReapplyThatOnlyWidensAMappedMeasureIsApplied() {
        // a sum read as a count: both numbers, so the Entity's view reads it as it is
        applyMetric(metric("credit", "true", "[client]", "echu: { count: rows }", "")).statusCode(200);
    }

    @Test
    void aReapplyOverTheJoiningEntityIsACycle() {
        refusedNamingTheEntity(metric("credit", "true", "[client]", "echu: { sum: montant, unit: EUR }", "")
            .replace("entity: MjbeFacture", "entity: MjbeCommande"), "cycle");
    }

    @Test
    void aReapplyThatChangesWhatAMissingGroupReadsIsRefused() {
        // a sum over no row is 0, an average unknown: the Entity's view says which it read when it was compiled
        refusedNamingTheEntity(metric("credit", "true", "[client]", "echu: { avg: solde, unit: EUR }", ""),
            "missing group");
    }

    @Test
    void aMetricMadeInvalidByItsEntityCanBeAppliedAgain() {
        String withoutSolde = INVOICES.replace("solde: solde, ", "reste: reste, ");
        entities.apply(new EntityManifestParser().parse(withoutSolde), withoutSolde, null, T);
        assertThat(Jdbc.queryOne(adminDs, "MetricJoinedByAnEntityIT.status", "SELECT status FROM core.metric_manifest "
            + "WHERE name = ?", ps -> ps.setString(1, METRIC), rs -> rs.getString(1))).contains("invalid");
        applyMetric(metric("credit", "true", "[client]", "echu: { sum: reste, unit: EUR }", "")).statusCode(200);
    }

    @Test
    void anEntityJoiningInFlowStyleStillHoldsItsMetric() {
        String flow = ORDERS.replace("""
            joins:
              - metric: mjbe_echu
                on: { client: client }
                map: { echu: echu }
            """, "joins: [ { \"metric\" : mjbe_echu, on: { client: client }, map: { echu: echu } } ]\n");
        assertThat(flow).doesNotContain("metric:");
        entities.apply(new EntityManifestParser().parse(flow), flow, null, T);
        given().header("X-Tenant-Id", String.valueOf(T)).delete("/api/metrics/" + METRIC).then().statusCode(409);
    }

    @Test
    void aReshapeOfTheJoiningEntityOverAnInvalidMetricStillRebuildsItsView() throws Exception {
        String withoutSolde = INVOICES.replace("solde: solde, ", "reste: reste, ");
        entities.apply(new EntityManifestParser().parse(withoutSolde), withoutSolde, null, T);
        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", "t_mjbe_commandes", List.of("montant"),
                tx -> Jdbc.update(tx, "MetricJoinedByAnEntityIT.widen", "ALTER TABLE connector.t_mjbe_commandes "
                    + "ALTER COLUMN montant TYPE numeric(20,4)", ps -> {}));
        }
        assertThat(Jdbc.queryOne(adminDs, "MetricJoinedByAnEntityIT.type", "SELECT format_type(a.atttypid, a.atttypmod) "
            + "FROM pg_attribute a WHERE a.attrelid = 'connector.v_mjbecommande'::regclass AND a.attname = 'echu'",
            ps -> {}, rs -> rs.getString(1))).as("the joined value keeps the type it had").contains("numeric");
    }

    @Test
    void anEntityReapplyThatTurnsAJoinedDateKeyIntoTextInvalidatesTheMetric() {
        // a metric by the invoices' due date, joined on the orders' own date
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_mjbecommande");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'mjbecommande'");
        execSql(adminDs, "ALTER TABLE connector.t_mjbe_commandes ADD COLUMN jour date");
        RegisteredTables.register(adminDs, T, "t_mjbe_commandes");
        applyMetric(metric("credit", "true", "[echeance]", ECHU, "")).statusCode(200);
        String byDay = ORDERS.replace("montant: montant }", "montant: montant, jour: jour }")
            .replace("on: { client: client }", "on: { echeance: jour }");
        entities.apply(new EntityManifestParser().parse(byDay), byDay, null, T);

        String dueAsText = INVOICES.replace("echeance: echeance", "statut: echeance").replace("statut: statut, ", "");
        entities.apply(new EntityManifestParser().parse(dueAsText), dueAsText, null, T);

        assertThat(Jdbc.queryOne(adminDs, "MetricJoinedByAnEntityIT.status", "SELECT status FROM core.metric_manifest "
            + "WHERE name = ?", ps -> ps.setString(1, METRIC), rs -> rs.getString(1))).contains("invalid");
    }

    /**
     * A reshape of the metric's entity drops its compute view and rebuilds an Entity built on that entity's view before
     * it compiles the metric again: that Entity, joining the metric on a day, still meets its points by their day — its
     * last generation stands meanwhile, so a key compared as text would read an invented 0.
     */
    @Test
    void aReshapeRebuildingAJoinerBeforeItsMetricStillMeetsAnInstantKeyByItsDay() throws Exception {
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_mjbecommande");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'mjbecommande'");
        applyMetric(metric("credit", "true", "[echeance]", ECHU, "")).statusCode(200);
        String reader = """
            kind: Entity
            name: MjbeLecture
            scopes: [credit]
            match: [facture]
            sources:
              - table: v_mjbefacture
                map: { facture: facture, echeance: jour, solde: solde_lu }
            joins:
              - metric: mjbe_echu
                on: { echeance: jour }
                map: { echu: echu }
            """;
        entities.apply(new EntityManifestParser().parse(reader), reader, null, T);
        execSql(adminDs, "INSERT INTO connector.t_mjbe_factures (tenant_id, facture, client, solde, echeance, emise) VALUES "
            + "(2, 'F-1', 'C-1', 100, '2026-01-05', '2026-01-05 10:00:00+00')");
        build();
        assertThat(echuOf("v_mjbelecture", "facture", "F-1")).isEqualByComparingTo("100");

        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", "t_mjbe_factures", List.of("solde"),
                tx -> Jdbc.update(tx, "MetricJoinedByAnEntityIT.widen", "ALTER TABLE connector.t_mjbe_factures "
                    + "ALTER COLUMN solde TYPE numeric(20,4)", ps -> {}));
        }
        assertThat(echuOf("v_mjbelecture", "facture", "F-1")).as("still its point, never an invented 0")
            .isEqualByComparingTo("100");
    }

    /**
     * The joining Entity rebuilt while its metric was invalid (no compute view, no generation), the metric made valid
     * again and computed: the Entity still meets its date key at the day — never a text comparison that misses every
     * point and reads an invented 0.
     */
    @Test
    void aJoinerRebuiltWhileItsMetricWasInvalidMeetsItsDayOnceTheMetricIsBack() throws Exception {
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_mjbecommande");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'mjbecommande'");
        execSql(adminDs, "ALTER TABLE connector.t_mjbe_commandes ADD COLUMN jour date");
        RegisteredTables.register(adminDs, T, "t_mjbe_commandes");
        applyMetric(metric("credit", "true", "[echeance]", ECHU, "")).statusCode(200);
        String byDay = ORDERS.replace("montant: montant }", "montant: montant, jour: jour }")
            .replace("on: { client: client }", "on: { echeance: jour }");
        entities.apply(new EntityManifestParser().parse(byDay), byDay, null, T);
        execSql(adminDs, "INSERT INTO connector.t_mjbe_factures (tenant_id, facture, client, solde, echeance) VALUES "
            + "(2, 'F-1', 'C-1', 100, '2026-01-05')");
        execSql(adminDs, "INSERT INTO connector.t_mjbe_commandes (tenant_id, commande, client, jour) VALUES (2, 'O-1', 'C-1', "
            + "'2026-01-05')");

        String withoutSolde = INVOICES.replace("solde: solde, ", "reste: reste, ");
        entities.apply(new EntityManifestParser().parse(withoutSolde), withoutSolde, null, T);   // the metric turns invalid
        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", "t_mjbe_commandes", List.of("montant"),
                tx -> Jdbc.update(tx, "MetricJoinedByAnEntityIT.widen", "ALTER TABLE connector.t_mjbe_commandes "
                    + "ALTER COLUMN montant TYPE numeric(20,4)", ps -> {}));
        }
        entities.apply(new EntityManifestParser().parse(INVOICES), INVOICES, null, T);   // valid again
        build();

        assertThat(echuOf("v_mjbecommande", "commande", "O-1")).isEqualByComparingTo("100");
    }

    @Test
    void anEntityJoiningAnEscapedNameStillHoldsItsMetric() {
        String escaped = ORDERS.replace("- metric: mjbe_echu", "- metric: \"mjbe_\\u0065chu\"");
        assertThat(escaped).doesNotContain("mjbe_echu");
        entities.apply(new EntityManifestParser().parse(escaped), escaped, null, T);
        given().header("X-Tenant-Id", String.valueOf(T)).delete("/api/metrics/" + METRIC).then().statusCode(409);
    }

    private BigDecimal echuOf(String view, String key, String value) {
        return Jdbc.transaction(defaultDs, "MetricJoinedByAnEntityIT.echuOf", c -> {
            TenantRlsScope.applyToOwnTransaction(c, T);
            return Jdbc.queryOne(c, "MetricJoinedByAnEntityIT.echu", "SELECT echu FROM connector." + view + " WHERE " + key
                + " = ?", ps -> ps.setString(1, value), rs -> rs.getBigDecimal(1)).orElseThrow();
        });
    }

    @Test
    void aReapplyThatKeepsTheJoinIsAppliedAndItsNextGenerationIsRead() {
        applyMetric(metric("credit", "true", "[client]", ECHU, "  where: [statut=ouverte]\n")).statusCode(200);
        execSql(adminDs, "INSERT INTO connector.t_mjbe_factures (tenant_id, facture, client, solde, statut) VALUES "
            + "(2, 'F-1', 'C-1', 100, 'ouverte'), (2, 'F-2', 'C-1', 50, 'payée')");
        execSql(adminDs, "INSERT INTO connector.t_mjbe_commandes (tenant_id, commande, client) VALUES (2, 'O-1', 'C-1')");
        build();
        BigDecimal echu = Jdbc.transaction(defaultDs, "MetricJoinedByAnEntityIT.read", c -> {
            TenantRlsScope.applyToOwnTransaction(c, T);
            return Jdbc.queryOne(c, "MetricJoinedByAnEntityIT.echu", "SELECT echu FROM connector.v_mjbecommande "
                + "WHERE commande = 'O-1'", ps -> {}, rs -> rs.getBigDecimal(1)).orElseThrow();
        });
        assertThat(echu).isEqualByComparingTo("100");
    }

    private void build() {
        MetricBuilds.publish(adminDs, refreshes, materializer, T, METRIC);
    }
}
