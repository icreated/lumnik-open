package io.lumnik.hub.metric;

import java.util.Map;
import java.util.Set;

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

    private static void strict(String formula, String declared, Map<String, String> units, Set<String> unitless) {
        MetricUnits.checkStrict(MetricExprParser.parse(formula, true), declared, units, unitless, "formulas.x");
    }

    @Test
    void strictRefusesAnUnknownOperandUnderPlusOrMinus() {
        assertThatThrownBy(() -> strict("encaisse + credit_limit", "EUR", Map.of("encaisse", "EUR"), Set.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith(
                "formulas.x.formula: '+' needs operands of a known unit: credit_limit has none declared");
    }

    /**
     * The refusal names what has no known unit: a product, a quotient (with the shape that has one), or the reference
     * inside a negation or a call, never « a quotient » for all of them.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "ca * 1.2 - avoirs | '-' needs operands of a known unit: a product has none",
        "encaisse / ca - 1 | '-' needs operands of a known unit: a quotient has none; put the difference first, then "
            + "divide: (a - b) / b",
        "-plafond + ca | '+' needs operands of a known unit: plafond has none declared",
        "round(plafond, 0) + ca | '+' needs operands of a known unit: plafond has none declared",
        "ca - abs(plafond) | '-' needs operands of a known unit: plafond has none declared",
        "-(ca * 2) + avoirs | '+' needs operands of a known unit: a product has none",
    })
    void strictNamesWhatHasNoKnownUnit(String formula, String message) {
        assertThatThrownBy(() -> strict(formula, "EUR", Map.of("encaisse", "EUR", "ca", "EUR", "avoirs", "EUR"), Set.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("formulas.x.formula: " + message);
    }

    @Test
    void strictAcceptsAQuotientAsWritten() {
        strict("round(encaisse / (ca - avoirs) * 100, 1)", "%",
            Map.of("encaisse", "EUR", "ca", "EUR", "avoirs", "EUR"), Set.of());
    }

    @Test
    void strictRefusesTwoUnits() {
        assertThatThrownBy(() -> strict("ca - kg", "EUR", Map.of("ca", "EUR", "kg", "kg"), Set.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("needs one unit on every side");
    }

    /** Not declarable in #2300, with or without a unit: the refusal says so, and what is declarable instead. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"a - b | commandes", "a + b | EUR", "a | n", "round(a) + 1 | n"})
    void strictRefusesAFormulaOverCountsAlone(String formula, String unit) {
        assertThatThrownBy(() -> strict(formula, unit, Map.of(), Set.of("a", "b")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("formulas.x.formula: a formula over counts alone has no unit and cannot be declared yet; "
                + "a rate can: write it as a / b * 100 with unit %");
    }

    @Test
    void strictRefusesACountBesideAnAmount() {
        assertThatThrownBy(() -> strict("a + ca", "EUR", Map.of("ca", "EUR"), Set.of("a")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("needs one unit on every side");
    }

    @Test
    void strictAcceptsARatioOfCounts() {
        strict("a / b * 100", "%", Map.of(), Set.of("a", "b"));
    }

    @Test
    void strictLiteralFitsAny() {
        strict("ca - 100", "EUR", Map.of("ca", "EUR"), Set.of());
        assertThatThrownBy(() -> strict("ca - 100", "kg", Map.of("ca", "EUR"), Set.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("formulas.x.unit: the unit is kg, but the formula comes out in EUR");
    }
}
