package io.lumnik.hub.lux;

import io.lumnik.hub.lux.BusinessReading.Accepted;
import io.lumnik.hub.lux.BusinessReading.Doubt;
import io.lumnik.hub.lux.LuxAnswer.Business;
import io.lumnik.hub.lux.LuxAnswer.Policy;
import io.lumnik.hub.lux.LuxAnswer.Reason;
import io.lumnik.hub.lux.LuxAnswer.RuleVerdict;
import io.lumnik.hub.lux.LuxAnswer.Trust;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2695: what a person is told of an answer's doubts: each once, and that some were left out. */
class BusinessReadingTest {

    private static final Instant SEVEN = Instant.parse("2026-12-25T06:00:00Z");

    @Test
    void oneMissedDeadlineIsOneDoubtWhetherItsSourceIsHiddenOrNot() {
        Reason named = missed("endpoint:accounting/default", SEVEN, "Europe/Paris");
        Reason hidden = missed(null, SEVEN, null);
        Doubt once = new Doubt("delivery.missed", SEVEN, "Europe/Paris");

        assertThat(line(0, named, hidden).doubts()).containsExactly(once);
        assertThat(line(0, hidden, named).doubts()).containsExactly(once);
    }

    @Test
    void anotherInstantIsAnotherDoubtAndTheWorstStaysFirst() {
        assertThat(line(0, missed(null, SEVEN, null), missed(null, SEVEN.plusSeconds(3600), null)).doubts())
            .extracting(Doubt::since).containsExactly(SEVEN, SEVEN.plusSeconds(3600));
    }

    @Test
    void theReasonsLeftOutAreCounted() {
        assertThat(line(3, missed(null, SEVEN, null)).omitted()).isEqualTo(3);
    }

    @Test
    void aVitalWithNoTitleToReadHasNone() {
        assertThat(line(0).title()).isNull();
    }

    /** #2720: one line for a figure, whatever the number of sources: how many rows in all, and of which source never. */
    @Test
    void whatSeveralSourcesAcceptIsOneCount() {
        BusinessReading.Line line = line(0, List.of(accepted("table:connector.t_a", 3), accepted(null, 2)));

        assertThat(line.accepted()).containsExactly(new Accepted("content.rows-without-key", 5L));
        assertThat(line(0).accepted()).isEmpty();
    }

    private static Reason accepted(String component, long rows) {
        return new Reason("content.rows-without-key", component, null, null, null, List.of("vital:v"), null, rows, null, null);
    }

    private static Reason missed(String component, Instant since, String zone) {
        return new Reason("delivery.missed", component, since, zone, null, List.of("vital:v"), null, null, null, null);
    }

    private static BusinessReading.Line line(int omitted, Reason... reasons) {
        return line(omitted, List.of(), reasons);
    }

    private static BusinessReading.Line line(int omitted, List<Reason> accepted, Reason... reasons) {
        RuleVerdict verdict = new RuleVerdict("vital:v", "metric:m",
            new Business("healthy", "rule.healthy", new Policy("v", 1, SEVEN, null), null),
            new Trust("late", SEVEN, List.of(reasons), omitted, accepted), false);
        return BusinessReading.of(new LuxAnswer(SEVEN, List.of(verdict)), Map.of()).vitals().getFirst();
    }

    /** #2840: an older export put back counts no row: one line of its code, whatever the number of sources. */
    @Test
    void anOlderExportPutBackIsToldWithoutACount() {
        Instant old = Instant.parse("2026-12-28T05:30:00Z");
        Reason back = new Reason("delivery.stepped-back", "endpoint:a/b", null, null, null, List.of("vital:v"), null, null,
            old, old.plusSeconds(86_400));
        assertThat(BusinessReading.accepted(List.of(back, back)))
            .containsExactly(new Accepted("delivery.stepped-back", null));
    }
}
