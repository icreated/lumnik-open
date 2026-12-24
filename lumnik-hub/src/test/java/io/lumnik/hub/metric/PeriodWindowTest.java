package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2304: the window a generation stores for a {@code periods} entry, and the two forms a decision cites it in: the
 * {@code window} object and the suffix of a definition. Both literals are the ones {@code MetricDecisionEvidenceTest}
 * holds for the same window.
 */
class PeriodWindowTest {

    private static final ObjectMapper READ = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .build();

    private static final PeriodWindow WINDOW = new PeriodWindow(LocalDate.parse("2026-10-01"),
        LocalDate.parse("2026-11-10"), LocalDate.parse("2026-07-01"), LocalDate.parse("2026-08-10"), 40,
        Instant.parse("2026-11-10T17:00:00Z"));

    private static JsonNode tree(String json) throws Exception {
        return READ.readTree(json);
    }

    @Test
    void theStoredObjectRoundTripsAndNamesNoEntry() throws Exception {
        JsonNode stored = tree(WINDOW.json().toString());
        assertThat(stored.has("entry")).isFalse();
        assertThat(PeriodWindow.of(stored)).contains(WINDOW);
    }

    @Test
    void theEvidenceObjectOpensWithTheEntryAndKeepsTheOrder() throws Exception {
        JsonNode window = WINDOW.json("trimestre");
        assertThat(window).isEqualTo(tree("""
            {"entry": "trimestre", "current_start": "2026-10-01", "current_end": "2026-11-10",
             "previous_start": "2026-07-01", "previous_end": "2026-08-10", "days": 40,
             "coverage_as_of": "2026-11-10T17:00:00Z"}"""));
        assertThat(window.fieldNames()).toIterable().containsExactly("entry", "current_start", "current_end",
            "previous_start", "previous_end", "days", "coverage_as_of");
    }

    @Test
    void theSuffixIsTheOneADefinitionCarries() {
        assertThat(WINDOW.said()).isEqualTo("; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), "
            + "40 complete days, coverage 2026-11-10T17:00:00Z");
    }

    @Test
    void oneDayIsSaidInTheSingularAndNoneInThePlural() {
        PeriodWindow one = new PeriodWindow(WINDOW.currentStart(), WINDOW.currentEnd(), WINDOW.previousStart(),
            WINDOW.previousEnd(), 1, WINDOW.coverageAsOf());
        PeriodWindow none = new PeriodWindow(WINDOW.currentStart(), WINDOW.currentEnd(), WINDOW.previousStart(),
            WINDOW.previousEnd(), 0, WINDOW.coverageAsOf());
        assertThat(one.said()).contains(", 1 complete day, coverage ");
        assertThat(none.said()).contains(", 0 complete days, coverage ");
    }

    @Test
    void whatIsNotAWindowReadsAsNone() throws Exception {
        assertThat(PeriodWindow.of(null)).isEmpty();
        assertThat(PeriodWindow.of(tree("null"))).isEmpty();
        assertThat(PeriodWindow.of(tree("{}"))).isEmpty();
        assertThat(PeriodWindow.of(tree("""
            {"current_start": "2026-10-01", "current_end": "2026-11-10", "previous_start": "2026-07-01",
             "previous_end": "2026-08-10", "days": 40, "coverage_as_of": null}"""))).isEmpty();
    }
}
