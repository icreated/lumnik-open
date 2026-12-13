package io.lumnik.hub.process;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.process.watch.ConditionText;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.view.ClockOperand;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.process.ProcessRuleEvaluator.Verdict.FALSE;
import static io.lumnik.hub.process.ProcessRuleEvaluator.Verdict.TRUE;
import static io.lumnik.hub.process.ProcessRuleEvaluator.Verdict.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A when: condition whose right-hand side is the clock: {@code now}, {@code now-12h}, {@code now-{column}h} (#2409). */
class ClockConditionTest {

    private static final Instant NOW = Instant.parse("2026-12-09T07:00:00Z");

    // --- the grammar ------------------------------------------------------------------------------------------

    @Test
    void nowAloneIsTheInstantItself() {
        ViewFilter f = ViewFilter.parseProcessCondition("due_on<now");
        assertThat(f.clock()).isEqualTo(new ClockOperand(1, BigDecimal.ZERO, null, ChronoUnit.MINUTES));
        assertThat(f.operandColumn()).isNull();
        assertThat(f.value()).isEqualTo("now");
    }

    @Test
    void aLiteralDurationTakesItsUnit() {
        assertThat(ViewFilter.parseProcessCondition("last_seen<now-15m").clock())
                .isEqualTo(new ClockOperand(-1, new BigDecimal("15"), null, ChronoUnit.MINUTES));
        assertThat(ViewFilter.parseProcessCondition("observed_at < now - 12h").clock())
                .isEqualTo(new ClockOperand(-1, new BigDecimal("12"), null, ChronoUnit.HOURS));
        assertThat(ViewFilter.parseProcessCondition("due_on>=now+3d").clock())
                .isEqualTo(new ClockOperand(1, new BigDecimal("3"), null, ChronoUnit.DAYS));
    }

    @Test
    void aColumnDurationIsTheSubjectsOwn() {
        ViewFilter f = ViewFilter.parseProcessCondition("free_chlorine_observed_at<now-{reading_valid_hours}h");
        assertThat(f.clock()).isEqualTo(new ClockOperand(-1, null, "reading_valid_hours", ChronoUnit.HOURS));
        assertThat(f.clock().column()).isEqualTo("reading_valid_hours");
        assertThat(f.operandColumn()).isNull();
        assertThat(f.value()).isEqualTo("now-{reading_valid_hours}h");
    }

    @Test
    void equalsAndContainsKeepReadingTheTextNow() {
        // a text column holding the word: an instant is never equal to now, so these stay literals
        assertThat(ViewFilter.parseProcessCondition("status=now").clock()).isNull();
        assertThat(ViewFilter.parseProcessCondition("note~now").clock()).isNull();
        assertThat(ViewFilter.parseProcessCondition("x<{now}").operandColumn()).isEqualTo("now");
    }

    @ParameterizedTest
    @ValueSource(strings = {"x<now-12", "x<now-12w", "x<now-1.5h", "x<now-h", "x<now-{}h", "x<now-{a}", "x<now 12h",
        "x<now-12h-1h", "x<NOW", "x<now -"})
    void aClockOperandOutOfTheGrammarIsRefusedWithItsForms(String raw) {
        assertThatThrownBy(() -> ViewFilter.parseProcessCondition(raw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("now-12h");
    }

    /** The word alone, or followed by a space, a sign: a value that only starts with it is no clock. */
    @ParameterizedTest
    @ValueSource(strings = {"x<nowhere", "x<now*2", "x<nowadays-1h", "x<now_12h"})
    void aValueThatOnlyStartsWithNowIsAnOrdinaryLiteral(String raw) {
        assertThatThrownBy(() -> ViewFilter.parseProcessCondition(raw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a number or ISO date");
    }

    @Test
    void aViewFilterStaysLiteral() {
        assertThatThrownBy(() -> ViewFilter.parse("due_on<now"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a number or ISO date");
    }

    @Test
    void aHandBuiltFilterTakesNoClock() {
        ViewFilter f = ViewFilter.parseProcessCondition("due_on<now");
        assertThatThrownBy(() -> ViewFilter.requireWellFormed(f))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("now");
    }

    // --- at apply ---------------------------------------------------------------------------------------------

    private final SchemaCard.Table table = new SchemaCard.Table("connector.v_basin", "Basins", List.of(
            new SchemaCard.Column("observed_at", "timestamp with time zone", "Observed at"),
            new SchemaCard.Column("due_on", "date", "Due on"),
            new SchemaCard.Column("valid_hours", "integer", "Valid (hours)"),
            new SchemaCard.Column("valid_ratio", "numeric", "Valid (decimal)"),
            new SchemaCard.Column("site", "text", "Site"),
            new SchemaCard.Column("valid_text", "text", "Valid, as text")));

    @Test
    void aDateOrATimestampAgainstTheClockIsAccepted() {
        assertThat(ProcessConditionResolver.resolve(List.of("observed_at<now-{valid_hours}h", "due_on<now",
            "observed_at>=now-{valid_ratio}d"), table)).hasSize(3);
    }

    @Test
    void theClockComparesADateOrATimestampOnly() {
        assertThatThrownBy(() -> ProcessConditionResolver.resolve(List.of("site<now"), table))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("when: 'site<now' reads the clock, and site is a text column — the clock compares a date "
                    + "or a timestamp");
        assertThatThrownBy(() -> ProcessConditionResolver.resolve(List.of("valid_hours<now-1d"), table))
                .hasMessageContaining("valid_hours is a number column");
    }

    @Test
    void anInstantIsNeverEqualToNow() {
        assertThatThrownBy(() -> ProcessConditionResolver.resolve(List.of("due_on=now"), table))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("when: 'due_on=now' compares due_on with the text 'now' — an instant is never equal to now; "
                    + "use < <= > >= to read the clock");
        assertThat(ProcessConditionResolver.resolve(List.of("site=now"), table)).hasSize(1);   // a text holding the word
    }

    @Test
    void theDurationColumnIsANumberOfTheTable() {
        assertThatThrownBy(() -> ProcessConditionResolver.resolve(List.of("observed_at<now-{valid_text}h"), table))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("when: 'observed_at<now-{valid_text}h' counts the hours in valid_text, a text column — "
                    + "name a number column");
        assertThatThrownBy(() -> ProcessConditionResolver.resolve(List.of("observed_at<now-{nope}h"), table))
                .hasMessageContaining("column 'nope' is not in connector.v_basin");
    }

    @Test
    void theColumnsReadIncludeTheDuration() {
        assertThat(WatchFingerprint.columnsRead(List.of(ViewFilter.parseProcessCondition("observed_at<now-{valid_hours}h"))))
                .containsExactly("observed_at", "valid_hours");
    }

    @Test
    void aClockIsWrittenOneWayWhateverItsSpaces() {
        assertThat(ConditionText.written(ViewFilter.parseProcessCondition("observed_at < now - {valid_hours} h"), false))
                .isEqualTo(ConditionText.written(ViewFilter.parseProcessCondition("observed_at<now-{valid_hours}h"), false))
                .isEqualTo("observed_at < now-{valid_hours}h");
        assertThat(ConditionText.written(ViewFilter.parseProcessCondition("due_on<now"), false)).isEqualTo("due_on < now");
        assertThat(ConditionText.written(ViewFilter.parseProcessCondition("due_on<now+0012d"), false))
                .isEqualTo("due_on < now+12d");
    }

    // --- the bound ---------------------------------------------------------------------------------------------

    @Test
    void theBoundIsNowMovedByTheDuration() {
        assertThat(ViewFilter.parseProcessCondition("a<now-12h").clock().bound(NOW, null))
                .isEqualTo(Instant.parse("2026-12-08T19:00:00Z"));
        assertThat(ViewFilter.parseProcessCondition("a<now+2d").clock().bound(NOW, null))
                .isEqualTo(Instant.parse("2026-12-11T07:00:00Z"));
        assertThat(ViewFilter.parseProcessCondition("a<now").clock().bound(NOW, null)).isEqualTo(NOW);
        assertThat(ViewFilter.parseProcessCondition("a<{v}").clock()).isNull();
    }

    @Test
    void aColumnDurationIsTheColumnsNumber() {
        ClockOperand c = ViewFilter.parseProcessCondition("a<now-{v}h").clock();
        assertThat(c.bound(NOW, new BigDecimal("1.5"))).isEqualTo(Instant.parse("2026-12-09T05:30:00Z"));
        assertThat(c.bound(NOW, null)).isNull();
        assertThat(c.bound(NOW, new BigDecimal("1e14"))).isNull();   // past what an instant holds
        assertThat(c.bound(NOW, new BigDecimal("1e40"))).isNull();
    }

    @Test
    void aDurationColumnIsReadAsTheOtherNumbersAre() {
        Instant old = Instant.parse("2026-12-09T05:00:00Z");
        assertThat(verdict("a<now-{v}h", Map.of("a", Timestamp.from(old), "v", 1))).isEqualTo(TRUE);
        assertThat(verdict("a<now-{v}h", Map.of("a", Timestamp.from(old), "v", "1.5"))).isEqualTo(TRUE);
        assertThat(verdict("a<now-{v}h", Map.of("a", Timestamp.from(old), "v", 2.5d))).isEqualTo(FALSE);
        assertThat(verdict("a<now-{v}h", Map.of("a", Timestamp.from(old), "v", "twelve"))).isEqualTo(UNKNOWN);
        assertThat(verdict("a<now-{v}h", Map.of("a", Timestamp.from(old), "v", Double.NaN))).isEqualTo(UNKNOWN);
    }

    // --- the verdict -------------------------------------------------------------------------------------------

    private static ProcessRuleEvaluator.Verdict verdict(String line, Map<String, Object> row) {
        return ProcessRuleEvaluator.verdict(row, List.of(ViewFilter.parseProcessCondition(line)), NOW);
    }

    @Test
    void aReadingOlderThanItsValidityIsInside() {
        Map<String, Object> row = Map.of("observed_at", Timestamp.from(Instant.parse("2026-12-08T01:10:00Z")),
            "valid_hours", 12);
        assertThat(verdict("observed_at<now-{valid_hours}h", row)).isEqualTo(TRUE);
    }

    @Test
    void aFreshReadingIsOutside() {
        Map<String, Object> row = Map.of("observed_at", Timestamp.from(Instant.parse("2026-12-09T06:40:00Z")),
            "valid_hours", 12);
        assertThat(verdict("observed_at<now-{valid_hours}h", row)).isEqualTo(FALSE);
    }

    @Test
    void theBoundItselfIsNotOlder() {
        Map<String, Object> row = Map.of("observed_at", Timestamp.from(Instant.parse("2026-12-08T19:00:00Z")));
        assertThat(verdict("observed_at<now-12h", row)).isEqualTo(FALSE);
        assertThat(verdict("observed_at<=now-12h", row)).isEqualTo(TRUE);
    }

    @Test
    void aMissingReadingOrValiditySaysNothing() {
        Map<String, Object> noReading = new HashMap<>();
        noReading.put("observed_at", null);
        noReading.put("valid_hours", 12);
        assertThat(verdict("observed_at<now-{valid_hours}h", noReading)).isEqualTo(UNKNOWN);
        Map<String, Object> noValidity = new HashMap<>();
        noValidity.put("observed_at", Timestamp.from(Instant.parse("2026-12-01T00:00:00Z")));
        noValidity.put("valid_hours", null);
        assertThat(verdict("observed_at<now-{valid_hours}h", noValidity)).isEqualTo(UNKNOWN);
        assertThat(verdict("observed_at<now-12h", Map.of("observed_at", "not a date"))).isEqualTo(UNKNOWN);
    }

    @Test
    void aDateIsMidnightUtc() {
        Map<String, Object> row = Map.of("due_on", Date.valueOf(LocalDate.parse("2026-12-09")));
        assertThat(verdict("due_on<now", row)).isEqualTo(TRUE);    // 2026-12-09T00:00Z < 07:00Z
        assertThat(verdict("due_on<now-7h", row)).isEqualTo(FALSE);
        assertThat(verdict("due_on<=now-7h", row)).isEqualTo(TRUE);
    }

    @Test
    void aClockLineNeedsAnInstant() {
        assertThatThrownBy(() -> ProcessRuleEvaluator.verdict(Map.of("a", Timestamp.from(NOW)),
                List.of(ViewFilter.parseProcessCondition("a<now"))))
                .isInstanceOf(IllegalStateException.class);
    }

    // --- spec.hold (#2435): a duration, or a number column of the row -----------------------------------------

    @Test
    void aHoldIsAConstantOrANumberColumn() {
        ProcessConditionResolver.validateHold(null, table);
        ProcessConditionResolver.validateHold("30m", table);
        ProcessConditionResolver.validateHold("{valid_hours}h", table);
    }

    @Test
    void aHoldCountedInATextColumnOrAMissingOneIsRefused() {
        assertThatThrownBy(() -> ProcessConditionResolver.validateHold("{valid_text}m", table))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("spec.hold counts the minutes in valid_text, a text column — name a number column");
        assertThatThrownBy(() -> ProcessConditionResolver.validateHold("{hold_minutes}m", table))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("spec.hold counts the minutes in hold_minutes — not a column of connector.v_basin");
    }
}
