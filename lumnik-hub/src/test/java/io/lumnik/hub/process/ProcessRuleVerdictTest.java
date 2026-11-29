package io.lumnik.hub.process;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** #2211: a when condition over a metric's row is true, false or unknown; a null is unknown, never an exit (§7). */
class ProcessRuleVerdictTest {

    private static List<ViewFilter> when(String... raw) {
        return Stream.of(raw).map(ViewFilter::parseProcessCondition).toList();
    }

    /** A row that keeps a null value, which {@code Map.of} refuses. */
    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) row.put((String) pairs[i], pairs[i + 1]);
        return row;
    }

    static Stream<Arguments> rows() {
        return Stream.of(
            Arguments.of("every filter true", row("a", 8, "b", "X"), when("a<15", "b=X"), Verdict.TRUE),
            Arguments.of("one false filter beside a null", row("a", null, "b", "Y"), when("a<15", "b=X"),
                Verdict.FALSE),
            Arguments.of("a null alone", row("a", null), when("a<15"), Verdict.UNKNOWN),
            Arguments.of("a null beside a true filter", row("a", null, "b", "X"), when("a<15", "b=X"),
                Verdict.UNKNOWN),
            Arguments.of("a null operand column", row("a", 8, "limit", null), when("a<{limit}"), Verdict.UNKNOWN),
            Arguments.of("no condition", row(), when(), Verdict.TRUE),
            // a value the condition cannot compare says nothing either: an exit would be invented (code review)
            Arguments.of("NaN against a number", row("a", Double.NaN), when("a<15"), Verdict.UNKNOWN),
            Arguments.of("infinity equal to a number", row("a", Double.POSITIVE_INFINITY), when("a=15"),
                Verdict.UNKNOWN),
            Arguments.of("dirty text against a number", row("a", "abc"), when("a<15"), Verdict.UNKNOWN),
            Arguments.of("text that is no date", row("d", "soon"), when("d<2026-01-01"), Verdict.UNKNOWN),
            Arguments.of("a number against a column that is no number", row("a", 8, "limit", "abc"),
                when("a<{limit}"), Verdict.UNKNOWN),
            Arguments.of("an incomparable beside a false filter", row("a", Double.NaN, "b", "Y"),
                when("a<15", "b=X"), Verdict.FALSE));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    void the_verdict(String name, Map<String, Object> row, List<ViewFilter> when, Verdict expected) {
        assertThat(ProcessRuleEvaluator.verdict(row, when)).isEqualTo(expected);
    }

    /** A row Process reads the same rule: only a true verdict matches, an unknown never does. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    void matches_is_a_true_verdict(String name, Map<String, Object> row, List<ViewFilter> when, Verdict expected) {
        assertThat(ProcessRuleEvaluator.matches(row, when)).isEqualTo(expected == Verdict.TRUE);
    }
}
