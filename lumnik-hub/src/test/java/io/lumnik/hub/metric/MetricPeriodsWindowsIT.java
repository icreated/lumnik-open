package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricReader.JoinedGeneration;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2304 PR 2: the windows a build stores with its generation ({@code core.metric_generation.windows}), one per
 * {@code periods} entry, cut at the coverage the build sets and read from the entry's bounds alone, never from a point.
 * Built on Wednesday 2026-11-25 (Paris) as {@link MetricPeriodsMaterializeIT}: the quarter to date holds the 55 days
 * from 10-01 to 11-24, the month to date the 24 days from 11-01, the last complete quarter is Q3.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricPeriodsWindowsIT extends MetricOverTimeITSupport {

    static final Instant WEDNESDAY = Instant.parse("2026-11-25T10:00:00Z");
    static final ObjectMapper JSON = new ObjectMapper();

    static final String TWO_ENTRIES = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        periods:
          trimestre: { on: ordered_on, period: quarter, compare: to_date, measures: [quantite] }
          mois: { on: ordered_on, period: month, compare: complete, measures: [quantite] }""";

    @BeforeEach
    void steadySalesAndAWriter() {
        rows("'P1', 'STEADY', '2026-08-15', 7", "'C1', 'STEADY', '2026-10-05', 10", "'C2', 'STEADY', '2026-11-24', 5");
        run(writer("c2248_w", TABLE), null, "Completed", WEDNESDAY);
    }

    @Test
    void aBuildWritesEachEntrysWindow() throws Exception {
        built(TWO_ENTRIES);
        JsonNode windows = windows();
        assertThat(windows.fieldNames()).toIterable().containsExactlyInAnyOrder("trimestre", "mois");   // jsonb keeps no order
        assertThat(windows.path("trimestre")).isEqualTo(JSON.readTree("""
            {"current_start": "2026-10-01", "current_end": "2026-11-25", "previous_start": "2026-07-01",
             "previous_end": "2026-08-25", "days": 55, "coverage_as_of": "2026-11-25T10:00:00Z"}"""));
        assertThat(windows.path("mois")).isEqualTo(JSON.readTree("""
            {"current_start": "2026-10-01", "current_end": "2026-11-01", "previous_start": "2026-09-01",
             "previous_end": "2026-10-01", "days": 31, "coverage_as_of": "2026-11-25T10:00:00Z"}"""));
        // every point of the published view carries the very same bounds, days and coverage
        for (String entry : List.of("trimestre", "mois"))
            for (List<String> point : admin("SELECT " + entry + "_current_start::text, " + entry + "_current_end::text, "
                + entry + "_previous_start::text, " + entry + "_previous_end::text, " + entry + "_days::text, to_char("
                + entry + "_coverage_as_of AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM "
                + MetricCompiler.viewName(METRIC))) {
                JsonNode w = windows.path(entry);
                assertThat(point).as(entry).containsExactly(w.path("current_start").asText(),
                    w.path("current_end").asText(), w.path("previous_start").asText(), w.path("previous_end").asText(),
                    w.path("days").asText(), w.path("coverage_as_of").asText());
            }
        assertThat(PeriodWindow.of(windows.path("trimestre"))).isPresent();
        JoinedGeneration joined = Jdbc.transaction(adminDs, "MetricPeriodsWindowsIT.joined",
            (Jdbc.TxFunction<JoinedGeneration>) c -> MetricReader.joinedGeneration(c, TENANT, METRIC).orElseThrow());
        assertThat(joined.windows()).isEqualTo(windows);
    }

    @Test
    void aResultWithNoGroupHasItsWindows() throws Exception {
        built("""
            materialize: true
            by: [article]
            where: [quantite>100000]
            measures:
              quantite: { sum: quantite, unit: u }
            periods:
              trimestre: { on: ordered_on, period: quarter, compare: to_date, measures: [quantite] }""");
        assertThat(admin("SELECT points::text FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current"))
            .containsExactly(List.of("0"));
        assertThat(windows().path("trimestre").path("days").asInt()).isEqualTo(55);
    }

    @Test
    void noCoverageNoWindows() {
        sql("DELETE FROM connector.connector_run WHERE connector_id IN (SELECT id FROM connector.connector "
            + "WHERE name LIKE 'c2248_%')");
        built(TWO_ENTRIES);
        assertThat(admin("SELECT windows IS NULL FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current"))
            .containsExactly(List.of("t"));
    }

    @Test
    void aMetricWithoutPeriodsHasNone() {
        built(WEEKLY);
        assertThat(admin("SELECT windows IS NULL FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current"))
            .containsExactly(List.of("t"));
    }

    // --- helpers ---

    void built(String spec) {
        applied(metric(spec));
        assertThat(materializer.materialize(due())).isEqualTo(PUBLISHED);
    }

    /** The current generation's windows. */
    JsonNode windows() throws Exception {
        return JSON.readTree(admin("SELECT windows::text FROM core.metric_generation WHERE metric = '" + METRIC
            + "' AND current").getFirst().getFirst());
    }
}
