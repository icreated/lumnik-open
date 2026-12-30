package io.lumnik.hub.connector.mapping.writer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2831: a {@code real} or {@code double precision} reaches a {@code numeric} column with every digit its text has.
 * Bound as a Float or a Double, PostgreSQL casts it itself and keeps 6 or 15.
 */
class FloatingPointBindingTest {

    @ParameterizedTest
    @MethodSource
    void a_finite_floating_point_value_is_bound_as_its_decimal(Object value, String bound) {
        for (String column : new String[] {"NUMERIC", "NUMERIC(18,4)"}) {
            assertThat(DynamicTableWriter.bindable(value, column)).isEqualTo(new BigDecimal(bound));
        }
    }

    static Stream<Arguments> a_finite_floating_point_value_is_bound_as_its_decimal() {
        return Stream.of(
            Arguments.of(19999.99f, "19999.99"),
            Arguments.of(1234567.5f, "1234567.5"),
            Arguments.of(1.1f, "1.1"),
            Arguments.of(12345678901234.56d, "12345678901234.56"),
            Arguments.of(9007199254740991d, "9007199254740991"),
            Arguments.of(20000f, "20000"),
            Arguments.of(1.0E20d, "100000000000000000000"),
            Arguments.of(0f, "0"),
            Arguments.of(-0.1d, "-0.1"));
    }

    /** NUMERIC holds NaN and the infinities, a BigDecimal does not; a text column shows the driver's text, as it did. */
    @Test
    void any_other_value_or_column_is_left_as_it_is() {
        for (Object v : new Object[] {Double.NaN, Double.POSITIVE_INFINITY, Float.NaN, Float.NEGATIVE_INFINITY}) {
            assertThat(DynamicTableWriter.bindable(v, "NUMERIC")).isSameAs(v);
        }
        Object real = 19999.99f;
        assertThat(DynamicTableWriter.bindable(real, "TEXT")).isSameAs(real);
        assertThat(DynamicTableWriter.bindable(null, "NUMERIC")).isNull();
    }

    /**
     * A row landed rounded is written again when its source row is read again, only if its hash is another; every other
     * row keeps the hash it has, or the whole table would be written again.
     */
    @Test
    void only_a_value_that_was_rounded_changes_the_hash_of_a_keyed_row() {
        RowHasher hasher = new RowHasher();
        for (Object rounded : new Object[] {19999.99f, 1234567.5f, 12345678901234.56d, 9007199254740991d,
            Float.MIN_VALUE, Double.MIN_VALUE, -Float.MIN_VALUE, 2.5e-40f, 2.5e-310d}) {   // subnormal: few digits, and not theirs
            Map<String, Object> row = Map.of("k", 1L, "v", rounded);
            assertThat(hasher.hashOfKeyedRow(row)).as("%s", rounded).isNotEqualTo(hasher.hash(row));
        }
        for (Object exact : new Object[] {1.1f, 20000f, 0f, -0.0d, 1.5e-38f, 0.1d, 1.0E10d, 123456789012345d, Double.NaN, Float.NEGATIVE_INFINITY,
            new BigDecimal("12345678901234.5678"), "19999.99", 1234567890123456789L}) {
            Map<String, Object> row = Map.of("k", 1L, "v", exact);
            assertThat(hasher.hashOfKeyedRow(row)).as("%s", exact).isEqualTo(hasher.hash(row));
        }
    }
}
