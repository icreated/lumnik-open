package io.lumnik.hub.metric;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricUnitsTest {

    /** open_amount and paid are EUR, weight is kg; open_orders is a count and has no unit. */
    private static final Map<String, String> UNITS = Map.of("open_amount", "EUR", "paid", "EUR", "weight", "kg");

    /** The formula of measure {@code f}, declared in {@code unit}. */
    private static void check(String formula, String unit) {
        MetricUnits.checkDeclared(MetricExprParser.parse(formula, true), unit, UNITS, "f");
    }

    /** It comes out in {@code unit}: that unit is accepted, any other refused naming it. */
    private static void comesOutIn(String formula, String unit) {
        check(formula, unit);
        assertThatThrownBy(() -> check(formula, "other")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("f.unit: the unit is other, but ").hasMessageContaining(unit);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "open_amount | EUR",
        "-open_amount | EUR",
        "abs(open_amount) | EUR",
        "round(open_amount) | EUR",
        "round(open_amount, 2) | EUR",
        "open_amount + paid | EUR",
        "open_amount - paid - 1 | EUR",
        "open_amount + 1 | EUR",
        "coalesce(open_amount, 0) | EUR",
        "least(paid, open_amount, 5) | EUR",
        "greatest(0, paid) | EUR",
    })
    void keepsTheUnit(String formula, String unit) {
        comesOutIn(formula, unit);
    }

    @Test
    void referenceKeepsUnit() {
        comesOutIn("weight", "kg");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "open_amount * 2",
        "open_amount / open_orders",
        "(open_amount * 2) + paid",
        "open_orders",
        "open_orders + 1",
        "1 + 2",
    })
    void timesDivideAreUnknown(String formula) {
        // no known unit: whatever is declared is taken as written
        check(formula, "EUR");
        check(formula, "anything");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "open_amount + open_orders | open_amount (EUR) | open_orders (no unit)",
        "open_orders - open_amount | open_orders (no unit) | open_amount (EUR)",
        "open_amount + weight | open_amount (EUR) | weight (kg)",
        "coalesce(open_amount, weight) | open_amount (EUR) | weight (kg)",
        "least(0, paid, open_orders) | paid (EUR) | open_orders (no unit)",
        "round(open_amount - weight) | open_amount (EUR) | weight (kg)",
    })
    void plusNeedsSameUnit(String formula, String left, String right) {
        assertThatThrownBy(() -> check(formula, "EUR")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("f.formula: ").hasMessageContaining(left).hasMessageContaining(right);
    }

    @Test
    void aMismatchUnderAProductIsStillRefused() {
        assertThatThrownBy(() -> check("(open_amount + weight) * 2", "EUR")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("f.formula: ");
    }

    @Test
    void declaredMustMatchPropagated() {
        MetricExpr e = MetricExprParser.parse("open_amount", true);
        assertThatThrownBy(() -> MetricUnits.checkDeclared(e, "kg", UNITS, "f"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("open_amount is EUR");
        MetricUnits.checkDeclared(e, "EUR", UNITS, "f");
    }

    @Test
    void declaredIsTakenAsWrittenWhenUnknown() {
        check("open_amount / open_orders", "EUR");
        check("open_orders + 1", "orders");
    }

    @Test
    void declaredIsCaseSensitive() {
        assertThatThrownBy(() -> check("paid + 1", "eur"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("EUR");
    }
}
