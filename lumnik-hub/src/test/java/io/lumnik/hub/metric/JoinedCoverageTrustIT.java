package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.lux.LuxTrustReader;
import io.lumnik.hub.lux.LuxTrustReader.MetricTarget;
import io.lumnik.hub.lux.TrustReason;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2643: Lux proved a result by its content only, and a result cut at a coverage moves when that coverage does, its
 * content unchanged. Metric A reads an Entity that joins metric B (A's digest names B's result), whose {@code periods}
 * entry cuts it at its sources' coverage. Once that coverage owes B a build — the build's own rule,
 * {@link MetricFreshness#judge} — Lux says {@code result.behind} on B's path, read through A or alone, until a
 * generation of B at the new coverage is published.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class JoinedCoverageTrustIT extends MetricOverTimeITSupport {

    static final Instant WEDNESDAY = Instant.parse("2026-11-25T10:00:00Z");
    static final Instant WEDNESDAY_LATER = Instant.parse("2026-11-25T15:00:00Z");
    static final Instant THURSDAY = Instant.parse("2026-11-26T10:00:00Z");

    static final String ORDERS_TABLE = "t_metric2643_a";
    static final String ORDERS = "AcmeOrders2643";
    static final String TOTAL = "metric2643_total";

    /** B: the quarter to date per article, cut at the coverage, which owes it a build each day it crosses. */
    static final String TO_DATE = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        periods:
          trimestre: { on: ordered_on, period: quarter, compare: to_date, measures: [quantite] }""";

    @Inject LuxTrustReader trust;
    @Inject MetricReader reader;

    UUID writer;

    @BeforeEach
    void ordersJoiningTheSales() throws Exception {
        dropOrders();
        rows("'C1', 'STEADY', '2026-11-24', 5");
        writer = writer("c2248_j", TABLE);
        run(writer, null, "Completed", WEDNESDAY);
        applied(metric(TO_DATE));
        build();

        EntitySourceTableFixture.create(adminDs, TENANT, ORDERS_TABLE, "v_" + ORDERS.toLowerCase(), "line_no",
            "article");
        sql("INSERT INTO connector." + ORDERS_TABLE + " (tenant_id, line_no, article) VALUES (1, 'O1', 'STEADY')");
        String orders = """
            kind: Entity
            name: %s
            scopes: [desk]
            match: [line_no]
            zone: Europe/Paris
            sources:
              - table: %s
                map: { line_no: line_no, article: article }
            joins:
              - metric: %s
                on: { article: article }
                map: { quantite: sales_quantite }
            """.formatted(ORDERS, ORDERS_TABLE, METRIC);
        assertThat(entities.apply(new EntityManifestParser().parse(orders), orders, null, TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
        applied("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Total
              source:
                entity: %s
              materialize: true
              measures:
                orders: { count: rows }
            """.formatted(TOTAL, ORDERS));
        build(adminDs, refreshes, materializer, TOTAL);
    }

    @AfterEach
    void dropOrders() {
        sql("DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:" + TOTAL + "'");
        MetricBuilds.drop(adminDs, TOTAL);
        sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + ORDERS.toLowerCase()));
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ORDERS.toLowerCase() + "'");
        sql("DROP TABLE IF EXISTS connector." + ORDERS_TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + ORDERS_TABLE
            + "'");
    }

    @Test
    void aJoinedResultIsBehindOnceItsCoverageOwesItABuild() {
        assertThat(behind(TOTAL, ORDERS)).as("built at the coverage its sources attest").isEmpty();

        run(writer, null, "Completed", WEDNESDAY_LATER);   // the same day, no row changed: nothing owed
        assertThat(behind(TOTAL, ORDERS)).isEmpty();

        run(writer, null, "Completed", THURSDAY);          // the next day, no row changed: B owes a build
        assertThat(behind(TOTAL, ORDERS)).singleElement().satisfies(r -> {
            assertThat(r.path()).containsSubsequence("metric:" + TOTAL, "metric:" + METRIC);
            assertThat(r.component()).as("its entity, whose coverage moved").startsWith("entity:");
        });
        assertThat(behind(METRIC, ENTITY)).as("B read alone").singleElement()
            .satisfies(r -> assertThat(r.path()).containsExactly("metric:" + METRIC, "entity:" + ENTITY));

        build();                                             // B at the new coverage
        build(adminDs, refreshes, materializer, TOTAL);      // and A, which joins it
        assertThat(behind(TOTAL, ORDERS)).isEmpty();
        assertThat(behind(METRIC, ENTITY)).isEmpty();
    }

    /**
     * The other way a coverage owes a build: other participants. An endpoint of the writer now writes the sales, so
     * the fingerprint the build and Lux each compute — with endpoint streams — changes, and agrees again once B is
     * rebuilt.
     */
    @Test
    void aJoinedResultIsBehindOnceTheStreamsBeneathItsSourcesChange() {
        UUID north = endpoint(writer, "north", TABLE);
        run(writer, north, "Completed", WEDNESDAY_LATER);   // no row changed, the same day: only the participants

        assertThat(behind(TOTAL, ORDERS)).singleElement()
            .satisfies(r -> assertThat(r.path()).containsSubsequence("metric:" + TOTAL, "metric:" + METRIC));

        build();
        build(adminDs, refreshes, materializer, TOTAL);
        assertThat(behind(TOTAL, ORDERS)).isEmpty();
        assertThat(behind(METRIC, ENTITY)).isEmpty();
    }

    /** The {@code result.behind} reasons of {@code metric}'s result as {@link MetricReader} serves it, read by Lux. */
    private List<TrustReason> behind(String metric, String entity) {
        MetricTarget target = MetricTarget.of(metric, entity,
            reader.read(TENANT, metric, 2, Optional.empty()).materialized().orElseThrow());
        return Jdbc.transaction(adminDs, "JoinedCoverageTrustIT.read", (Jdbc.TxFunction<List<TrustReason>>) c -> {
            Jdbc.repeatableRead(c);
            return trust.read(c, TENANT, target).reasons().stream().filter(r -> r.code().equals("result.behind"))
                .toList();
        });
    }
}
