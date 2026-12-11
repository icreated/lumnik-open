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
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: the coverage of an entity's sources (spec 2026-12-01 §6) — the minimum, over its transitive {@code sources},
 * their writers and each writer's endpoints, of what the last {@code Completed} run that saw its source attests; never
 * a {@code Partial} run, never a {@code joins} table. The fingerprint names the participants by their durable ids.
 * #2343: the data's date over the same streams, which a {@code Partial} run dates with its start. #2350: an endpoint
 * counts for the tables it wrote.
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
        UUID orders = endpoint(a, "orders", TABLE);
        UUID returns = endpoint(a, "returns", TABLE);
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
        UUID orders = endpoint(a, "orders", TABLE);
        endpoint(a, "returns", TABLE);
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
        UUID orders = endpoint(a, "orders", TABLE);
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
        UUID stuck = UUID.randomUUID();
        sql("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
            + stuck + "', '" + theirs + "', 2, 'stuck', '/stuck', '{}'::jsonb)");
        sql("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) VALUES (2, '"
            + stuck + "', 'connector', '" + TABLE + "')");
        assertThat(coverage(ENTITY)).as("their stuck writer").isEqualTo(before);
        assertThat(dataAsOf(TABLE)).as("their stuck writer, for the date").isEqualTo(T1);
        sql("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, "
            + "ended_at, source_coverage_at) VALUES (1, '" + theirs + "', 'Completed', 'Incremental', 'test', now(), "
            + "now(), now())");
        assertThat(coverage(ENTITY)).as("a run row of their connector under my tenant id").isEqualTo(before);
        assertThat(dataAsOf(TABLE)).as("a run row of their connector under my tenant id, for the date").isEqualTo(T1);
    }

    // ---- the data's date (#2343): what « data as of » reads, the metric's and the chat's alike

    /** The date of {@code tables} ({@code connector.<name>}), as a metric's build takes it. */
    Instant dataAsOf(String... tables) {
        List<String> read = Stream.of(tables).map(t -> "connector." + t).toList();
        return Jdbc.transaction(adminDs, "MetricCoverageIT.asOf",
            (Jdbc.TxFunction<Instant>) c -> MetricWatermark.read(c, TENANT, read, List.of()).asOf());
    }

    @Test
    void theDataIsAsRecentAsItsOldestStream() {
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders", TABLE);
        UUID returns = endpoint(a, "returns", TABLE);
        run(a, orders, "Completed", T2);
        run(a, returns, "Completed", T1);
        assertThat(dataAsOf(TABLE)).isEqualTo(T1);
    }

    @Test
    void twoTablesAreDatedByTheOlderOfTheirWriters() throws Exception {
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmetwo2248_unused", "line_no");
        UUID a = writer("c2248_a", TABLE);
        UUID b = writer("c2248_b", SECOND);
        run(a, null, "Completed", T2);
        run(b, null, "Completed", T1);
        assertThat(dataAsOf(TABLE, SECOND)).isEqualTo(T1);
    }

    /** The expected file did not come: the run completed, read nothing, and attests nothing. */
    @Test
    void aRunThatAttestsNothingMovesNoDate() {
        UUID files = writer("c2248_files", TABLE, "csv-file");
        run(files, null, "Completed", T1);
        run(files, null, "Completed", T2, null);
        assertThat(dataAsOf(TABLE)).isEqualTo(T1);
    }

    /** A queried source attests when it was asked: the run's start, never its end. */
    @Test
    void aQueriedSourceIsDatedByItsRunsStart() {
        UUID a = writer("c2248_a", TABLE);
        run(a, null, "Completed", T1);   // ended a minute later
        assertThat(dataAsOf(TABLE)).isEqualTo(T1);
    }

    /** A Partial run that attests nothing (it stopped short of its target) landed what it read, from its start. */
    @Test
    void aPartialRunDatesWithItsStart() {
        UUID a = writer("c2248_a", TABLE);
        run(a, null, "Completed", T1);
        run(a, null, "Partial", T2, null);
        assertThat(dataAsOf(TABLE)).isEqualTo(T2);
    }

    /**
     * #2351: a Partial run that read its source to the end (a guessed encoding) attests what it read, as a Completed one
     * does: the file written before the run started dates the data, not the run's start.
     */
    @Test
    void aPartialRunThatAttestsIsDatedByWhatItAttests() {
        UUID files = writer("c2248_files", TABLE, "csv-file");
        run(files, null, "Partial", T2, T1);
        assertThat(dataAsOf(TABLE)).isEqualTo(T1);
    }

    /** As a Completed stream keeps its newest file, a later Partial run that read an older one moves no date back. */
    @Test
    void aPartialRunThatReadAnOlderFileMovesNoDateBack() {
        UUID files = writer("c2248_files", TABLE, "csv-file");
        run(files, null, "Partial", T1, T1);
        run(files, null, "Partial", T2, T1.minusSeconds(86_400));   // a copy kept its old date (cp -p)
        assertThat(dataAsOf(TABLE)).isEqualTo(T1);
        run(files, null, "Completed", T2.plusSeconds(60), T1.minusSeconds(3_600));
        assertThat(dataAsOf(TABLE)).as("nor does a Completed one").isEqualTo(T1);
    }

    /** A Partial run stopped short attests nothing; it landed what it read, from its start, beside one that attests. */
    @Test
    void aPartialRunStoppedShortDatesWithItsStartBesideOneThatAttests() {
        UUID a = writer("c2248_a", TABLE);
        run(a, null, "Partial", T1, T1);
        run(a, null, "Partial", T2, null);
        assertThat(dataAsOf(TABLE)).isEqualTo(T2);
    }

    @Test
    void aFailedRunDatesNothing() {
        UUID a = writer("c2248_a", TABLE);
        run(a, null, "Completed", T1);
        run(a, null, "Failed", T2);
        assertThat(dataAsOf(TABLE)).isEqualTo(T1);
    }

    @Test
    void aStreamThatAttestsNothingLeavesNoDate() {
        assertThat(dataAsOf(TABLE)).as("no writer at all").isNull();
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders", TABLE);
        endpoint(a, "returns", TABLE);
        run(a, orders, "Completed", T2);
        assertThat(dataAsOf(TABLE)).as("one endpoint never attested").isNull();
    }

    /**
     * A table no live connector writes has no stream, so nothing attests it: beside a dated one, it leaves no date, as
     * it leaves no coverage. Its writer deleted, the same.
     */
    @Test
    void aTableNobodyWritesLeavesNoDate() throws Exception {
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmetwo2248_unused", "line_no");
        UUID a = writer("c2248_a", TABLE);
        run(a, null, "Completed", T1);
        assertThat(dataAsOf(TABLE, SECOND)).as("a table no connector registered").isNull();

        UUID b = writer("c2248_b", SECOND);
        run(b, null, "Completed", T2);
        assertThat(dataAsOf(TABLE, SECOND)).as("both written").isEqualTo(T1);
        sql("UPDATE connector.connector SET deleted_at = now() WHERE id = '" + b + "'");
        assertThat(dataAsOf(TABLE, SECOND)).as("its writer deleted").isNull();
    }

    // ---- #2350: a table counts the endpoints that wrote it (connector.endpoint_table), never every endpoint of its
    // writer; one whose tables are not known (from before V138) counts for every table of its writer, as before

    /** The date and the coverage of the entity over {@link #TABLE}: both read the same streams. */
    void datedAndCovered(Instant at) {
        assertThat(dataAsOf(TABLE)).as("data as of").isEqualTo(at);
        assertThat(coverage(ENTITY).asOf()).as("coverage").isEqualTo(at);
    }

    @Test
    void aStuckEndpointOfAnotherTableHoldsNeither() {
        UUID a = writer("c2248_a", TABLE);
        registers(a, SECOND);
        UUID orders = endpoint(a, "orders", TABLE);
        UUID returns = endpoint(a, "returns", SECOND);
        run(a, orders, "Completed", T2);
        run(a, returns, "Completed", T1);

        datedAndCovered(T2);
        assertThat(dataAsOf(SECOND)).as("its own table keeps its date").isEqualTo(T1);
    }

    @Test
    void anEndpointThatWroteNothingYetHoldsNoTable() {
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders", TABLE);
        endpoint(a, "just-added");
        run(a, orders, "Completed", T2);

        datedAndCovered(T2);
    }

    @Test
    void anEndpointFromBeforeCountsForEveryTableOfItsWriter() {
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders", TABLE);
        UUID before = endpointFromBefore(a, "returns");
        run(a, orders, "Completed", T2);
        run(a, before, "Completed", T1);

        datedAndCovered(T1);
    }

    @Test
    void aDisabledEndpointDatesTheTableItWroteWithWhatItLastAttested() {
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders", TABLE);
        UUID returns = endpoint(a, "returns", TABLE);
        run(a, orders, "Completed", T2);
        run(a, returns, "Completed", T1);
        sql("UPDATE connector.connector_endpoint SET enabled = false WHERE id = '" + returns + "'");

        datedAndCovered(T1);
    }

    @Test
    void aDisabledEndpointFromBeforeCountsForNoTable() {
        UUID a = writer("c2248_a", TABLE);
        UUID orders = endpoint(a, "orders", TABLE);
        UUID before = endpointFromBefore(a, "returns");
        sql("UPDATE connector.connector_endpoint SET enabled = false WHERE id = '" + before + "'");
        run(a, orders, "Completed", T2);

        datedAndCovered(T2);
    }

    /** Its rows came from an endpoint since deleted: nothing attests them any more, as for a deleted writer. */
    @Test
    void aTableOnlyADeletedEndpointWroteHasNoDate() {
        UUID a = writer("c2248_a", TABLE);
        registers(a, SECOND);
        UUID orders = endpoint(a, "orders", TABLE);
        UUID returns = endpoint(a, "returns", SECOND);
        run(a, orders, "Completed", T1);
        run(a, returns, "Completed", T2);
        sql("UPDATE connector.connector_endpoint SET deleted_at = now() WHERE id = '" + orders + "'");

        datedAndCovered(null);
    }
}
