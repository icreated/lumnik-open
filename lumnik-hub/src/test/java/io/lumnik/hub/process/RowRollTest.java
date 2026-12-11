package io.lumnik.hub.process;

import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.entity.JoinedWindows.WindowRead;
import io.lumnik.hub.process.RowRoll.Action;
import io.lumnik.hub.process.RowRoll.Next;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2304: a row watch's step when a publication moves the windows its Process reads — each case of « The row watch's
 * period rules », in their precedence: back, rearm, replay, then continue and record; and when a row read before the step
 * is out of step with its watch.
 */
class RowRollTest {

    private static final String SALES = "pc_croissance";
    private static final String RATE = "pc_ponctualite";

    private static RowAnchor quarter(String start) {
        return new RowAnchor(SALES, "trimestre", start == null ? null : LocalDate.parse(start));
    }

    private static RowAnchor rate(String start) {
        return new RowAnchor(RATE, "douze", start == null ? null : LocalDate.parse(start));
    }

    /** What a row with no group reads changed for a column of the condition, of the quarter. */
    private static final WindowRead QUARTER_CHANGED = new WindowRead(SALES, "trimestre", "ca_trim");

    @Test
    void aLaterStartRearmsUnderRearm() {
        assertThat(RowRoll.step(List.of(quarter("2026-07-01")), List.of(quarter("2026-10-01")), Roll.REARM, null))
            .isEqualTo(new Next(Action.REARM, List.of(quarter("2026-10-01")),
                "a new period: trimestre of pc_croissance from 2026-10-01"));
    }

    @Test
    void aLaterStartContinuesUnderContinue() {
        assertThat(RowRoll.step(List.of(quarter("2026-07-01")), List.of(quarter("2026-10-01")), Roll.CONTINUE, null))
            .isEqualTo(new Next(Action.CONTINUE, List.of(quarter("2026-10-01")), null));
    }

    @Test
    void anEarlierStartIsABack() {
        assertThat(RowRoll.step(List.of(quarter("2026-10-01")), List.of(quarter("2026-07-01")), Roll.CONTINUE, null))
            .isEqualTo(new Next(Action.BACK, List.of(quarter("2026-07-01")),
                "the period of trimestre of pc_croissance moved back"));
    }

    @Test
    void aBackWinsOverALaterStartWhereverItStands() {
        Next next = RowRoll.step(List.of(quarter("2026-07-01"), rate("2025-12-01")),
            List.of(quarter("2026-10-01"), rate("2025-11-01")), Roll.REARM, null);
        assertThat(next.action()).isEqualTo(Action.BACK);
        assertThat(next.cause()).isEqualTo("the period of douze of pc_ponctualite moved back");
        assertThat(next.anchors()).containsExactly(quarter("2026-10-01"), rate("2025-11-01"));
    }

    @Test
    void aWindowWithNoStartKeepsTheOneHeld() {
        assertThat(RowRoll.step(List.of(quarter("2026-07-01")), List.of(quarter(null)), Roll.REARM, null))
            .isEqualTo(new Next(Action.NONE, List.of(quarter("2026-07-01")), null));
    }

    @Test
    void aWindowNotHeldYetIsRecorded() {
        assertThat(RowRoll.step(List.of(quarter("2026-07-01")), List.of(quarter("2026-07-01"), rate("2025-12-01")),
            Roll.REARM, null))
            .isEqualTo(new Next(Action.RECORD, List.of(quarter("2026-07-01"), rate("2025-12-01")), null));
    }

    @Test
    void aWindowNeverKnownIsNoAnchor() {
        assertThat(RowRoll.step(List.of(), List.of(quarter(null)), Roll.REARM, null))
            .isEqualTo(new Next(Action.NONE, List.of(), null));
    }

    /** The order is the Process's, as cited now; a window it no longer reads is forgotten. */
    @Test
    void theOrderIsTheOneCitedNow() {
        assertThat(RowRoll.step(List.of(rate("2025-12-01"), new RowAnchor(SALES, "annee", LocalDate.parse("2026-01-01")),
                quarter("2026-07-01")), List.of(quarter("2026-07-01"), rate(null)), Roll.CONTINUE, null))
            .isEqualTo(new Next(Action.NONE, List.of(quarter("2026-07-01"), rate("2025-12-01")), null));
    }

    @Test
    void whatARowWithNoGroupReadsChangedReplaysAtTheSameAnchors() {
        assertThat(RowRoll.step(List.of(quarter("2026-10-01")), List.of(quarter("2026-10-01")), Roll.REARM,
            QUARTER_CHANGED))
            .isEqualTo(new Next(Action.REPLAY, List.of(quarter("2026-10-01")),
                "the window of trimestre of pc_croissance changed"));
    }

    @Test
    void aReplayUnderContinueMovesTheAnchorsToo() {
        assertThat(RowRoll.step(List.of(quarter("2026-07-01")), List.of(quarter("2026-10-01")), Roll.CONTINUE,
            QUARTER_CHANGED))
            .isEqualTo(new Next(Action.REPLAY, List.of(quarter("2026-10-01")),
                "the window of trimestre of pc_croissance changed"));
    }

    @Test
    void aRearmWinsOverAReplay() {
        assertThat(RowRoll.step(List.of(quarter("2026-07-01")), List.of(quarter("2026-10-01")), Roll.REARM,
            QUARTER_CHANGED).action()).isEqualTo(Action.REARM);
    }

    @Test
    void aBackWinsOverAReplay() {
        assertThat(RowRoll.step(List.of(quarter("2026-10-01")), List.of(quarter("2026-07-01")), Roll.REARM,
            QUARTER_CHANGED).action()).isEqualTo(Action.BACK);
    }

    @Test
    void nothingChangedAtTheSameAnchorsIsNothing() {
        assertThat(RowRoll.step(List.of(quarter("2026-10-01")), List.of(quarter("2026-10-01")), Roll.REARM, null))
            .isEqualTo(new Next(Action.NONE, List.of(quarter("2026-10-01")), null));
    }

    /** What a baseline starts from: each window at its start now, or at the one held when it has none. */
    @Test
    void aBaselineTakesTheStartsNowTheHeldOnesWhereThereIsNone() {
        assertThat(RowRoll.moved(List.of(quarter("2026-07-01"), rate("2025-12-01")),
            List.of(quarter("2026-10-01"), rate(null))))
            .containsExactly(quarter("2026-10-01"), rate("2025-12-01"));
    }

    /** What an apply keeping its baseline records: the anchors held, a window it starts reading at its start now. */
    @Test
    void anApplyKeepingItsBaselineKeepsTheHeldOnes() {
        assertThat(RowRoll.kept(List.of(quarter("2026-07-01")), List.of(rate("2025-12-01"), quarter("2026-10-01"))))
            .containsExactly(rate("2025-12-01"), quarter("2026-07-01"));
    }

    // --- a row out of step with its watch: neither kept nor decided ---

    @Test
    void aRowAheadUnderRearmIsOutOfStep() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-07-01")), List.of(quarter("2026-10-01")), Roll.REARM)).isTrue();
    }

    /** Under continue the state crosses the period: a row ahead is judged. */
    @Test
    void aRowAheadUnderContinueIsInStep() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-07-01")), List.of(quarter("2026-10-01")), Roll.CONTINUE))
            .isFalse();
    }

    @Test
    void aRowBehindIsOutOfStepUnderEitherRoll() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-10-01")), List.of(quarter("2026-07-01")), Roll.REARM)).isTrue();
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-10-01")), List.of(quarter("2026-07-01")), Roll.CONTINUE))
            .isTrue();
    }

    @Test
    void aRowAtTheWatchsAnchorsIsInStep() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-10-01"), rate("2025-12-01")),
            List.of(quarter("2026-10-01"), rate("2025-12-01")), Roll.REARM)).isFalse();
    }

    /** One window out of step is enough, wherever it stands. */
    @Test
    void oneWindowOutOfStepIsEnough() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-10-01"), rate("2025-12-01")),
            List.of(quarter("2026-10-01"), rate("2025-11-01")), Roll.CONTINUE)).isTrue();
    }

    /** A row that reads no window (no result, no key, no coverage) is no reason to skip it. */
    @Test
    void aWindowTheRowReadsNoneOfIsNoReason() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-07-01")), List.of(quarter(null)), Roll.REARM)).isFalse();
    }

    @Test
    void aWindowTheWatchHoldsNoAnchorOfIsNoReason() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-07-01")), List.of(rate("2026-01-01")), Roll.REARM)).isFalse();
        assertThat(RowRoll.outOfStep(List.of(), List.of(quarter("2026-10-01")), Roll.REARM)).isFalse();
    }

    /** A Process with no roll reads no window. */
    @Test
    void aProcessWithNoRollIsNeverOutOfStep() {
        assertThat(RowRoll.outOfStep(List.of(quarter("2026-10-01")), List.of(quarter("2026-07-01")), null)).isFalse();
    }

    /**
     * A row's anchors are read from its hidden {@code _<metric>_windows}, one per window the watch holds, in its order:
     * a start null where the row holds no window of it, or none at all.
     */
    @Test
    void aRowsAnchorsAreTheStartsOfItsWindows() {
        Map<String, Object> row = new HashMap<>();
        row.put("_pc_croissance_windows", """
            {"trimestre": {"current_start": "2026-10-01", "current_end": "2026-10-25", "previous_start": "2026-07-01",
             "previous_end": "2026-07-25", "days": 24, "coverage_as_of": "2026-10-25T10:00:00Z"}}""");
        row.put("_pc_ponctualite_windows", null);
        assertThat(RowAnchor.inRow(row, List.of(rate("2025-12-01"), quarter("2026-07-01"),
                new RowAnchor(SALES, "annee", LocalDate.parse("2026-01-01"))), new JoinedWindows.Memo()))
            .containsExactly(rate(null), quarter("2026-10-01"), new RowAnchor(SALES, "annee", null));
    }
}
