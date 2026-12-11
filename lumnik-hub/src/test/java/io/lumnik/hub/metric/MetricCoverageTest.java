package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricCoverage.Coverage;
import io.lumnik.hub.metric.MetricManifest.Grain;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #2248: the period arithmetic of the coverage, and the floor that holds only for the same participants. */
class MetricCoverageTest {

    static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    static final List<Grain> WEEK = List.of(new Grain("week", "ordered_on"));

    @Test
    void aRebuildIsOwedFromTheStartOfThePeriodAfterTheCoveragesInTheZone() {
        Instant wednesday = Instant.parse("2026-11-25T10:00:00Z");
        // the week of 11-23 holds it: 11-23 completes on Monday 11-30, 00:00 in Paris (UTC+1)
        assertThat(MetricCoverage.rebuildAt(wednesday, WEEK, PARIS)).isEqualTo(Instant.parse("2026-11-29T23:00:00Z"));
        assertThat(MetricCoverage.rebuildAt(wednesday, List.of(new Grain("month", "ordered_on")), PARIS))
            .isEqualTo(Instant.parse("2026-11-30T23:00:00Z"));
        assertThat(MetricCoverage.rebuildAt(wednesday, List.of(new Grain("day", "ordered_on")), PARIS))
            .isEqualTo(Instant.parse("2026-11-25T23:00:00Z"));
        assertThat(MetricCoverage.rebuildAt(wednesday, List.of(new Grain("year", "ordered_on")), PARIS))
            .isEqualTo(Instant.parse("2026-12-31T23:00:00Z"));
        assertThat(MetricCoverage.rebuildAt(wednesday,
            List.of(new Grain("month", "ordered_on"), new Grain("week", "ordered_on")), PARIS))
            .as("the first entry to complete a period").isEqualTo(Instant.parse("2026-11-29T23:00:00Z"));
        assertThat(MetricCoverage.rebuildAt(null, WEEK, PARIS)).as("no coverage: any coverage owes a build").isNull();
    }

    @Test
    void rebuildAtTakesAQuarter() {
        List<Grain> quarter = List.of(new Grain("quarter", "ordered_on"));
        // November is in Q4: it completes on 1 January, 00:00 in Paris (UTC+1)
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-11-25T10:00:00Z"), quarter, PARIS))
            .isEqualTo(Instant.parse("2026-12-31T23:00:00Z"));
        // 30 September 22:30 UTC is 1 October in Paris: Q4 already
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-09-30T22:30:00Z"), quarter, PARIS))
            .isEqualTo(Instant.parse("2026-12-31T23:00:00Z"));
        // the first quarter completes on 1 April, at UTC+2 (summer time since 03-29)
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-02-10T10:00:00Z"), quarter, PARIS))
            .isEqualTo(Instant.parse("2026-03-31T22:00:00Z"));
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-05-10T10:00:00Z"), quarter, PARIS))
            .isEqualTo(Instant.parse("2026-06-30T22:00:00Z"));
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-08-10T10:00:00Z"), quarter, PARIS))
            .isEqualTo(Instant.parse("2026-09-30T22:00:00Z"));
    }

    @Test
    void theCoveragesPeriodIsTakenInTheZone() {
        // Sunday 22:30 UTC is Sunday 23:30 in Paris: the week of 11-16, complete on Monday 11-23
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-11-22T22:30:00Z"), WEEK, PARIS))
            .isEqualTo(Instant.parse("2026-11-22T23:00:00Z"));
        // Sunday 23:30 UTC is Monday 00:30 in Paris: the week of 11-23 already
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-11-22T23:30:00Z"), WEEK, PARIS))
            .isEqualTo(Instant.parse("2026-11-29T23:00:00Z"));
        // summer time until 10-25: a Tuesday at UTC+2, its week complete on Monday 10-26 at UTC+1
        assertThat(MetricCoverage.rebuildAt(Instant.parse("2026-10-20T10:00:00Z"), WEEK, PARIS))
            .isEqualTo(Instant.parse("2026-10-25T23:00:00Z"));
    }

    @Test
    void floorKeepsTheOldCoverageForTheSameParticipantsOnly() {
        Coverage old = new Coverage(Instant.parse("2026-11-25T10:00:00Z"), "fp-1");
        assertThat(MetricCoverage.floor(new Coverage(Instant.parse("2026-11-20T10:00:00Z"), "fp-1"), old)).isEqualTo(old);
        assertThat(MetricCoverage.floor(new Coverage(null, "fp-1"), old)).isEqualTo(old);
        Coverage newer = new Coverage(Instant.parse("2026-11-30T10:00:00Z"), "fp-1");
        assertThat(MetricCoverage.floor(newer, old)).isEqualTo(newer);
        Coverage otherTopology = new Coverage(Instant.parse("2026-11-20T10:00:00Z"), "fp-2");
        assertThat(MetricCoverage.floor(otherTopology, old)).isEqualTo(otherTopology);
        assertThat(MetricCoverage.floor(new Coverage(null, "fp-2"), old)).isEqualTo(new Coverage(null, "fp-2"));
        assertThat(MetricCoverage.floor(otherTopology, null)).isEqualTo(otherTopology);
    }
}
