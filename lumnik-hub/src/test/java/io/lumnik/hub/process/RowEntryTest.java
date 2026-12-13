package io.lumnik.hub.process;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.process.BandTable.Band;
import io.lumnik.hub.process.BandTable.Descent;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.Move;
import io.lumnik.hub.process.RowEntry.Observed;
import io.lumnik.hub.process.RowEntry.Step;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2287: a row Process decides when its subject enters the condition; every cell of the issue's table. */
class RowEntryTest {

    private static final Optional<State> NONE = Optional.empty();

    static Stream<Arguments> cells() {
        return Stream.of(
            Arguments.of(NONE, Verdict.TRUE, true, Optional.of(State.INSIDE)),
            Arguments.of(NONE, Verdict.FALSE, false, NONE),
            Arguments.of(NONE, Verdict.UNKNOWN, false, NONE),
            Arguments.of(Optional.of(State.INSIDE), Verdict.TRUE, false, Optional.of(State.INSIDE)),
            Arguments.of(Optional.of(State.INSIDE), Verdict.FALSE, false, NONE),
            Arguments.of(Optional.of(State.INSIDE), Verdict.UNKNOWN, false, Optional.of(State.INSIDE)),
            Arguments.of(Optional.of(State.UNKNOWN), Verdict.TRUE, false, Optional.of(State.INSIDE)),
            Arguments.of(Optional.of(State.UNKNOWN), Verdict.FALSE, false, NONE),
            Arguments.of(Optional.of(State.UNKNOWN), Verdict.UNKNOWN, false, Optional.of(State.UNKNOWN)));
    }

    private static Band band(String name) {
        return new Band(name, List.of("x"), "m", List.of());
    }

    private static final Band DEFAULT = new Band("hors-palier", List.of(), "d", List.of());
    private static final BandTable ONE = new BandTable(List.of(new Band(null, List.of("x"), "m", List.of())), null,
        Descent.SILENT);
    private static final BandTable SILENT = new BandTable(List.of(band("palier-2"), band("palier-1")), DEFAULT,
        Descent.SILENT);
    private static final BandTable DECIDE = new BandTable(SILENT.bands(), DEFAULT, Descent.DECIDE);

    private static Observed observed(Verdict... membership) {
        List<Verdict> m = List.of(membership);
        return new Observed(BandTable.rank(m), m);
    }

    private static final Observed IN_2 = observed(Verdict.TRUE, Verdict.TRUE);
    private static final Observed IN_1 = observed(Verdict.FALSE, Verdict.TRUE);
    private static final Observed NO_BAND = observed(Verdict.FALSE, Verdict.FALSE);
    private static final Observed UNKNOWN_NOW = observed(Verdict.UNKNOWN, Verdict.TRUE);

    private static Optional<Kept> inside(String band) {
        return Optional.of(new Kept(State.INSIDE, band));
    }

    /** A {@code when} Process, a table of one band with no name: every cell of #2287's table, as it was. */
    @ParameterizedTest(name = "{0} + {1} → decide {2}, then {3}")
    @MethodSource("cells")
    void aWhenProcessStepsAsBefore(Optional<State> before, Verdict verdict, boolean decide, Optional<State> next) {
        Step now = RowEntry.step(before.map(s -> new Kept(s, null)), observed(verdict), ONE);
        assertThat(now.decide()).isEqualTo(decide);
        assertThat(now.move()).isEqualTo(decide ? Move.RISE : Move.NONE);
        assertThat(now.next().map(Kept::state)).isEqualTo(next);
        assertThat(now.next().map(Kept::band).orElse(null)).isNull();
    }

    @Test
    void noBandToPalier2DecidesOnceAsPalier2() {
        Step step = RowEntry.step(Optional.empty(), IN_2, SILENT);
        assertThat(step.move()).isEqualTo(Move.RISE);
        assertThat(step.decide()).isTrue();
        assertThat(step.next()).isEqualTo(inside("palier-2"));
    }

    @Test
    void palier1ToPalier2Rises() {
        Step step = RowEntry.step(inside("palier-1"), IN_2, SILENT);
        assertThat(step.move()).isEqualTo(Move.RISE);
        assertThat(step.next()).isEqualTo(inside("palier-2"));
    }

    @Test
    void palier2ToPalier1IsSilentAndKeepsPalier1() {
        Step step = RowEntry.step(inside("palier-2"), IN_1, SILENT);
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).isEqualTo(inside("palier-1"));
    }

    @Test
    void palier2ToPalier1UnderDecideDecides() {
        Step step = RowEntry.step(inside("palier-2"), IN_1, DECIDE);
        assertThat(step.move()).isEqualTo(Move.DESCENT);
        assertThat(step.next()).isEqualTo(inside("palier-1"));
    }

    @Test
    void palier2ToNoBandUnderDecideDecides() {
        Step step = RowEntry.step(inside("palier-2"), NO_BAND, DECIDE);
        assertThat(step.move()).isEqualTo(Move.DESCENT);
        assertThat(step.next()).isEmpty();
    }

    @Test
    void palier2ToNoBandUnderSilentKeepsNothing() {
        Step step = RowEntry.step(inside("palier-2"), NO_BAND, SILENT);
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).isEmpty();
    }

    @Test
    void unknownChangesNothing() {
        for (Optional<Kept> before : List.of(Optional.<Kept>empty(), inside("palier-2"),
            Optional.of(new Kept(State.UNKNOWN, null)))) {
            Step step = RowEntry.step(before, UNKNOWN_NOW, DECIDE);
            assertThat(step.decide()).isFalse();
            assertThat(step.next()).isEqualTo(before);
        }
    }

    @Test
    void neverKnownAdoptsSilently() {
        Optional<Kept> never = Optional.of(new Kept(State.UNKNOWN, null));
        Step step = RowEntry.step(never, IN_2, DECIDE);
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).isEqualTo(inside("palier-2"));
        assertThat(RowEntry.step(never, NO_BAND, DECIDE).next()).isEmpty();
    }

    @Test
    void aBandNoLongerNamedReadsAsNeverKnown() {
        Step step = RowEntry.step(inside("palier-3"), IN_1, DECIDE);
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).isEqualTo(inside("palier-1"));
    }

    @Test
    void aSilentDescentRearmsARise() {
        Optional<Kept> kept = RowEntry.step(Optional.empty(), IN_2, SILENT).next();
        kept = RowEntry.step(kept, IN_1, SILENT).next();
        assertThat(RowEntry.step(kept, IN_2, SILENT).decide()).isTrue();
    }

    // ── #2401: a band decides only from the bands its from names ─

    /** Three bands, highest first; {@code palier-3} decides only from the bands {@code from} names. */
    private static BandTable from(Descent descent, String... from) {
        return new BandTable(List.of(new Band("palier-3", List.of("x"), "m", List.of(), List.of(from)),
            band("palier-2"), band("palier-1")), DEFAULT, descent);
    }

    private static final Observed IN_3 = observed(Verdict.TRUE, Verdict.TRUE, Verdict.TRUE);
    private static final Observed IN_2_OF_3 = observed(Verdict.FALSE, Verdict.TRUE, Verdict.TRUE);
    private static final Observed IN_1_OF_3 = observed(Verdict.FALSE, Verdict.FALSE, Verdict.TRUE);
    private static final Observed NO_BAND_OF_3 = observed(Verdict.FALSE, Verdict.FALSE, Verdict.FALSE);

    @Test
    void aRiseFromABandFromNamesDecides() {
        Step step = RowEntry.step(inside("palier-2"), IN_3, from(Descent.SILENT, "palier-2"));
        assertThat(step.move()).isEqualTo(Move.RISE);
        assertThat(step.next()).isEqualTo(inside("palier-3"));
    }

    @Test
    void aRiseFromABandFromDoesNotNameIsSilentButTakesTheBand() {
        Step step = RowEntry.step(Optional.empty(), IN_3, from(Descent.SILENT, "palier-2"));
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).as("tracked: the next move starts from palier-3").isEqualTo(inside("palier-3"));
    }

    @Test
    void theDefaultsNameInFromLetsARiseFromNoBandDecide() {
        BandTable t = from(Descent.SILENT, "hors-palier");
        assertThat(RowEntry.step(Optional.empty(), IN_3, t).move()).isEqualTo(Move.RISE);
        assertThat(RowEntry.step(inside("palier-1"), IN_3, t).decide()).isFalse();
    }

    /** A jump is one move, from the band left: {@code from} is never read against a band passed on the way. */
    @Test
    void aJumpIsReadFromTheBandLeft() {
        BandTable t = from(Descent.SILENT, "palier-2");
        assertThat(RowEntry.step(inside("palier-1"), IN_3, t).decide()).as("palier-1 → palier-3").isFalse();
        assertThat(RowEntry.step(Optional.empty(), IN_3, t).decide()).as("no band → palier-3").isFalse();
        assertThat(RowEntry.step(inside("palier-1"), IN_3, from(Descent.SILENT, "palier-1")).move())
            .isEqualTo(Move.RISE);
    }

    /** The issue's example: no band → palier-3 is silent, then palier-1 → palier-3 decides. */
    @Test
    void aFilteredRiseIsTrackedSoTheNextOneDecides() {
        BandTable t = from(Descent.SILENT, "palier-1");
        Step first = RowEntry.step(Optional.empty(), IN_3, t);
        assertThat(first.decide()).isFalse();
        Optional<Kept> kept = RowEntry.step(first.next(), IN_1_OF_3, t).next();
        assertThat(kept).isEqualTo(inside("palier-1"));
        assertThat(RowEntry.step(kept, IN_3, t).move()).isEqualTo(Move.RISE);
    }

    @Test
    void underDecideFromFiltersADescentTheSameWay() {
        BandTable t = new BandTable(List.of(band("palier-3"), band("palier-2"),
            new Band("palier-1", List.of("x"), "m", List.of(), List.of("palier-3"))), DEFAULT, Descent.DECIDE);
        Step filtered = RowEntry.step(inside("palier-2"), IN_1_OF_3, t);
        assertThat(filtered.decide()).isFalse();
        assertThat(filtered.next()).isEqualTo(inside("palier-1"));
        assertThat(RowEntry.step(inside("palier-3"), IN_1_OF_3, t).move()).isEqualTo(Move.DESCENT);
    }

    @Test
    void aDescentIntoNoBandKeepsItsRule() {
        Step step = RowEntry.step(inside("palier-3"), NO_BAND_OF_3, from(Descent.DECIDE, "palier-1"));
        assertThat(step.move()).isEqualTo(Move.DESCENT);
        assertThat(step.next()).isEmpty();
    }

    @Test
    void theStartingPointStillDecidesNothing() {
        Optional<Kept> never = Optional.of(new Kept(State.UNKNOWN, null));
        BandTable t = from(Descent.DECIDE, "hors-palier");
        assertThat(RowEntry.step(never, IN_3, t).decide()).isFalse();
        assertThat(RowEntry.step(never, IN_3, t).next()).isEqualTo(inside("palier-3"));
    }

    @Test
    void aBandWithoutFromDecidesFromAnyBand() {
        BandTable t = from(Descent.SILENT);
        assertThat(RowEntry.step(Optional.empty(), IN_3, t).move()).isEqualTo(Move.RISE);
        assertThat(RowEntry.step(inside("palier-2"), IN_3, t).move()).isEqualTo(Move.RISE);
        assertThat(RowEntry.step(inside("palier-3"), IN_2_OF_3, t).decide()).isFalse();
    }

    @Test
    void aBandIsKeptOnlyInside() {
        assertThatThrownBy(() -> new Kept(State.UNKNOWN, "palier-2")).isInstanceOf(IllegalArgumentException.class);
    }

    // #2435: a Process with spec.hold decides once its when has held continuously for the duration

    private static final Instant T0910 = Instant.parse("2026-12-09T09:10:00Z");
    private static final Observed IN = observed(Verdict.TRUE);
    private static final Observed OUT = observed(Verdict.FALSE);
    private static final Observed UNKNOWN_ONE = observed(Verdict.UNKNOWN);

    /** The step at {@code hhmm} of a 30-minute hold: held when the subject is inside since {@code hhmm - 30m} or before. */
    private static Step heldStep(Optional<Kept> before, Observed now, String hhmm) {
        Instant at = Instant.parse("2026-12-09T" + hhmm + ":00Z");
        return RowEntry.step(before, now, ONE, at, () -> at.minus(Duration.ofMinutes(30)));
    }

    private static Optional<Kept> holdingSince(Instant since) {
        return Optional.of(Kept.holding(since));
    }

    @Test
    void enteringStartsTheHoldInSilence() {
        Step step = heldStep(Optional.empty(), IN, "09:10");
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).isEqualTo(holdingSince(T0910));
    }

    @Test
    void stayingInsideShorterThanTheHoldIsSilentAndKeepsItsStart() {
        Step step = heldStep(holdingSince(T0910), IN, "09:39");
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).isEqualTo(holdingSince(T0910));
    }

    @Test
    void theHoldReachedDecidesOnce() {
        Step step = heldStep(holdingSince(T0910), IN, "09:40");
        assertThat(step.move()).isEqualTo(Move.RISE);
        assertThat(step.next()).isEqualTo(inside(null));
        assertThat(heldStep(step.next(), IN, "09:50").decide()).as("inside after the decision: silence").isFalse();
    }

    @Test
    void leavingBeforeTheHoldOwesNothingAndStartsAgainFromZero() {
        Step out = heldStep(holdingSince(T0910), OUT, "09:30");
        assertThat(out.decide()).isFalse();
        assertThat(out.next()).isEmpty();
        assertThat(heldStep(out.next(), IN, "09:35").next()).isEqualTo(holdingSince(Instant.parse("2026-12-09T09:35:00Z")));
    }

    @Test
    void anUnknownValueBreaksTheHold() {
        Step step = heldStep(holdingSince(T0910), UNKNOWN_ONE, "09:45");
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).as("not « held »: started again at the next known reading").isEmpty();
    }

    @Test
    void anUnknownValueChangesNothingOnceDecided() {
        Step step = heldStep(inside(null), UNKNOWN_ONE, "09:45");
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).isEqualTo(inside(null));
    }

    @Test
    void aHoldingSubjectIsInNoBandYet() {
        assertThat(RowEntry.rank(holdingSince(T0910), ONE)).isEqualTo(1);
    }

    @Test
    void onlyAHoldingSubjectKeepsAStart() {
        assertThatThrownBy(() -> new Kept(State.INSIDE, null, T0910)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Kept(State.HOLDING, null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    /** The review of #2435: a duration that cannot be counted breaks a hold, and never hides an exit. */
    @Test
    void aDurationThatCannotBeCountedBreaksAHoldAndHidesNoExit() {
        Instant at = Instant.parse("2026-12-09T09:45:00Z");
        assertThat(RowEntry.step(holdingSince(T0910), IN, ONE, at, () -> null).next()).isEmpty();
        assertThat(RowEntry.step(inside(null), OUT, ONE, at, () -> null).next()).as("a decided subject leaves: re-armed")
            .isEmpty();
        assertThat(RowEntry.step(Optional.empty(), IN, ONE, at, () -> null).next()).as("entering needs no duration")
            .isEqualTo(holdingSince(at));
    }
}
