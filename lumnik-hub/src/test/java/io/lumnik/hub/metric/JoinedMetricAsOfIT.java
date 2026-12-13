package io.lumnik.hub.metric;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.lumnik.hub.ask.ScopeFreshness;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricFreshness.Verdict;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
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
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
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
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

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

    // ---- #2400: the source holding the date, decided with it

    @Test
    void a_joined_result_holding_the_date_is_named_as_its_metric() {
        publishJoinedAt(RESULT_AT);

        assertThat(freshness.dated(TENANT, List.of("connector.v_jmacommande")).orElseThrow().heldBy())
            .isEqualTo(new HeldBy.Metric(metricId(JOINED)));
    }

    @Test
    void a_table_holding_the_date_is_named_as_its_writer() {
        publishJoinedAt(Instant.parse("2026-12-10T06:00:00Z"));

        HeldBy held = freshness.dated(TENANT, List.of("connector.v_jmacommande")).orElseThrow().heldBy();
        assertThat(held).isInstanceOf(HeldBy.Stream.class);
        assertThat(((HeldBy.Stream) held).connector()).isEqualTo(writer("jma-orders"));
        assertThat(((HeldBy.Stream) held).endpoint()).as("its runs carry no endpoint").isNull();
    }

    /**
     * #2400, one rule (review round 1): the Ask adds the metrics it read beside the relations it walked. Whatever order
     * it read them in, a tie between two metrics goes to the first by name — as a view over the same rows names it.
     */
    @Test
    void a_tie_between_metrics_read_goes_to_the_first_by_name() {
        publishJoinedAt(RESULT_AT);
        SortedMap<String, Dated> read = new TreeMap<>();
        read.put(JOINED, new Dated(RESULT_AT, new HeldBy.Metric(metricId(JOINED))));   // jma_echu
        read.put(OVER, new Dated(RESULT_AT, new HeldBy.Metric(metricId(OVER))));       // jma_carnet: first by name

        assertThat(freshness.shown(TENANT, List.of(), read).orElseThrow().heldBy())
            .isEqualTo(DataAsOfHeldBy.metric(OVER));
        // the view's relations and the same joined result, read again by the Ask: the relations' holder stands
        Dated joined = new Dated(RESULT_AT, new HeldBy.Metric(metricId(JOINED)));
        assertThat(freshness.shown(TENANT, List.of("connector.v_jmacommande"), new TreeMap<>(Map.of(JOINED, joined)))
            .orElseThrow().heldBy()).isEqualTo(freshness.shown(TENANT, List.of("connector.v_jmacommande"),
                new TreeMap<>()).orElseThrow().heldBy()).isEqualTo(DataAsOfHeldBy.metric(JOINED));
    }

    /**
     * #2427: the Ask and a snapshot export read a joined result on the readonly pool, as {@code lumnik_readonly}, who
     * reads the generations but never the manifests: the result still names its metric, by the id it carries.
     */
    @Test
    void a_reader_who_reads_no_manifest_names_the_joined_metric() {
        publishJoinedAt(RESULT_AT);
        UUID id = metricId(JOINED);

        Jdbc.transaction(readonlyDs, "JoinedMetricAsOfIT.readonly", c -> {
            TenantRlsScope.applyToOwnTransaction(c, TENANT);
            assertThat(MetricReader.joinedInSnapshot(c, TENANT, JOINED).heldBy()).isEqualTo(new HeldBy.Metric(id));
            assertThat(MetricReader.joinedResult(c, TENANT, JOINED).orElseThrow().metric()).isEqualTo(id);
            return null;
        });
    }

    /** A metric holds its id through a re-apply: a decision frozen before it still names it (V141). */
    @Test
    void a_metric_applied_again_keeps_the_id_its_holders_froze() {
        UUID before = metricId(JOINED);
        applyMetric(metric(JOINED, "JmaFacture", "echu: { sum: solde, unit: EUR }"));
        assertThat(metricId(JOINED)).isEqualTo(before);
    }

    /** A generation stores the source with its date, and an advance moves both in the same statement. */
    @Test
    void a_generation_stores_the_source_of_its_date_and_an_advance_moves_it() {
        publishJoinedAt(RESULT_AT);
        long over = MetricBuilds.publish(adminDs, refreshes, materializer, TENANT, OVER);
        assertThat(heldBy(over)).isEqualTo(new HeldBy.Metric(metricId(JOINED)));

        setJoinedAsOf(TENANT, Instant.parse("2026-12-10T06:00:00Z"));   // newer than the orders' file now
        assertThat(judge()).isEqualTo(Verdict.ADVANCED);

        assertThat(asOf(over)).isEqualTo(ORDERS_AT);
        assertThat(heldBy(over)).isEqualTo(new HeldBy.Stream(writer("jma-orders"), null));
    }

    // --- helpers ---

    private UUID writer(String name) {
        return Jdbc.queryOne(adminDs, "JoinedMetricAsOfIT.writer", "SELECT id FROM connector.connector WHERE name = ?",
            ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** A metric's id (V141): what a holder freezes, never its name. */
    private UUID metricId(String metric) {
        return MetricBuilds.metricId(adminDs, metric);
    }

    /** The source a generation stored with its date. */
    private HeldBy heldBy(long generation) {
        return Jdbc.queryOne(adminDs, "JoinedMetricAsOfIT.heldBy", "SELECT as_of_held_by::text FROM "
            + "core.metric_generation WHERE id = ?", ps -> ps.setLong(1, generation),
            rs -> HeldByNames.parse(rs.getString(1))).orElse(null);
    }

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
