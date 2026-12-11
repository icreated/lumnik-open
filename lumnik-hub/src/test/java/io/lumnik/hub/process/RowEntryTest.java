package io.lumnik.hub.process;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.process.BandTable.Band;
import io.lumnik.hub.process.BandTable.Descent;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.Move;
import io.lumnik.hub.process.RowEntry.Observed;
import io.lumnik.hub.process.RowEntry.Step;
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

    @Test
    void aBandIsKeptOnlyInside() {
        assertThatThrownBy(() -> new Kept(State.UNKNOWN, "palier-2")).isInstanceOf(IllegalArgumentException.class);
    }
}
