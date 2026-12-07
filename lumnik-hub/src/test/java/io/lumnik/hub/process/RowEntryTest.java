package io.lumnik.hub.process;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.process.RowEntry.Step;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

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

    @ParameterizedTest(name = "{0} + {1} → decide {2}, then {3}")
    @MethodSource("cells")
    void eachCellOfTheTable(Optional<State> now, Verdict verdict, boolean decide, Optional<State> next) {
        assertThat(RowEntry.step(now, verdict)).isEqualTo(new Step(decide, next));
    }
}
