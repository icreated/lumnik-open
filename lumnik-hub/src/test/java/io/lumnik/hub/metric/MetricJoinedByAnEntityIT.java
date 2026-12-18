package io.lumnik.hub.metric;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.MetricSchemaBuilder;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.entity.EntityFormulaCitation;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.unit.UnitsManifestParser;
import io.lumnik.hub.unit.UnitsStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    @Inject UnitsStore units;
    @Inject MetricSchemaBuilder metricCards;
    @Inject EntityRegistry registry;
    @Inject SchemaCardStore cards;

    /** #2300's commercial and its metrics, when a test seeds them ({@link #commercialWithNet}). */
    private EntityFormulaFixture formulas;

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
        if (formulas != null) formulas.drop();
        execSql(adminDs, "DELETE FROM core.units_manifest WHERE owner_tenant_id = " + T);
        execSql(adminDs, "DELETE FROM connector.schema_card WHERE tenant_id = " + T + " AND scope = 'credit'");
        execSql(adminDs, "DELETE FROM connector.connector WHERE name = 'mjbe_w'");   // cascades to its runs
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

    /**
     * #2300: a re-apply that leaves a formula of a joining Entity over two units is refused naming the Entity, as a broken
     * join is: the Entity's apply checked its units against the metric as it was. The metric keeps its definition.
     */
    @Test
    void aReapplyThatBreaksAFormulasUnitIsRefused() throws Exception {
        commercialWithNet();
        String yaml = salesYaml();
        int version = salesVersion();
        String kiloEuros = EntityFormulaFixture.SALES_METRIC.replace("least(montant_ht, 0)\", unit: EUR",
            "least(montant_ht, 0)\", unit: kEUR");
        assertThat(kiloEuros).as("avoirs alone in kEUR").contains("unit: kEUR").contains("unit: EUR");

        applySales(kiloEuros).statusCode(409)
            .body("error", Matchers.equalTo("metric 'ef_ventes' is joined by entity EfCommercial: formulas.net.formula: "
                + "'-' needs one unit on every side, not ca (EUR) and avoirs (kEUR) — change the entity's formula or the "
                + "metric's unit first"));
        assertThat(salesYaml()).as("the stored definition is unchanged").isEqualTo(yaml);
        assertThat(salesVersion()).isEqualTo(version);
    }

    /** #2300: a re-apply that keeps the units a formula reads is a new definition version, as one under a bare join. */
    @Test
    void aReapplyThatKeepsAFormulasUnitsIsApplied() throws Exception {
        commercialWithNet();
        int version = salesVersion();
        String filtered = EntityFormulaFixture.SALES_METRIC.replace("  by: [commercial]\n",
            "  where: [montant_ht<=1000000]\n  by: [commercial]\n");
        assertThat(filtered).contains("where:");

        applySales(filtered).statusCode(200);
        assertThat(salesVersion()).isEqualTo(version + 1);
    }

    /** #2300: a joiner whose formulas read only the other metric is not asked for its units: the re-apply passes. */
    @Test
    void aReapplyIsNotHeldByAFormulaThatReadsOnlyTheOtherMetric() throws Exception {
        formulas = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        formulas.drop();
        formulas.seed(List.of(T));
        formulas.apply(EntityFormulaFixture.commercial("  double_encaisse: { formula: \"encaisse * 2\", unit: EUR }\n"));
        int version = salesVersion();
        String kiloEuros = EntityFormulaFixture.SALES_METRIC.replace("least(montant_ht, 0)\", unit: EUR",
            "least(montant_ht, 0)\", unit: kEUR");

        applySales(kiloEuros).statusCode(200);
        assertThat(salesVersion()).isEqualTo(version + 1);
    }

    /** #2300: nor does the metric compiled again by its entity's re-apply turn invalid under a formula that reads it. */
    @Test
    void aRecompileUnderAFormulaKeepsTheMetricValid() throws Exception {
        commercialWithNet();
        int version = salesVersion();

        formulas.apply(EntityFormulaFixture.SALES_LINES);
        assertThat(Jdbc.queryOne(adminDs, "MetricJoinedByAnEntityIT.salesStatus", "SELECT status FROM "
            + "core.metric_manifest WHERE name = ?", ps -> ps.setString(1, EntityFormulaFixture.SALES),
            rs -> rs.getString(1))).contains("valid");
        assertThat(salesVersion()).as("compiled again").isEqualTo(version + 1);
    }

    /**
     * #2300's commercial over tenant {@link #T}, joining both metrics with {@code net: ca - avoirs}; dropped by
     * {@link #clean}.
     */
    private void commercialWithNet() throws Exception {
        formulas = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        formulas.drop();
        formulas.seed(List.of(T));
        formulas.apply(EntityFormulaFixture.commercial("  net: { formula: \"ca - avoirs\", unit: EUR }\n"));
    }

    /** {@code ef_ventes} through the door, as the hub's own tenant: the metric is shared. */
    private ValidatableResponse applySales(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/metrics/apply").then();
    }

    private String salesYaml() {
        return Jdbc.queryOne(adminDs, "MetricJoinedByAnEntityIT.salesYaml", "SELECT yaml_text FROM core.metric_manifest "
            + "WHERE name = ?", ps -> ps.setString(1, EntityFormulaFixture.SALES), rs -> rs.getString(1)).orElseThrow();
    }

    private int salesVersion() {
        return Jdbc.queryOne(adminDs, "MetricJoinedByAnEntityIT.salesVersion", "SELECT max(version) FROM "
            + "core.metric_definition WHERE name = ?", ps -> ps.setString(1, EntityFormulaFixture.SALES),
            rs -> rs.getInt(1)).orElseThrow();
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

    private static final String PERIODS = """
          periods:
            trimestre:
              on: echeance
              period: quarter
              compare: to_date
              measures: [echu]
              formulas:
                croissance: { formula: "round((echu_current - echu_previous) / echu_previous * 100, 1)", unit: "%" }
        """;

    private static final String LECTURE = """
        kind: Entity
        name: MjbeLecture
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_mjbe_commandes
            map: { commande: commande, client: client, montant: montant }
        joins:
          - metric: mjbe_echu
            on: { client: client }
            map: { echu: echu, trimestre_echu_current: echu_trim, trimestre_echu_previous: echu_trim_prec,
                   trimestre_croissance: croissance_trim, trimestre_current_start: debut_trim,
                   trimestre_days: jours_trim }
        """;

    private static final String WINDOW_COLUMNS = "echu::text, echu_trim::text, echu_trim_prec::text, "
        + "croissance_trim::text, debut_trim::text, jours_trim::text";

    /** A periods metric, the Entity joining its window, and a quarter to date with one client's invoices in each side. */
    private void aLecture(String coverage) {
        applyMetric(holding() + PERIODS).statusCode(200);
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(LECTURE).post("/api/entities/apply").then().statusCode(200);
        execSql(adminDs, "INSERT INTO connector.t_mjbe_factures (tenant_id, facture, client, solde, statut, echeance) VALUES "
            + "(2, 'F-1', 'C-1', 100, 'ouverte', '2026-10-05'), (2, 'F-2', 'C-1', 50, 'ouverte', '2026-08-10')");
        execSql(adminDs, "INSERT INTO connector.t_mjbe_commandes (tenant_id, commande, client) VALUES "
            + "(2, 'O-1', 'C-1'), (2, 'O-2', 'C-2')");
        if (coverage != null) attested(coverage);
    }

    /** A writer of the invoices whose run attests the source at {@code at}: the coverage of the metric. */
    private void attested(String at) {
        UUID id = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, "
            + "sync_mode, skip_policy) VALUES ('" + id + "', 2, 'mjbe_w', 'jdbc-generic', '{}'::jsonb, true, "
            + "ARRAY['credit'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (2, 'w-mjbe:" + id + "', 'connector', 't_mjbe_factures', '{}', '"
            + id + "')");
        execSql(adminDs, "INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, source_coverage_at) VALUES (2, '" + id + "', 'Completed', "
            + "'Incremental', 'test', '" + at + "', '" + at + "', '" + at + "')");
    }

    /** What {@code columns} read on the order {@code commande} of the Entity's view, as text. */
    private List<String> readLecture(String columns, String commande) {
        return Jdbc.transaction(defaultDs, "MetricJoinedByAnEntityIT.readLecture", c -> {
            TenantRlsScope.applyToOwnTransaction(c, T);
            return Jdbc.queryOne(c, "MetricJoinedByAnEntityIT.lecture", "SELECT " + columns + " FROM connector.v_mjbelecture "
                + "WHERE commande = ?", ps -> ps.setString(1, commande), rs -> {
                    List<String> row = new ArrayList<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
                    return row;
                }).orElseThrow();
        });
    }

    private String storedWindows() {
        return Jdbc.queryOne(adminDs, "MetricJoinedByAnEntityIT.windows", "SELECT windows::text FROM core.metric_generation "
            + "WHERE metric = ? AND current", ps -> ps.setString(1, METRIC), rs -> rs.getString(1)).orElseThrow();
    }

    /** #2304: a window's columns are joined: a present group reads its point, the generation's windows ride along. */
    @Test
    void aWindowIsJoined() {
        aLecture("2026-11-25T10:00:00Z");
        build();
        assertThat(readLecture(WINDOW_COLUMNS, "O-1")).containsExactly("150", "100", "50", "100.0", "2026-10-01", "55");
        assertThat(readLecture("_mjbe_echu_windows::text", "O-1")).containsExactly(storedWindows());
    }

    /**
     * #2523 review: a window's days are its length, no figure. Under a display naming hours they move neither where an
     * Entity joins them nor on a view over the metric, whose column still says them in days.
     */
    @Test
    void aWindowsDaysNeverMoveUnderADisplay() {
        aLecture("2026-11-25T10:00:00Z");
        build();
        String hours = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: hours }\n"
            + "spec: { display: { duration: h } }\n";
        units.apply(UnitsManifestParser.INSTANCE.parse(hours), hours, T, null);
        given().header("X-Tenant-Id", String.valueOf(T)).get("/api/entities/mjbelecture?commande=O-1").then()
            .statusCode(200).body("[0].jours_trim", equalTo("55")).body("[0]", not(hasKey("_display")));

        cards.save(T, "registry", new SchemaCard("credit", metricCards.resolve(T, "credit")));
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body("""
                apiVersion: apps.lumnik.io/v1
                kind: View
                metadata: { name: mjbe-days }
                spec:
                  scope: credit
                  table: %s
                  columns: [client, trimestre_days]
                """.formatted(MetricSchemaBuilder.cardTableName(METRIC)))
            .post("/api/views/render").then().log().ifValidationFails().statusCode(200)
            .body("columns.find { it.name == 'trimestre_days' }.unit", equalTo("days"))
            .body("rows.find { it.client == 'C-1' }", not(hasKey("_display")));
    }

    @Test
    void anAbsentGroupReadsZeroWithTheWindow() {
        aLecture("2026-11-25T10:00:00Z");
        build();
        assertThat(readLecture(WINDOW_COLUMNS, "O-2")).containsExactly("0", "0", "0", null, "2026-10-01", "55");
        assertThat(readLecture("_mjbe_echu_windows::text", "O-2")).containsExactly(storedWindows());
    }

    /** No complete day yet: the window's sides are unknown rather than 0 (the plain measure still reads 0), the bounds are still the window's. */
    @Test
    void anAbsentGroupReadsNothingOnTheFirstDay() {
        aLecture("2026-10-01T10:00:00Z");
        build();
        assertThat(readLecture(WINDOW_COLUMNS, "O-2")).containsExactly("0", null, null, null, "2026-10-01", "0");
    }

    @Test
    void noResultNoWindow() {
        aLecture("2026-11-25T10:00:00Z");
        assertThat(readLecture(WINDOW_COLUMNS + ", _mjbe_echu_windows::text", "O-1"))
            .containsExactly(null, null, null, null, null, null, null);
    }

    @Test
    void anAmbiguousKeyReadsNoWindow() {
        aLecture("2026-11-25T10:00:00Z");
        execSql(adminDs, "INSERT INTO connector.t_mjbe_factures (tenant_id, facture, client, solde, statut, echeance) VALUES "
            + "(2, 'F-3', '1', 10, 'ouverte', '2026-10-06'), (2, 'F-4', '1.0', 20, 'ouverte', '2026-10-07')");
        execSql(adminDs, "INSERT INTO connector.t_mjbe_commandes (tenant_id, commande, client) VALUES (2, 'O-3', '1')");
        build();
        assertThat(readLecture(WINDOW_COLUMNS + ", _mjbe_echu_windows::text", "O-3"))
            .containsExactly(null, null, null, null, null, null, null);
    }

    /** A row without a join key meets no group: no value and no window, though a result is published. */
    @Test
    void anEmptyKeyReadsNoWindow() {
        aLecture("2026-11-25T10:00:00Z");
        execSql(adminDs, "INSERT INTO connector.t_mjbe_commandes (tenant_id, commande) VALUES (2, 'O-4')");
        build();
        assertThat(readLecture(WINDOW_COLUMNS + ", _mjbe_echu_windows::text", "O-4"))
            .containsExactly(null, null, null, null, null, null, null);
    }

    @Test
    void aJoinWithoutAWindowKeepsItsColumns() {
        applyMetric(holding() + PERIODS).statusCode(200);
        build();
        assertThat(Jdbc.query(defaultDs, "MetricJoinedByAnEntityIT.columns", "SELECT column_name FROM "
            + "information_schema.columns WHERE table_schema = 'connector' AND table_name = 'v_mjbecommande' AND "
            + "column_name LIKE '\\_mjbe\\_echu\\_%'", ps -> {}, rs -> rs.getString(1)))
            .containsExactlyInAnyOrder("_mjbe_echu_generation", "_mjbe_echu_definition_version", "_mjbe_echu_as_of",
                "_mjbe_echu_computed_at");
    }

    @Test
    void aRemovedEntryIsRefusedWhileJoined() {
        aLecture(null);
        applyMetric(holding()).statusCode(409).body("error", Matchers.containsString("MjbeLecture"));
    }

    /** {@link #LECTURE} mapping only the plain measure and {@code trimestre_days}. */
    private static final String DAYS_LECTURE = LECTURE.replace("""
            map: { echu: echu, trimestre_echu_current: echu_trim, trimestre_echu_previous: echu_trim_prec,
                   trimestre_croissance: croissance_trim, trimestre_current_start: debut_trim,
                   trimestre_days: jours_trim }
        """, """
            map: { echu: echu, trimestre_days: jours_trim }
        """);

    /** {@link #holding()} with a measure that takes the name of the entry's days, and no periods. */
    private static String daysAsAMeasure() {
        return metric("credit", "true", "[client]", ECHU + "\n    trimestre_days: { avg: solde, unit: EUR }", "");
    }

    private void applyDaysLecture() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(DAYS_LECTURE).post("/api/entities/apply").then().statusCode(200);
    }

    /**
     * #2304: a mapped column's nature is what the Entity's rows read as a window, and what a row Process's roll is judged
     * by: a re-apply that turns the entry's days into a measure of the same name is refused, naming the Entity.
     */
    @Test
    void aMetricReappliedTurningAMappedWindowIntoAMeasureIsRefused() {
        applyMetric(holding() + PERIODS).statusCode(200);
        applyDaysLecture();
        applyMetric(daysAsAMeasure()).statusCode(409).body("error", Matchers.is("metric 'mjbe_echu' is joined by entity "
            + "MjbeLecture: 'trimestre_days' would change from the days of the periods entry trimestre to a measure — "
            + "change the entity's join first"));
    }

    @Test
    void aMetricReappliedTurningAMappedMeasureIntoAWindowIsRefused() {
        applyMetric(daysAsAMeasure()).statusCode(200);
        applyDaysLecture();
        applyMetric(holding() + PERIODS).statusCode(409).body("error", Matchers.is("metric 'mjbe_echu' is joined by "
            + "entity MjbeLecture: 'trimestre_days' would change from a measure to the days of the periods entry "
            + "trimestre — change the entity's join first"));
    }

    /** A re-apply that keeps the nature of every column the Entity maps — sides, a formula, a bound, the days — is applied. */
    @Test
    void aMetricReappliedKeepingEveryMappedColumnsNatureIsApplied() {
        aLecture(null);
        applyMetric(metric("credit", "true", "[client]", ECHU + "\n    solde_total: { sum: solde, unit: EUR }", "")
            + PERIODS).statusCode(200);
    }

    /** #2304: what a metric with a periods entry offers to join is its measures, then the entry's columns. */
    @Test
    void theKnownColumnsOfAPeriodsMetricAreItsMeasuresAndItsEntries() {
        applyMetric(holding() + PERIODS).statusCode(200);
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(LECTURE.replace("trimestre_echu_previous", "echoue")).post("/api/entities/apply").then().statusCode(400)
            .body("error", Matchers.startsWith("joins: metric 'mjbe_echu': 'echoue' is neither a measure of it nor a "
                + "column of its periods (known: "
                + "[echu, trimestre_coverage_as_of, trimestre_croissance, trimestre_current_end, "));
    }

    private ValidatableResponse applyLecture(String formulas) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(LECTURE + "formulas:\n" + formulas).post("/api/entities/apply").then();
    }

    /** #2304: a formula reads one window at most: a window beside a metric's plain figure is refused at the apply. */
    @Test
    void aFormulaOverAWindowAndAPlainFigureIsRefused() {
        applyMetric(holding() + PERIODS).statusCode(200);
        applyLecture("  x: { formula: \"echu_trim / echu\", unit: \"%\" }\n").statusCode(400)
            .body("error", Matchers.containsString("formulas.x.formula: it reads the window trimestre of mjbe_echu and "
                + "'echu', a figure of a metric that is no window"));
    }

    /** #2304: a formula over a window cites the window's static rule, never « (no definition) ». */
    @Test
    void aFormulaOverAWindowIsCitedByTheWindowsRule() {
        applyMetric(holding() + PERIODS).statusCode(200);
        applyLecture("  x: { formula: \"echu_trim * 2\", unit: EUR }\n").statusCode(200);
        String definition = Jdbc.transaction(adminDs, "MetricJoinedByAnEntityIT.citation", c -> {
            EntityManifest m = new EntityManifestParser().parse(LECTURE + "formulas:\n"
                + "  x: { formula: \"echu_trim * 2\", unit: EUR }\n");
            return EntityFormulaCitation.definitionWithUnit(m, "x",
                Map.of(METRIC, MetricStore.latestCitation(c, T, METRIC).orElseThrow()));
        });
        assertThat(definition).contains("echu_trim ← mjbe_echu: ").doesNotContain("(no definition)")
            .contains("over echeance, the quarter to date (");
    }

    private void build() {
        MetricBuilds.publish(adminDs, refreshes, materializer, T, METRIC);
    }
}
