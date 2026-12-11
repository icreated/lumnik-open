package io.lumnik.hub.testsupport;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import java.util.List;

/**
 * #2300: the commercial whose results come from two materialised metrics, and the formulas an Entity declares over
 * them — shared by the Entity's own IT and the Process door's, so neither copies the manifests nor the seeding.
 * Everything is applied as the hub's own tenant: the metrics it joins are shared, so is the Entity.
 */
public final class EntityFormulaFixture {

    public static final String SALES = "ef_ventes";
    public static final String PAYMENTS = "ef_encaisse";

    private final AgroalDataSource adminDs;
    private final EntityViewCompiler entities;
    private final EntityRegistry registry;
    private final MetricViewCompiler metrics;
    private final SchemaCardStore cards;
    private List<Long> seeded = List.of();

    public EntityFormulaFixture(AgroalDataSource adminDs, EntityViewCompiler entities, EntityRegistry registry,
        MetricViewCompiler metrics, SchemaCardStore cards) {
        this.adminDs = adminDs;
        this.entities = entities;
        this.registry = registry;
        this.metrics = metrics;
        this.cards = cards;
    }

    /** The sales lines, {@code ef_ventes}' entity: public, so a test applies it again and the metric compiles again. */
    public static final String SALES_LINES = """
        kind: Entity
        name: EfVente
        scopes: [ventes]
        match: [ligne]
        sources:
          - table: t_ef_ventes
            map: { ligne: ligne, commercial: commercial, montant_ht: montant_ht }
        """;

    private static final String PAYMENT_LINES = """
        kind: Entity
        name: EfEncaissement
        scopes: [ventes]
        match: [piece]
        sources:
          - table: t_ef_encaissements
            map: { piece: piece, commercial: commercial, montant: montant }
        """;

    /** The sales metric, {@code ca} and {@code avoirs} in EUR: public, so a test re-applies it changed. */
    public static final String SALES_METRIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: ef_ventes
        spec:
          scope: ventes
          title: Ventes
          source:
            entity: EfVente
          materialize: true
          by: [commercial]
          measures:
            ca: { sum: "greatest(montant_ht, 0)", unit: EUR }
            avoirs: { sum: "-least(montant_ht, 0)", unit: EUR }
        """;

    private static final String PAYMENTS_METRIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: ef_encaisse
        spec:
          scope: ventes
          title: Encaissé
          source:
            entity: EfEncaissement
          materialize: true
          by: [commercial]
          measures:
            encaisse: { sum: montant, unit: EUR }
            encaissements: { count: rows }
        """;

    public static final String TAUX =
        "  taux_encaisse: { formula: \"round(encaisse / (ca - avoirs) * 100, 1)\", unit: \"%\" }\n";

    /** The commercial's row, keyed by its staff number; its sales code meets both metrics. */
    public static String commercial(String formulas) {
        return """
            kind: Entity
            name: EfCommercial
            scopes: [ventes]
            match: [matricule]
            sources:
              - table: t_ef_commerciaux
                map: { matricule: matricule, commercial: commercial, plafond: plafond }
            joins:
              - metric: ef_ventes
                on: { commercial: commercial }
                map: { ca: ca, avoirs: avoirs }
              - metric: ef_encaisse
                on: { commercial: commercial }
                map: { encaisse: encaisse, encaissements: encaissements }
            formulas:
            """ + formulas;
    }

    /** The source tables, both source Entities and both metrics; the tables are registered for each of {@code tenants}. */
    public void seed(List<Long> tenants) throws Exception {
        seeded = List.copyOf(tenants);
        long first = tenants.get(0);
        EntitySourceTableFixture.create(adminDs, first, "t_ef_ventes", "v_efvente", "ligne", "commercial",
            "montant_ht numeric");
        EntitySourceTableFixture.create(adminDs, first, "t_ef_encaissements", "v_efencaissement", "piece", "commercial",
            "montant numeric");
        EntitySourceTableFixture.create(adminDs, first, "t_ef_commerciaux", "v_efcommercial", "matricule", "commercial",
            "plafond numeric");
        for (long t : tenants)
            for (String table : new String[] {"t_ef_ventes", "t_ef_encaissements", "t_ef_commerciaux"})
                RegisteredTables.register(adminDs, t, table);
        apply(SALES_LINES);
        apply(PAYMENT_LINES);
        applyMetric(SALES_METRIC);
        applyMetric(PAYMENTS_METRIC);
    }

    /** The commercial's Entity and its view, applied by the registry. */
    public void apply(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    }

    private void applyMetric(String yaml) {
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /**
     * Everything {@link #seed} and the commercial's apply made, the {@code ventes} cards included: a shared metric
     * refreshes its scope's card in the hub's tenant and in every tenant, and a card left over would point at dropped views.
     */
    public void drop() {
        cards.delete(DeploymentTenancy.HUBADMIN_TENANT, "ventes");
        for (long t : seeded) cards.delete(t, "ventes");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_efcommercial");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'efcommercial'");
        registry.remove("EfCommercial");
        MetricBuilds.drop(adminDs, SALES);
        MetricBuilds.drop(adminDs, PAYMENTS);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_efvente, connector.v_efencaissement");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name IN ('efvente', 'efencaissement')");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_ef_ventes, connector.t_ef_encaissements, "
            + "connector.t_ef_commerciaux");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_ef_ventes', 't_ef_encaissements', "
            + "'t_ef_commerciaux')");
    }
}
