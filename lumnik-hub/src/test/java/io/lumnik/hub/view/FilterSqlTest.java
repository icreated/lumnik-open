package io.lumnik.hub.view;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The bound form is the SQL a View filter has always rendered; the inlined form is the same shape with the value written in. */
class FilterSqlTest {

    private static String guard(String col, String shape, String cast, String op, String operand) {
        return "CASE WHEN " + col + "::text ~ '" + shape + "' THEN (" + col + "::text)::" + cast + " " + op
            + " " + operand + "::" + cast + " ELSE false END";
    }

    static Stream<Arguments> boundCases() {
        String num = ViewFilter.NUMERIC_SHAPE;
        String tmp = ViewFilter.TEMPORAL_SHAPE;
        return Stream.of(
            Arguments.of("~", "v", "text", "\"c\"::text ILIKE ? ESCAPE '\\'"),
            Arguments.of("~", "v", "numeric", "\"c\"::text ILIKE ? ESCAPE '\\'"),
            // #2867: the blanks a CHAR column adds do not count; the range is what the column's index serves.
            Arguments.of("=", "v", "text", "(rtrim(\"c\") = ? AND \"c\" BETWEEN ? AND ?)"),
            Arguments.of("=", "v", "integer", "\"c\"::text = ?"),
            Arguments.of("=", "12", "numeric", "\"c\"::numeric = ?::numeric"),
            Arguments.of("=", "0.5", "double precision", "\"c\" = ?::float8"),
            // #2867: as JavaScript writes a small number; one no double holds stays a text, and fails no cast.
            Arguments.of("=", "1e-7", "numeric", "\"c\"::numeric = ?::numeric"),
            Arguments.of("=", "1e-7", "double precision", "\"c\" = ?::float8"),
            Arguments.of("=", "1e999", "double precision", "\"c\"::text = ?"),
            Arguments.of("=", "2026-08-01", "date",
                "((CASE WHEN \"c\" > DATE '294276-12-31' THEN DATE '294276-12-31' ELSE \"c\" END)::timestamptz = ?::timestamptz) AND \"c\" BETWEEN ?::date AND ?::date"),
            Arguments.of("=", "2026-08-01", "timestamptz",
                "(\"c\"::timestamptz = ?::timestamptz) AND \"c\" = ?::timestamptz"),
            Arguments.of(">", "12", "text", guard("\"c\"", num, "numeric", ">", "?")),
            Arguments.of(">", "12", "numeric", guard("\"c\"", num, "numeric", ">", "?")),
            Arguments.of("<=", "0.5", "double precision", "\"c\" <= ?::float8"),
            Arguments.of("<=", "2026-08-01", "date",
                "((CASE WHEN \"c\" > DATE '294276-12-31' THEN DATE '294276-12-31' ELSE \"c\" END)::timestamptz <= ?::timestamptz) AND \"c\" <= ?::date"),
            Arguments.of("<=", "2026-08-01", "timestamptz",
                "(\"c\"::timestamptz <= ?::timestamptz) AND \"c\" <= ?::timestamptz"),
            // #2177: a whole number gets its native companion in bigint; a value it can never hold is FALSE.
            Arguments.of("<=", "1000.5", "bigint",
                "(" + guard("\"c\"", num, "numeric", "<=", "?") + ") AND \"c\" <= ?::bigint"),
            Arguments.of("=", "12", "integer", "(\"c\"::numeric = ?::numeric) AND \"c\" = ?::bigint"),
            Arguments.of("=", "12.5", "integer", "FALSE"),
            Arguments.of("<=", "2026-08-01", "text", guard("\"c\"", tmp, "timestamptz", "<=", "?")));
    }

    @ParameterizedTest(name = "{0} {1} ({2})")
    @MethodSource("boundCases")
    void boundIsTodaysSql(String op, String value, String pgType, String expected) {
        assertThat(FilterSql.bound(new ViewFilter("c", op, value), pgType).sql()).isEqualTo(expected);
    }

    @Test void boundValuesAreThePatternForContainsAndTheValueOtherwise() {
        assertThat(FilterSql.bound(new ViewFilter("c", "~", "a_b"), "text").values()).containsExactly("%a\\_b%");
        assertThat(FilterSql.bound(new ViewFilter("c", "=", "a_b"), "text").values()).containsExactly("a_b", "a_b", "a_b0");
    }

    /** #2177: today's value, then the native companion's, in placeholder order; none at all when the fragment is FALSE. */
    @Test void boundValuesFollowThePlaceholders() {
        assertThat(FilterSql.bound(new ViewFilter("c", "<=", "1000.5"), "bigint").values()).containsExactly("1000.5", "1000");
        assertThat(FilterSql.bound(new ViewFilter("c", "=", "2026-07-01"), "date").values())
            .containsExactly("2026-07-01", "2026-06-30", "2026-07-02");
        assertThat(FilterSql.bound(new ViewFilter("c", "=", "12.5"), "integer").values()).isEmpty();
        assertThat(FilterSql.bound(new ViewFilter("c", "<=", "1000"), "numeric").values()).containsExactly("1000");
    }

    /** #2177: the card's type picks today's expression, the live one the companion — a stale bigint card over numeric gets none. */
    @Test void theCompanionFollowsTheLiveType() {
        ViewFilter f = new ViewFilter("c", "=", "2.5");
        assertThat(FilterSql.bound(f, "bigint", "numeric").sql()).isEqualTo("\"c\"::numeric = ?::numeric");
        assertThat(FilterSql.bound(f, "bigint", "numeric").values()).containsExactly("2.5");
        assertThat(FilterSql.bound(f, "bigint", null).sql()).isEqualTo("\"c\"::numeric = ?::numeric");
    }

    /** #2867: the card can be older than the table. A column that is a date no more keeps the guard its text needs. */
    @Test void aDateIsComparedNativelyOnlyWhileTheColumnIsOne() {
        ViewFilter f = new ViewFilter("c", ">", "2026-07-01");
        String guarded = guard("\"c\"", ViewFilter.TEMPORAL_SHAPE, "timestamptz", ">", "?");
        assertThat(FilterSql.bound(f, "date", "text").sql()).isEqualTo(guarded);
        assertThat(FilterSql.bound(f, "date", null).sql()).isEqualTo(guarded);
        assertThat(FilterSql.bound(f, "text", "date").sql()).startsWith("(" + guarded);
        assertThat(FilterSql.bound(new ViewFilter("c", "=", "12"), "text", "integer").sql()).startsWith("(\"c\"::text = ?)");
    }

    static Stream<Arguments> everyTypedFilter() {
        String[] types = {"smallint", "integer", "bigint", "numeric", "date", "timestamp without time zone",
            "timestamp with time zone", "timestamptz", "text"};
        String[] ops = {"=", "<", "<=", ">", ">="};
        String[] values = {"0", "2.5", "-0.5", "1e3", "1e30", "-1e30", "9223372036854775807.5", "2026-07-01",
            "2026-07-01 10:00", "2026-07-01T23:30+02:00"};
        Stream.Builder<Arguments> out = Stream.builder();
        for (String t : types) for (String op : ops) for (String v : values) out.add(Arguments.of(t, op, v));
        return out.build();
    }

    /** #2177: as many placeholders as values, and every companion's placeholder cast to the column's own type. */
    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("everyTypedFilter")
    void placeholdersMatchValues(String type, String op, String value) {
        ViewFilter f;
        try {
            f = new ViewFilter("c", op, value);
        } catch (IllegalArgumentException refused) {
            return;   // the parser refuses it: no SQL is ever rendered for it
        }
        String sql = FilterSql.bound(f, type).sql();
        String outsideLiterals = sql.replaceAll("'(?:[^']|'')*'", "''");
        assertThat(outsideLiterals.chars().filter(ch -> ch == '?').count()).isEqualTo(FilterSql.bound(f, type).values().size());
        int and = sql.lastIndexOf(") AND ");
        if (and >= 0) {
            assertThat(sql.substring(and).replaceAll("\\?::(bigint|date|timestamp|timestamptz)\\b", "")).doesNotContain("?");
        }
    }

    @Test void inlinedCarriesTheLiteral() {
        assertThat(FilterSql.inlined(new ViewFilter("status", "~", "cours"), "text"))
            .isEqualTo("\"status\"::text ILIKE '%cours%'::varchar ESCAPE '\\'");
        assertThat(FilterSql.inlined(new ViewFilter("c", "=", "v"), "text")).isEqualTo(
            "(rtrim(\"c\") = 'v'::varchar AND \"c\" BETWEEN 'v'::varchar AND 'v0'::varchar)");
        assertThat(FilterSql.inlined(new ViewFilter("c", "=", "12"), "numeric")).isEqualTo("\"c\"::numeric = '12'::numeric");
        assertThat(FilterSql.inlined(new ViewFilter("c", "=", "0.5"), "double precision")).isEqualTo("\"c\" = '0.5'::float8");
    }

    @Test void inlinedEscapesPatternCharacters() {
        assertThat(FilterSql.inlined(new ViewFilter("name", "~", "50%_x\\'y"), "text"))
            .contains("'%50\\%\\_x\\\\''y%'::varchar");
    }

    /** The shapes are regexes holding a {@code ?}: only the operand is replaced, never a {@code ?} of the text. */
    @Test void inlinedLeavesTheShapeRegexAlone() {
        assertThat(ViewFilter.NUMERIC_SHAPE).contains("?");
        assertThat(FilterSql.inlined(new ViewFilter("amount", ">", "12"), "text"))
            .isEqualTo(guard("\"amount\"", ViewFilter.NUMERIC_SHAPE, "numeric", ">", "'12'"));
    }

    @Test
    void pinForInlining_needsATransaction() {
        Connection autoCommit = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                if ("getAutoCommit".equals(method.getName())) return true;
                throw new AssertionError("nothing may run before the refusal: " + method.getName());
            });
        assertThatThrownBy(() -> FilterSql.pinForInlining(autoCommit))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("reader pins need a transaction: SET LOCAL would not hold");
    }
}
