package io.lumnik.hub.metric;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.ask.ScopeFreshness;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricFreshness.Verdict;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2349: an Entity joining a metric (#2288) reads the tenant's result of it. What reads that Entity is as old as the
 * oldest of its tables and that result: a view, an Entity over its view, a metric computed over it. A joined metric
 * with no result leaves no date. A metric computed over it owes a build when the joined metric publishes a new result,
 * and only advances its date when that result's date moves alone.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class JoinedMetricAsOfIT {

    private static final long TENANT = 1L;
    private static final String JOINED = "jma_echu";
    private static final String OVER = "jma_carnet";
    /** The orders' file: the newest source of the orders' Entity. */
    private static final Instant ORDERS_AT = Instant.parse("2026-12-09T06:00:00Z");
    private static final Instant INVOICES_AT = Instant.parse("2026-12-08T06:00:00Z");
    /** The joined result's own date, older than every table the orders' Entity reads. */
    private static final Instant RESULT_AT = Instant.parse("2026-12-07T06:00:00Z");

    @Inject ScopeFreshness freshness;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private static final String INVOICES = """
        kind: Entity
        name: JmaFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_jma_factures
            map: { facture: facture, client: client, solde: solde }
        """;

    private static final String ORDERS = """
        kind: Entity
        name: JmaCommande
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_jma_commandes
            map: { commande: commande, client: client }
        joins:
          - metric: jma_echu
            on: { client: client }
            map: { echu: echu }
        """;

    /** An Entity over the orders' view: it reads their joined result too. */
    private static final String DESK = """
        kind: Entity
        name: JmaBureau
        scopes: [credit]
        match: [commande]
        sources:
          - table: v_jmacommande
            map: { commande: commande, client: client }
        """;

    private static String metric(String name, String entity, String measures) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: credit
              title: %s
              source:
                entity: %s
              materialize: true
              by: [client]
              measures:
                %s
            """.formatted(name, name, entity, measures);
    }

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, "t_jma_factures", "v_jmafacture", "facture", "client", "solde numeric");
        EntitySourceTableFixture.create(adminDs, "t_jma_commandes", "v_jmacommande", "commande", "client");
        UUID invoices = MetricOverTimeITSupport.writer(adminDs, "jma-invoices", "t_jma_factures", "csv-file");
        UUID orders = MetricOverTimeITSupport.writer(adminDs, "jma-orders", "t_jma_commandes", "csv-file");
        MetricOverTimeITSupport.run(adminDs, invoices, null, "Completed", INVOICES_AT, INVOICES_AT);
        MetricOverTimeITSupport.run(adminDs, orders, null, "Completed", ORDERS_AT, ORDERS_AT);
        execSql(adminDs, "INSERT INTO connector.t_jma_factures (tenant_id, facture, client, solde) VALUES (1, 'F-1', "
            + "'C-1', 100)");
        execSql(adminDs, "INSERT INTO connector.t_jma_commandes (tenant_id, commande, client) VALUES (1, 'O-1', 'C-1')");
        entity(INVOICES);
        applyMetric(metric(JOINED, "JmaFacture", "echu: { sum: solde, unit: EUR }"));
        entity(ORDERS);
        applyMetric(metric(OVER, "JmaCommande", "commandes: { count: rows }"));
    }

    @AfterEach
    void clean() {
        MetricBuilds.drop(adminDs, OVER);
        for (String e : new String[] {"jmabureau", "jmacommande"}) {
            execSql(adminDs, "DROP VIEW IF EXISTS connector.v_" + e);
            execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        MetricBuilds.drop(adminDs, JOINED);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_jmafacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'jmafacture'");
        execSql(adminDs, "DELETE FROM core.metric_refresh WHERE metric IN ('" + JOINED + "', '" + OVER + "')");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_jma_factures, connector.t_jma_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_jma_factures', 't_jma_commandes')");
        execSql(adminDs, "DELETE FROM connector.connector_run WHERE connector_id IN (SELECT id FROM connector.connector "
            + "WHERE name LIKE 'jma-%')");
        execSql(adminDs, "DELETE FROM connector.connector WHERE name LIKE 'jma-%'");
    }

    // ---- what reads the Entity: a view, an Entity over its view (ScopeFreshness: a view render, a live metric, the chat)

    @Test
    void a_view_of_the_entity_is_as_old_as_the_joined_result() {
        publishJoinedAt(RESULT_AT);

        assertThat(freshness.asOf(TENANT, List.of("connector.v_jmacommande"))).contains(RESULT_AT);
    }

    @Test
    void the_tables_date_holds_when_the_joined_result_is_newer() {
        publishJoinedAt(Instant.parse("2026-12-10T06:00:00Z"));

        assertThat(freshness.asOf(TENANT, List.of("connector.v_jmacommande"))).contains(ORDERS_AT);
    }

    @Test
    void a_joined_metric_without_a_result_leaves_no_date() {
        assertThat(freshness.asOf(TENANT, List.of("connector.v_jmacommande"))).isEmpty();
    }

    @Test
    void an_entity_over_the_joining_entitys_view_reads_the_joined_result_too() {
        entity(DESK);
        publishJoinedAt(RESULT_AT);

        assertThat(freshness.asOf(TENANT, List.of("connector.v_jmabureau"))).contains(RESULT_AT);
    }

    @Test
    void another_tenants_result_dates_nothing() {
        MetricBuilds.publish(adminDs, refreshes, materializer, 2L, JOINED);
        setJoinedAsOf(2L, RESULT_AT);

        assertThat(freshness.asOf(TENANT, List.of("connector.v_jmacommande"))).isEmpty();
    }

    // ---- a metric computed over the Entity: its generation's date, and when it is owed a build

    @Test
    void a_metric_over_the_entity_is_as_old_as_the_joined_result_its_build_read() {
        publishJoinedAt(RESULT_AT);

        long over = MetricBuilds.publish(adminDs, refreshes, materializer, TENANT, OVER);

        assertThat(asOf(over)).isEqualTo(RESULT_AT);
    }

    @Test
    void a_metric_over_the_entity_built_without_a_joined_result_has_no_date() {
        long over = MetricBuilds.publish(adminDs, refreshes, materializer, TENANT, OVER);

        assertThat(asOf(over)).isNull();
    }

    @Test
    void a_new_joined_result_owes_the_metric_over_the_entity_a_build() {
        publishJoinedAt(RESULT_AT);
        MetricBuilds.publish(adminDs, refreshes, materializer, TENANT, OVER);
        assertThat(judge()).isEqualTo(Verdict.NOTHING);

        MetricBuilds.publish(adminDs, refreshes, materializer, TENANT, JOINED);

        assertThat(judge()).isEqualTo(Verdict.OWED);
    }

    @Test
    void the_joined_results_date_moving_alone_advances_the_metric_over_the_entity() {
        publishJoinedAt(RESULT_AT);
        long over = MetricBuilds.publish(adminDs, refreshes, materializer, TENANT, OVER);
        Instant later = Instant.parse("2026-12-08T18:00:00Z");   // still older than the orders' file
        setJoinedAsOf(TENANT, later);

        assertThat(judge()).isEqualTo(Verdict.ADVANCED);

        assertThat(asOf(over)).isEqualTo(later);
        assertThat(judge()).isEqualTo(Verdict.NOTHING);
    }

    // --- helpers ---

    private void entity(String yaml) {
        MetricOverTimeITSupport.entity(entities, yaml);
    }

    private void applyMetric(String yaml) {
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** The joined metric's result for the tenant, dated {@code at}. */
    private void publishJoinedAt(Instant at) {
        MetricBuilds.publish(adminDs, refreshes, materializer, TENANT, JOINED);
        setJoinedAsOf(TENANT, at);
    }

    /** {@code tenant}'s current result of the joined metric, dated {@code at}: its generation unchanged. */
    private void setJoinedAsOf(long tenant, Instant at) {
        Jdbc.update(adminDs, "JoinedMetricAsOfIT.asOf", "UPDATE core.metric_generation SET as_of = ? WHERE tenant_id = ? "
            + "AND metric = ? AND current", ps -> {
                ps.setTimestamp(1, Timestamp.from(at));
                ps.setLong(2, tenant);
                ps.setString(3, JOINED);
            });
    }

    /** The generation's {@code as_of}; null when it has none. */
    private Instant asOf(long generation) {
        return Jdbc.queryOne(adminDs, "JoinedMetricAsOfIT.read", "SELECT as_of FROM core.metric_generation WHERE id = ?",
            ps -> ps.setLong(1, generation), rs -> Jdbc.instant(rs, 1)).orElse(null);
    }

    /** The sweep's decision on the metric over the Entity, on the admin pool. */
    private Verdict judge() {
        int version = MetricOverTimeITSupport.version(adminDs, OVER);
        return Jdbc.transaction(adminDs, "JoinedMetricAsOfIT.judge", (Jdbc.TxFunction<Verdict>) c ->
            MetricFreshness.live(c, TENANT, "JmaCommande").map(live -> MetricFreshness.judge(c, TENANT, OVER, version,
                live)).orElseThrow());
    }
}
