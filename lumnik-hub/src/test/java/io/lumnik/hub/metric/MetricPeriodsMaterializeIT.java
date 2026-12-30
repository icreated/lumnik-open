package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricFreshness.Verdict;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2304: a metric with {@code periods} built with its sources' coverage, and owed a build when the coverage crosses a
 * complete day ({@code to_date}) or completes a period ({@code complete}). One writer of the sales table, its
 * {@code Completed} runs driving the coverage. Built on Wednesday 2026-11-25 (Paris): the quarter to date holds the 55
 * days from 10-01 to 11-24, the last complete quarter is Q3.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricPeriodsMaterializeIT extends MetricOverTimeITSupport {

    static final Instant WEDNESDAY = Instant.parse("2026-11-25T10:00:00Z");
    static final Instant WEDNESDAY_LATER = Instant.parse("2026-11-25T15:00:00Z");
    static final Instant THURSDAY = Instant.parse("2026-11-26T10:00:00Z");
    static final String COLUMNS = "trimestre_days::text, trimestre_current_start::text, trimestre_current_end::text, "
        + "trimestre_previous_start::text, trimestre_previous_end::text, trimestre_quantite_current::text, "
        + "trimestre_quantite_previous::text";


    UUID writer;

    static String spec(String compare) {
        return """
            materialize: true
            by: [article]
            measures:
              quantite: { sum: quantite, unit: u }
            periods:
              trimestre: { on: ordered_on, period: quarter, compare: %s, measures: [quantite] }""".formatted(compare);
    }

    @BeforeEach
    void steadySalesAndAWriter() {
        rows("'P1', 'STEADY', '2026-08-15', 7", "'C1', 'STEADY', '2026-10-05', 10", "'C2', 'STEADY', '2026-11-24', 5",
            "'C3', 'STEADY', '2026-11-25', 100");
        writer = writer("c2248_p", TABLE);
        run(writer, null, "Completed", WEDNESDAY);
    }

    @Test
    void aToDateMetricRebuildsWhenTheCoverageCrossesADay() {
        built(spec("to_date"));
        String before = generation();
        assertThat(published()).containsExactly("55", "2026-10-01", "2026-11-25", "2026-07-01", "2026-08-25", "15", "7");
        run(writer, null, "Completed", THURSDAY);   // no row changed
        assertThat(judge()).isEqualTo(Verdict.OWED);
        build();
        assertThat(published()).containsExactly("56", "2026-10-01", "2026-11-26", "2026-07-01", "2026-08-26", "115", "7");
        assertThat(generation()).as("a new generation").isNotEqualTo(before);
    }

    /**
     * #2840: an export of 6 October put back over the one of 25 November. The window stops at the 6th, as the file does:
     * its later days were counted 0, and the quarter read as a collapse. The export of 25 November again, and the figure
     * is back.
     */
    @Test
    void anOlderExportPutBackStopsTheWindowAtItsDate() {
        sql("DELETE FROM connector.connector_run WHERE connector_id = '" + writer + "'");
        sql("UPDATE connector.connector SET type_id = 'csv-file', config = '{\"transport\": {\"kind\": \"local\", "
            + "\"path\": \"invoices.csv\"}}' WHERE id = '" + writer + "'");
        UUID file = endpoint(writer, "default", TABLE);
        rows("'P2', 'STEADY', '2026-07-03', 4");
        Instant sixth = Instant.parse("2026-10-06T10:00:00Z");
        run(writer, file, "Completed", WEDNESDAY, WEDNESDAY);
        built(spec("to_date"));
        assertThat(published()).containsExactly("55", "2026-10-01", "2026-11-25", "2026-07-01", "2026-08-25", "15", "11");

        sql("DELETE FROM connector." + TABLE + " WHERE ordered_on::date > '2026-10-06'");
        run(writer, file, "Completed", WEDNESDAY_LATER, sixth);
        assertThat(judge()).isEqualTo(Verdict.OWED);
        build();
        assertThat(published()).containsExactly("5", "2026-10-01", "2026-10-06", "2026-07-01", "2026-07-06", "10", "4");
        assertThat(coverageUsed()).isEqualTo(sixth.toString());

        rows("'C2', 'STEADY', '2026-11-24', 5", "'C3', 'STEADY', '2026-11-25', 100");
        run(writer, file, "Completed", THURSDAY, WEDNESDAY);
        assertThat(judge()).isEqualTo(Verdict.OWED);
        build();
        assertThat(published()).containsExactly("55", "2026-10-01", "2026-11-25", "2026-07-01", "2026-08-25", "15", "11");
    }

    /**
     * #2840: the older export put back by a run that ends {@code Partial}, as a file read under a guessed encoding does: its
     * rows are the table's, so the window stops at its date too. A run that attests no coverage says nothing of it, and one
     * that ends {@code Partial} over a newer export moves nothing forward: it left rows out.
     */
    @Test
    void anOlderExportPutBackByAPartialRunStopsTheWindowToo() {
        sql("DELETE FROM connector.connector_run WHERE connector_id = '" + writer + "'");
        sql("UPDATE connector.connector SET type_id = 'csv-file', config = '{\"transport\": {\"kind\": \"local\", "
            + "\"path\": \"invoices.csv\"}}' WHERE id = '" + writer + "'");
        UUID file = endpoint(writer, "default", TABLE);
        rows("'P2', 'STEADY', '2026-07-03', 4");
        Instant sixth = Instant.parse("2026-10-06T10:00:00Z");
        run(writer, file, "Completed", WEDNESDAY, WEDNESDAY);
        built(spec("to_date"));
        assertThat(published()).containsExactly("55", "2026-10-01", "2026-11-25", "2026-07-01", "2026-08-25", "15", "11");
        run(writer, file, "Partial", WEDNESDAY.plusSeconds(60), null);
        assertThat(judge()).as("a run that attests nothing").isNotEqualTo(Verdict.OWED);

        sql("DELETE FROM connector." + TABLE + " WHERE ordered_on::date > '2026-10-06'");
        run(writer, file, "Partial", WEDNESDAY_LATER, sixth);
        assertThat(judge()).isEqualTo(Verdict.OWED);
        build();
        assertThat(published()).containsExactly("5", "2026-10-01", "2026-10-06", "2026-07-01", "2026-07-06", "10", "4");
        assertThat(coverageUsed()).isEqualTo(sixth.toString());

        rows("'C2', 'STEADY', '2026-11-24', 5", "'C3', 'STEADY', '2026-11-25', 100");
        run(writer, file, "Partial", THURSDAY, THURSDAY);
        assertThat(judge()).as("the newer export is back").isEqualTo(Verdict.OWED);
        build();
        assertThat(published()).containsExactly("55", "2026-10-01", "2026-11-25", "2026-07-01", "2026-08-25", "15", "11");
        assertThat(coverageUsed()).as("no further than a Completed run attested").isEqualTo(WEDNESDAY.toString());
    }

    @Test
    void aToDateMetricDoesNotRebuildInsideTheSameDay() {
        built(spec("to_date"));
        run(writer, null, "Completed", WEDNESDAY_LATER);
        assertThat(judge()).isEqualTo(Verdict.ADVANCED);
    }

    @Test
    void aCompleteMetricRebuildsOnlyWhenThePeriodCompletes() {
        built(spec("complete"));
        // Q3 (07-01 to 10-01) against Q2: the quarter holding the coverage is not read
        assertThat(published()).containsExactly("92", "2026-07-01", "2026-10-01", "2026-04-01", "2026-07-01", "7", "0");
        run(writer, null, "Completed", THURSDAY);
        assertThat(judge()).as("a new day, the same quarter").isEqualTo(Verdict.ADVANCED);
        run(writer, null, "Completed", Instant.parse("2026-12-31T10:00:00Z"));
        assertThat(judge()).as("the last day of Q4").isEqualTo(Verdict.ADVANCED);
        run(writer, null, "Completed", Instant.parse("2027-01-01T10:00:00Z"));
        assertThat(judge()).as("Q4 complete").isEqualTo(Verdict.OWED);
        build();
        assertThat(published()).containsExactly("92", "2026-10-01", "2027-01-01", "2026-07-01", "2026-10-01", "115", "7");
    }

    @Test
    void aLateCorrectionRepublishesWithTheSameBounds() {
        built(spec("to_date"));
        String before = generation();
        rows("'C4', 'STEADY', '2026-10-20', 1000");
        build();
        assertThat(published()).containsExactly("55", "2026-10-01", "2026-11-25", "2026-07-01", "2026-08-25", "1015", "7");
        assertThat(generation()).as("a new generation").isNotEqualTo(before);
        assertThat(coverageUsed()).isEqualTo(WEDNESDAY.toString());
    }

    @Test
    void theGenerationStoresItsCoverageAndFingerprint() {
        built(spec("to_date"));
        // the next day, 00:00 in Paris (UTC+1)
        assertThat(admin("SELECT coverage_as_of = '" + WEDNESDAY + "', coverage_rebuild_at = '2026-11-25T23:00:00Z', "
            + "coverage_fingerprint FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current"))
            .containsExactly(List.of("t", "t", walked().fingerprint()));
        assertThat(admin("SELECT trimestre_coverage_as_of = '" + WEDNESDAY + "' FROM " + MetricCompiler.viewName(METRIC)
            + " WHERE article = 'STEADY'")).containsExactly(List.of("t"));
    }

    @Test
    void noCompletedRunMeansEveryEntryColumnNull() {
        sql("DELETE FROM connector.connector_run WHERE connector_id = '" + writer + "'");
        built(spec("to_date"));
        assertThat(published()).containsOnlyNulls();
        assertThat(admin("SELECT trimestre_coverage_as_of FROM " + MetricCompiler.viewName(METRIC)
            + " WHERE article = 'STEADY'")).containsExactly(Arrays.asList((String) null));
        assertThat(coverageUsed()).isNull();
    }

    /**
     * One entry over sixteen measures publishes 54 values a point: more pairs than one {@code jsonb_build_object} takes
     * (PostgreSQL passes a function 100 arguments at most). It builds, and every column reads back.
     */
    @Test
    void aWideEntryBuildsAndReadsBackEveryColumn() {
        StringBuilder spec = new StringBuilder("materialize: true\nby: [article]\nmeasures:\n");
        List<String> measures = new ArrayList<>();
        for (int i = 0; i < MetricManifestParser.MAX_MEASURES; i++) {
            measures.add("q" + i);
            spec.append("  q").append(i).append(": { sum: quantite, unit: u }\n");
        }
        spec.append("periods:\n  trimestre: { on: ordered_on, period: quarter, compare: to_date, measures: [")
            .append(String.join(", ", measures)).append("] }");
        built(spec.toString());

        List<String> columns = new ArrayList<>(measures);
        List<String> expected = new ArrayList<>(Collections.nCopies(measures.size(), "122"));
        for (String m : measures) {
            columns.addAll(List.of("trimestre_" + m + "_current", "trimestre_" + m + "_previous"));
            expected.addAll(List.of("15", "7"));
        }
        columns.addAll(List.of("trimestre_current_start", "trimestre_current_end", "trimestre_previous_start",
            "trimestre_previous_end", "trimestre_days"));
        expected.addAll(List.of("2026-10-01", "2026-11-25", "2026-07-01", "2026-08-25", "55"));
        assertThat(columns).as("every value column but the coverage").hasSize(53);
        assertThat(admin("SELECT " + String.join(", ", columns.stream().map(c -> c + "::text").toList())
            + ", trimestre_coverage_as_of = '" + WEDNESDAY + "' FROM " + MetricCompiler.viewName(METRIC)
            + " WHERE article = 'STEADY'")).containsExactly(Stream.concat(expected.stream(), Stream.of("t")).toList());
    }

    // --- helpers ---

    void built(String spec) {
        applied(metric(spec));
        assertThat(materializer.materialize(due())).isEqualTo(PUBLISHED);
    }

    Verdict judge() {
        MetricFreshness.Live live = Jdbc.transaction(adminDs, "MetricPeriodsMaterializeIT.live",
            (Jdbc.TxFunction<MetricFreshness.Live>) c -> MetricFreshness.live(c, TENANT, ENTITY).orElseThrow());
        int version = version();
        return Jdbc.transaction(adminDs, "MetricPeriodsMaterializeIT.judge",
            (Jdbc.TxFunction<Verdict>) c -> MetricFreshness.judge(c, TENANT, METRIC, version, live));
    }

    MetricCoverage.Coverage walked() {
        return Jdbc.transaction(adminDs, "MetricPeriodsMaterializeIT.walk",
            (Jdbc.TxFunction<MetricCoverage.Coverage>) c -> MetricCoverage.walk(c, TENANT, ENTITY));
    }

    /** STEADY's entry columns, as the published view reads them. */
    List<String> published() {
        return admin("SELECT " + COLUMNS + " FROM " + MetricCompiler.viewName(METRIC) + " WHERE article = 'STEADY'")
            .getFirst();
    }

    String generation() {
        return admin("SELECT id::text FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current")
            .getFirst().getFirst();
    }

    String coverageUsed() {
        return admin("SELECT to_char(coverage_as_of AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') "
            + "FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current").getFirst().getFirst();
    }
}
