package io.lumnik.hub.view;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #2177: the native companion of a filter is a necessary condition in the column's own type — never narrower than
 * today's expression, which keeps the last word. Whole numbers round the operand the way the operator needs; a date
 * or a naive timestamp is widened by a day, whatever the session's zone; numeric and text get none.
 */
class NativeFilterTest {

    private static final NativeFilter NONE = new NativeFilter.None();
    private static final NativeFilter NEVER = new NativeFilter.Never();

    private static NativeFilter.Compare cmp(String op, String type, String value) {
        return new NativeFilter.Compare(op, type, value);
    }

    static Stream<Arguments> cases() {
        return Stream.of(
                // whole numbers: the spec's table
                Arguments.of("bigint", "<=", "1000", cmp("<=", "bigint", "1000")),
                Arguments.of("integer", "<=", "1000.5", cmp("<=", "bigint", "1000")),
                Arguments.of("smallint", "<", "1000.5", cmp("<", "bigint", "1001")),
                Arguments.of("bigint", ">", "1000.5", cmp(">", "bigint", "1000")),
                Arguments.of("bigint", ">=", "1000.5", cmp(">=", "bigint", "1001")),
                Arguments.of("bigint", "<=", "-0.5", cmp("<=", "bigint", "-1")),
                Arguments.of("bigint", "=", "1000", cmp("=", "bigint", "1000")),
                Arguments.of("bigint", "=", "1000.5", NEVER),
                Arguments.of("bigint", "<=", "1e3", cmp("<=", "bigint", "1000")),
                Arguments.of("bigint", "<=", "1e30", NONE),
                Arguments.of("bigint", ">=", "1e30", NEVER),
                Arguments.of("bigint", "=", "100000000000000000000000000000", NEVER),
                Arguments.of("bigint", "<=", "-1e30", NEVER),
                Arguments.of("bigint", ">", "-1e30", NONE),
                Arguments.of("bigint", "=", "1e3", cmp("=", "bigint", "1000")),
                Arguments.of("bigint", "=", "1e-7", NEVER),
                Arguments.of("bigint", "=", "1e999", NONE),
                Arguments.of("bigint", "<=", "9223372036854775807.5", cmp("<=", "bigint", "9223372036854775807")),
                Arguments.of("bigint", ">", "9223372036854775807.5", cmp(">", "bigint", "9223372036854775807")),
                Arguments.of("int4", ">=", "-9223372036854775808.5", cmp(">=", "bigint", "-9223372036854775808")),
                // a date: the operand's UTC day, widened by one
                Arguments.of("date", "<=", "2026-07-01", cmp("<=", "date", "2026-07-02")),
                Arguments.of("date", "<", "2026-07-01", cmp("<=", "date", "2026-07-02")),
                Arguments.of("date", ">", "2026-07-01", cmp(">=", "date", "2026-06-30")),
                Arguments.of("date", ">=", "2026-07-01 10:00", cmp(">=", "date", "2026-06-30")),
                Arguments.of("date", "=", "2026-07-01", new NativeFilter.Between("date", "2026-06-30", "2026-07-02")),
                Arguments.of("date", "<=", "2026-07-01T23:30+02:00", cmp("<=", "date", "2026-07-02")),
                // a naive timestamp: the operand's UTC wall clock, widened by one day
                Arguments.of("timestamp without time zone", ">=", "2026-07-01 10:00", cmp(">=", "timestamp", "2026-06-30T10:00")),
                Arguments.of("timestamp(3) without time zone", "<", "2026-07-01 10:00", cmp("<", "timestamp", "2026-07-02T10:00")),
                Arguments.of("timestamp without time zone", "=", "2026-07-01 10:00",
                        new NativeFilter.Between("timestamp", "2026-06-30T10:00", "2026-07-02T10:00")),
                // an instant: exact, the operand as written
                Arguments.of("timestamp with time zone", "<", "2026-07-01 10:00+02", cmp("<", "timestamptz", "2026-07-01 10:00+02")),
                Arguments.of("timestamp with time zone", "=", "2026-07-01", cmp("=", "timestamptz", "2026-07-01")),
                Arguments.of("timestamptz", "<=", "2026-07-01", cmp("<=", "timestamptz", "2026-07-01")),
                // the years today's text shape reads: a widened bound past 0001-9999 is dropped, never written
            Arguments.of("date", "=", "9999-12-31", cmp(">=", "date", "9999-12-30")),
            Arguments.of("date", "<=", "9999-12-31", NONE),
            Arguments.of("date", ">=", "0001-01-01", NONE),
            Arguments.of("date", "=", "0001-01-01", cmp("<=", "date", "0001-01-02")),
            Arguments.of("date", "<", "0001-01-01T00:00+05:00", cmp("<=", "date", "0001-01-01")),
            Arguments.of("date", ">", "9999-12-31T23:00-05:00", cmp(">=", "date", "9999-12-31")),
            Arguments.of("timestamp without time zone", "<=", "9999-12-31 10:00", NONE),
            // the exact live type: a precision is read through, an array or a domain is none of them
            Arguments.of("timestamp(3) with time zone", "<", "2026-07-01 10:00+02", cmp("<", "timestamptz", "2026-07-01 10:00+02")),
            Arguments.of("timestamp with time zone[]", "=", "2026-07-01", NONE),
            Arguments.of("timestamp without time zone[]", "=", "2026-07-01", NONE),
            Arguments.of("timestamp_raw", "=", "2026-07-01", NONE),
            Arguments.of("bigint[]", "=", "12", NONE),
            // none: numeric (not LEAKPROOF), float, text, unknown, a mismatched operand, ~
                Arguments.of("numeric(12,4)", "<=", "1000", NONE),
                Arguments.of("numeric", "=", "2.5", NONE),
                Arguments.of("double precision", "<=", "1000", NONE),
                Arguments.of("text", "<=", "1000", NONE),
                Arguments.of("boolean", "=", "true", NONE),
                Arguments.of(null, "<=", "1000", NONE),
                Arguments.of("date", "<=", "1000", NONE),
                Arguments.of("bigint", "<=", "2026-07-01", NONE),
                Arguments.of("bigint", "~", "100", NONE));
    }

    @ParameterizedTest(name = "[{index}] {0} {1} {2} -> {3}")
    @MethodSource("cases")
    void the_native_companion_is_a_necessary_condition_in_the_columns_own_type(String liveType, String op, String value,
                                                                                                                                                        NativeFilter expected) {
        assertThat(NativeFilter.of(new ViewFilter("c", op, value, null), liveType)).isEqualTo(expected);
    }
}
