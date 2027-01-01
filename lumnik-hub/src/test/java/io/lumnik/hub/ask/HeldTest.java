package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** #2958: the type PostgreSQL gives a value, each one read from its {@code pg_typeof}; empty when the hub does not tell it. */
class HeldTest {

    @ParameterizedTest
    @CsvSource({
        "round, integer, double precision", "round, numeric, numeric", "round, numeric integer, numeric", "ceil, bigint, double precision",
        "abs, integer, integer", "abs, unknown, double precision", "sign, unknown, double precision",
        "sum, integer, bigint", "sum, bigint, numeric", "sum, real, real", "avg, integer, numeric", "avg, real, double precision", "avg, interval, interval",
        "extract, timestamp, numeric", "date_part, timestamp, double precision", "count, text, bigint",
        "nullif, date timestamptz, date", "nullif, timestamp timestamptz, timestamp", "nullif, integer bigint, integer", "nullif, integer real, double precision",
        "nullif, integer numeric, numeric", "nullif, numeric real, double precision", "nullif, unknown integer, integer", "nullif, date unknown, date", "nullif, real float8, real",
        "coalesce, date timestamp, timestamp", "coalesce, timestamp unknown timestamptz, timestamptz", "coalesce, numeric real, real", "greatest, integer numeric, numeric", "coalesce, date integer, ",
        "lag, integer integer float8, double precision", "lag, date integer, date", "max, timestamptz, timestamptz",
        "sqrt, integer, double precision", "sqrt, numeric, numeric", "sqrt, unknown, double precision", "div, integer integer, numeric", "power, integer integer, double precision",
        "power, numeric integer, numeric", "power, numeric real, double precision", "width_bucket, numeric integer integer integer, integer",
        "date_bin, interval date timestamp, timestamp", "date_bin, interval timestamp timestamptz, timestamptz", "date_bin, interval date date, timestamptz",
        "lower, text, text", "upper, unknown, text", "lower, tstzrange, ", "length, text, integer", "length, lseg, ", "random, integer integer, integer", "random, numeric numeric, numeric",
        "coalesce, text char, ", "coalesce, varchar text, varchar", "to_timestamp, float8, timestamptz", "make_date, integer integer integer, date", "a_function_nobody_told_of, integer, "})
    void aCallGivesWhatPostgresSaysItDoes(String function, String arguments, String type) {
        List<Held> held = Arrays.stream(arguments.split(" ")).map(Held::type).map(Held::of).toList();
        assertThat(Held.of(function, held).type()).isEqualTo(type == null ? null : Held.type(type));
    }

    @ParameterizedTest
    @CsvSource({
        "integer, +, bigint, bigint", "integer, /, numeric, numeric", "numeric, *, real, double precision", "real, +, real, real", "integer, -, real, double precision",
        "unknown, +, float8, double precision", "numeric, +, unknown, numeric",
        "date, +, integer, date", "integer, +, date, date", "date, -, date, integer", "date, -, timestamp, interval", "timestamptz, -, timestamptz, interval",
        "date, +, interval, timestamp", "interval, +, timestamptz, timestamptz", "timestamp, -, interval, timestamp", "integer, *, interval, interval",
        "date, -, unknown, integer", "unknown, -, date, integer", "timestamp, -, unknown, interval", "date, +, unknown, ", "timestamp, +, unknown, timestamp",
        "date, +, time, timestamp", "time, +, date, timestamp", "date, -, time, timestamp", "date, +, timetz, timestamptz", "timestamp, +, time, timestamp", "timestamptz, -, time, timestamptz", "time, -, time, interval", "time, +, interval, time",
        "integer, -, date, ", "text, +, integer, "})
    void aSignGivesWhatPostgresSaysItDoes(String left, String sign, String right, String type) {
        assertThat(Held.of(Held.type(left)).with(sign, Held.of(Held.type(right)), "").type()).isEqualTo(type == null ? null : Held.type(type));
    }
}
