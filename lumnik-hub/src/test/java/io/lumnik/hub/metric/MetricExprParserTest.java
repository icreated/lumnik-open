package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricExprParserTest {

    private static MetricExpr col(String n) { return new Column(n); }

    @Test
    void parsesPrecedence() {
        assertThat(MetricExprParser.parse("a + b * c", false)).isEqualTo(
            new Binary('+', col("a"), new Binary('*', col("b"), col("c"))));
    }

    @Test
    void isLeftAssociativeAndParenthesised() {
        assertThat(MetricExprParser.parse("(a - b) - c", false)).isEqualTo(
            new Binary('-', new Binary('-', col("a"), col("b")), col("c")));
        assertThat(MetricExprParser.parse("a - b - c", false)).isEqualTo(
            new Binary('-', new Binary('-', col("a"), col("b")), col("c")));
    }

    @Test
    void identifiersAreMeasureRefsInAFormulaAndKeepTheirCase() {
        assertThat(MetricExprParser.parse("Open_Amount / n", true)).isEqualTo(
            new Binary('/', new MeasureRef("Open_Amount"), new MeasureRef("n")));
    }

    @Test
    void parsesUnaryLiteralsAndCalls() {
        assertThat(MetricExprParser.parse("-a", false)).isEqualTo(new Neg(col("a")));
        assertThat(MetricExprParser.parse("round(a / 3, 2)", false)).isEqualTo(
            new Call("round", List.of(new Binary('/', col("a"), new Literal(new BigDecimal("3"))),
                new Literal(new BigDecimal("2")))));
        assertThat(MetricExprParser.parse("1.50", false)).isEqualTo(new Literal(new BigDecimal("1.50")));
        assertThat(MetricExprParser.parse("coalesce(a, 0)", false)).isInstanceOf(Call.class);
    }

    @Test
    void refusesUnknownFunction() {
        assertThatThrownBy(() -> MetricExprParser.parse("sqrt(x)", false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("sqrt")
            .hasMessageContaining("round").hasMessageContaining("abs").hasMessageContaining("coalesce")
            .hasMessageContaining("least").hasMessageContaining("greatest");
    }

    @ParameterizedTest
    @ValueSource(strings = {"round(a, 2, 3)", "round()", "abs(a, b)", "abs()", "coalesce(a)",
        "least(a,b,c,d,e)", "greatest(a)"})
    void refusesArity(String text) {
        assertThatThrownBy(() -> MetricExprParser.parse(text, false))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("argument");
    }

    @ParameterizedTest
    @ValueSource(strings = {"round(a, b)", "round(a, 11)", "round(a, -1)", "round(a, 1.5)", "round(a, 2.0)",
        "round(a, 4294967296)"})
    void roundSecondArgumentIsAnIntegerLiteral0to10(String text) {
        assertThatThrownBy(() -> MetricExprParser.parse(text, false))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("round");
    }

    @Test
    void acceptsRoundDigitsFromZeroToTen() {
        assertThat(MetricExprParser.parse("round(a, 0)", false)).isInstanceOf(Call.class);
        assertThat(MetricExprParser.parse("round(a, 10)", false)).isInstanceOf(Call.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e5", "1E5", "2e-3"})
    void refusesExponent(String text) {
        assertThatThrownBy(() -> MetricExprParser.parse(text, false))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exponent");
    }

    @Test
    void refusesLongLiteralWithoutEchoingIt() {
        String digits = "1".repeat(31);
        assertThatThrownBy(() -> MetricExprParser.parse(digits, false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("number literal")
            .hasMessageNotContaining(digits);
        assertThat(MetricExprParser.parse("1".repeat(30), false)).isInstanceOf(Literal.class);
    }

    @Test
    void refusesTooLong() {
        String text = "a + ".repeat(50) + "a"; // 204 characters
        assertThatThrownBy(() -> MetricExprParser.parse(text, false))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("200");
        assertThat(MetricExprParser.parse("a" + " + a".repeat(49), false)).isNotNull(); // 197
    }

    @Test
    void refusesTooDeep() {
        assertThatThrownBy(() -> MetricExprParser.parse("(".repeat(9) + "a" + ")".repeat(9), false))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deep");
        assertThat(MetricExprParser.parse("(".repeat(8) + "a" + ")".repeat(8), false)).isEqualTo(col("a"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "a); DROP TABLE x; -- | unexpected", "$$ | unexpected", "/* */ | unexpected", "E'x' | unexpected",
        "'x' | unexpected", "(SELECT 1) | unexpected", "pg_sleep(1) | unexpected", "a::text | unexpected",
        "a.b | unexpected", "\"a\" | unexpected", "a b | unexpected", "a + | unexpected", "(a | unexpected",
        "a) | unexpected", "a,b | unexpected", "`` | empty", "`   ` | empty", "1. | unexpected", ".5 | unexpected",
        "a @ b | unexpected"})
    void refusesInjectionTokens(String text, String fragment) {
        assertThatThrownBy(() -> MetricExprParser.parse(text, false))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(fragment);
    }

    @Test
    void refusesNull() {
        assertThatThrownBy(() -> MetricExprParser.parse(null, false))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
