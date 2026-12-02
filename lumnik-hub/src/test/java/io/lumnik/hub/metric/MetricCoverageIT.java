package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricCoverage.Coverage;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: the coverage of an entity's sources (spec 2026-12-01 §6) — the minimum, over its transitive {@code sources},
 * their writers and each writer's endpoints, of what the last {@code Completed} run that saw its source attests; never
 * a {@code Partial} run, never a {@code joins} table. The fingerprint names the participants by their durable ids.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricCoverageIT extends MetricOverTimeITSupport {

    static final String SECOND = "t_metric2248_b";
    static final String LOOKUP = "t_metric2248_l";
    static final Instant T1 = Instant.parse("2026-11-20T10:00:00Z");
    static final Instant T2 = Instant.parse("2026-11-25T10:00:00Z");

    @AfterEach
    void cleanMore() {
        for (String e : new String[] {"acmetwo2248", "acmejoin2248", "acmeview2248"}) {
            sql("DROP VIEW IF EXISTS connector.v_" + e);
            sql("DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        for (String t : new String[] {SECOND, LOOKUP}) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
        }
    }

    Coverage coverage(String entity) {
        return Jdbc.transaction(adminDs, "MetricCoverageIT.walk",
            (Jdbc.TxFunction<Coverage>) c -> MetricCoverage.walk(c, TENANT, entity));
    }

    @Test
    void theMinimumOverSourcesIsTheCoverage() throws Exception {
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmetwo2248_unused", "line_no", "article",
            "ordered_on date", "quantite numeric");
        entity("""
            kind: Entity
            name: AcmeTwo2248
            scopes: [desk]
            match: [line_no]
            sources:
              - table: t_metric2248
                map: { line_no: line_no, article: article, ordered_on: ordered_on, quantite: quantite }
              - table: t_metric2248_b
                map: { line_no: line_no, article: article, ordered_on: ordered_on, quantite: quantite }
            """);
        UUID a = writer("c2248_a", TABLE);
        UUID b = writer("c2248_b", SECOND);
        run(a, null, "Completed", T2);
        run(b, null, "Completed", T1);
        assertThat(coverage("AcmeTwo2248").asOf()).isEqualTo(T1);
    }

    @Test
    void aPartialRunNeverAttests() {
        UUID a = writer("c2248_a", TABLE);
        run(a, null, "Partial", T2);
        assertThat(coverage(ENTITY).asOf()).isNull();
        run(a, null, "Completed", T1);
        assertThat(coverage(ENTITY).asOf()).isEqualTo(T1);
    }

    @Test
    void aStuckEndpointOfTheWriterHoldsTheCoverage() {
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders");
        UUID returns = endpoint(a, "returns");
        run(a, orders, "Completed", T2);
        run(a, returns, "Completed", T1);
        assertThat(coverage(ENTITY).asOf()).isEqualTo(T1);
    }

    @Test
    void aSecondWriterStuckHoldsTheCoverage() {
        UUID a = writer("c2248_a", TABLE);
        UUID b = writer("c2248_b", TABLE);
        run(a, null, "Completed", T2);
        run(b, null, "Completed", T1);
        assertThat(coverage(ENTITY).asOf()).isEqualTo(T1);
    }

    @Test
    void aJoinsTableMovesNothing() throws Exception {
        EntitySourceTableFixture.create(adminDs, LOOKUP, "v_acmejoin2248_unused", "article", "libelle");
        entity("""
            kind: Entity
            name: AcmeJoin2248
            scopes: [desk]
            match: [line_no]
            sources:
              - table: t_metric2248
                map: { line_no: line_no, article: article, ordered_on: ordered_on, quantite: quantite }
            joins:
              - table: t_metric2248_l
                from: article
                to: article
                map: { libelle: libelle }
            """);
        UUID a = writer("c2248_a", TABLE);
        writer("c2248_lookup", LOOKUP);   // never ran: a source would mean no coverage, a lookup means nothing
        run(a, null, "Completed", T2);
        assertThat(coverage("AcmeJoin2248").asOf()).isEqualTo(T2);
    }

    @Test
    void aSourceThatIsAnotherEntitysViewIsFollowed() {
        entity("""
            kind: Entity
            name: AcmeView2248
            scopes: [desk]
            match: [line_no]
            sources:
              - table: v_acmesales2248
                map: { line_no: line_no, article: article, ordered_on: ordered_on, quantite: quantite }
            """);
        UUID a = writer("c2248_a", TABLE);
        run(a, null, "Completed", T1);
        assertThat(coverage("AcmeView2248").asOf()).isEqualTo(T1);
    }

    @Test
    void aStreamWithNoCompletedRunMeansNoCoverage() {
        assertThat(coverage(ENTITY).asOf()).as("no writer at all").isNull();
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders");
        endpoint(a, "returns");
        run(a, orders, "Completed", T2);
        assertThat(coverage(ENTITY).asOf()).as("one endpoint never completed").isNull();
    }

    /**
     * A completed run that saw nothing new of its source (a file found as last read, no file at all) attests nothing:
     * the coverage holds where the last run that saw something left it — never zeros for a period nobody observed.
     */
    @Test
    void aCompletedRunThatAttestsNothingHoldsTheCoverage() {
        UUID files = writer("c2248_files", TABLE, "csv-file");
        run(files, null, "Completed", T1);
        run(files, null, "Completed", T2, null);
        assertThat(coverage(ENTITY).asOf()).isEqualTo(T1);
    }

    /**
     * The coverage is what a run attests, never when it ended: a run started on Sunday at 23:59 and ended on Monday
     * has not observed Monday.
     */
    @Test
    void theCoverageIsWhatARunAttestsNotWhenItEnded() {
        UUID a = writer("c2248_a", TABLE);
        Instant sunday = Instant.parse("2026-11-29T23:59:00Z");
        run(a, null, "Completed", sunday);
        assertThat(coverage(ENTITY).asOf()).as("ended on Monday at 00:00").isEqualTo(sunday);
    }

    @Test
    void theFingerprintChangesWithAWriterOrAnEndpoint() {
        UUID a = writer("c2248_a", TABLE);
        String one = coverage(ENTITY).fingerprint();
        UUID orders = endpoint(a, "orders");
        String two = coverage(ENTITY).fingerprint();
        writer("c2248_b", TABLE);
        String three = coverage(ENTITY).fingerprint();
        assertThat(one).isNotEqualTo(two).isNotEqualTo(three);
        assertThat(two).isNotEqualTo(three);
        run(a, orders, "Completed", T1);
        assertThat(coverage(ENTITY).fingerprint()).as("a run changes no participant").isEqualTo(three);
    }

    @Test
    void aWriterRecreatedUnderTheSameNameIsANewFingerprint() {
        writer("c2248_a", TABLE);
        String before = coverage(ENTITY).fingerprint();
        sql("DELETE FROM connector.dynamic_table WHERE table_name = '" + TABLE + "'");
        sql("DELETE FROM connector.connector WHERE name = 'c2248_a'");
        writer("c2248_a", TABLE);
        assertThat(coverage(ENTITY).fingerprint()).isNotEqualTo(before);
    }

    /**
     * A t_* table is shared by every tenant that ingests under its name: another tenant's writer, stuck or newer,
     * never moves this tenant's coverage, nor its participants.
     */
    @Test
    void anotherTenantsWriterNeverMovesTheCoverage() {
        UUID mine = writer("c2248_mine", TABLE);
        run(mine, null, "Completed", T1);
        Coverage before = coverage(ENTITY);
        UUID theirs = UUID.randomUUID();
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + theirs + "', 2, 'c2248_theirs', 'jdbc-generic', '{}'::jsonb, true, "
            + "ARRAY['desk'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (2, 'w2248:" + theirs + "', 'connector', '" + TABLE + "', '{}', '" + theirs + "')");
        sql("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
            + UUID.randomUUID() + "', '" + theirs + "', 2, 'stuck', '/stuck', '{}'::jsonb)");
        assertThat(coverage(ENTITY)).as("their stuck writer").isEqualTo(before);
        sql("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, "
            + "ended_at, source_coverage_at) VALUES (1, '" + theirs + "', 'Completed', 'Incremental', 'test', now(), "
            + "now(), now())");
        assertThat(coverage(ENTITY)).as("a run row of their connector under my tenant id").isEqualTo(before);
    }
}
