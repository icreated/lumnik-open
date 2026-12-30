package io.lumnik.hub.ask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #1982: a count of 0 is a zero-row result told another way — the aggregates found nothing to read. */
class ZeroRowGuardTest {

    private static List<Map<String, Object>> row(Object... values) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i++) row.put("c" + i, values[i]);
        return List.of(row);
    }

    private static boolean nothing(String sql, Object... values) {
        return ZeroRowGuard.foundNothing(sql, row(values));
    }

    @Test
    void aCountOfZeroFoundNothing() {
        assertThat(nothing("SELECT COUNT(*) FROM connector.v_customer WHERE city = 'Clermont-Ferrand' LIMIT 500", 0L)).isTrue();
        assertThat(nothing("SELECT count(DISTINCT city) AS n FROM connector.v_customer", 0L)).isTrue();
        assertThat(nothing("SELECT COUNT(*) total FROM connector.v_customer", 0)).isTrue();
    }

    @Test
    void aCountWhoseCentreMatchedNoRowFoundNothing() {
        assertThat(nothing("SELECT COUNT(*) FROM \"connector\".\"v_customer_a\" WHERE connector.distance_m(\"latitude\", "
            + "\"longitude\", (SELECT \"latitude\" FROM \"connector\".\"v_depot_a\" WHERE \"depot\" = 'Clermont-Ferrand'), "
            + "(SELECT \"longitude\" FROM \"connector\".\"v_depot_a\" WHERE \"depot\" = 'Clermont-Ferrand')) <= 50000 LIMIT 500",
            0L)).isTrue();
        assertThat(nothing("SELECT COUNT(*) FROM \"connector\".\"v_customer_a\" c JOIN \"connector\".\"v_depot_a\" d "
            + "ON d.city = 'Lyon' WHERE connector.distance_m(c.latitude, c.longitude, d.latitude, d.longitude) <= 20000",
            0L)).isTrue();
    }

    @Test
    void anAggregateOverNoRowIsNullAndFoundNothing() {
        assertThat(nothing("SELECT SUM(amount) FROM connector.v_order WHERE supplier = 'SUP-009'", (Object) null)).isTrue();
        assertThat(nothing("SELECT COUNT(*), SUM(amount) AS total FROM connector.v_order WHERE supplier = 'SUP-009'",
            0L, null)).isTrue();
        assertThat(nothing("SELECT max(ordered_on) FROM connector.v_order WHERE supplier = 'SUP-009'", (Object) null)).isTrue();
    }

    /** The outer query still returns its one row: grouping inside a sub-select does not change that. */
    @Test
    void aGroupingInsideASubSelectIsRead() {
        assertThat(nothing("SELECT COUNT(*) FROM connector.v_order WHERE customer IN "
            + "(SELECT customer FROM connector.v_order GROUP BY customer HAVING COUNT(*) > 3)", 0L)).isTrue();
        assertThat(nothing("SELECT COUNT(*) FROM (SELECT city FROM connector.v_customer UNION "
            + "SELECT city FROM connector.v_depot) s WHERE city = 'Nope'", 0L)).isTrue();
    }

    @Test
    void aFromInsideAnAggregateDoesNotEndTheSelectList() {
        assertThat(nothing("SELECT max(extract(year FROM ordered_on)) FROM connector.v_order WHERE supplier = 'SUP-009'",
            (Object) null)).isTrue();
    }

    @Test
    void aCountThatFoundSomethingIsAFigure() {
        assertThat(nothing("SELECT COUNT(*) FROM connector.v_customer", 5L)).isFalse();
        assertThat(nothing("SELECT COUNT(*), SUM(amount) FROM connector.v_order", 3L, null))
            .as("three rows whose amounts are all empty: the count is a figure").isFalse();
    }

    @Test
    void aTotalOrAMinimumOfZeroIsAFigure() {
        assertThat(nothing("SELECT SUM(amount) FROM connector.v_order", BigDecimal.ZERO)).isFalse();
        assertThat(nothing("SELECT MIN(stock) FROM connector.v_product", 0)).isFalse();
        assertThat(nothing("SELECT avg(stock) FROM connector.v_product", new BigDecimal("0.000"))).isFalse();
    }

    @Test
    void aZeroThatIsNotAnUngroupedAggregateIsAFigure() {
        assertThat(nothing("SELECT stock FROM connector.v_product WHERE code = 'P-1'", 0)).as("a lookup").isFalse();
        assertThat(nothing("SELECT COUNT(*) FROM connector.v_customer GROUP BY city", 0L)).as("grouped").isFalse();
        assertThat(nothing("SELECT COUNT(*) FILTER (WHERE a) - COUNT(*) FILTER (WHERE b) FROM connector.v_customer", 0L))
            .as("a difference of 0").isFalse();
        assertThat(nothing("SELECT (SELECT stock FROM connector.v_product WHERE code = 'P-1')", 0)).as("a lookup").isFalse();
    }

    @Test
    void zeroRowsOrSeveralRowsAreNotThisCase() {
        assertThat(ZeroRowGuard.foundNothing("SELECT COUNT(*) FROM connector.v_customer", List.of())).isFalse();
        Map<String, Object> zero = row(0L).get(0);
        assertThat(ZeroRowGuard.foundNothing("SELECT COUNT(*) FROM connector.v_customer", List.of(zero, zero))).isFalse();
        assertThat(ZeroRowGuard.foundNothing(null, row(0L))).isFalse();
    }

    /** #2842: « Avons-nous un client nommé Etancheite Krakow 1004 ? » answered a flat « Non »: the name has its accents. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT CASE WHEN COUNT(*) > 0 THEN 'Oui' ELSE 'Non' END AS result FROM connector.v_customer WHERE name = 'X'",
        "SELECT CASE WHEN COUNT(*) >= 1 THEN 'Yes, we do' ELSE 'Non, aucun' END FROM connector.v_customer WHERE name = 'X'",
        "SELECT CASE WHEN EXISTS (SELECT 1 FROM connector.v_customer WHERE stock = 0) THEN 'Oui' ELSE 'Non' END",
        "SELECT CASE WHEN (SELECT COUNT(*) FROM connector.v_customer WHERE name = 'X') <> 0 THEN 'Oui' ELSE 'Non' END",
        "SELECT CASE WHEN EXISTS (SELECT 1 FROM connector.v_order WHERE shipped = 'Non') THEN 'Oui' ELSE 'Non' END",
        "SELECT CASE WHEN COUNT(CASE WHEN status = 'LATE' THEN 1 END) > 0 THEN 'Oui' ELSE 'Non' END FROM connector.v_order",
        "SELECT (CASE WHEN COUNT(*) > 0 THEN 'Oui' ELSE 'Non' END) AS result FROM connector.v_customer WHERE name = 'X'",
        "SELECT CASE WHEN COUNT(*) > 0 THEN 'Oui' ELSE 'Non' END::text FROM connector.v_customer WHERE name = 'X'",
        "SELECT (CASE WHEN COUNT(*) > 0 THEN 'Oui'::text ELSE 'Non'::text END)::text AS r FROM connector.v_customer",
        "SELECT CAST(CASE WHEN COUNT(*) > 0 THEN 'Oui' ELSE 'Non' END AS text) AS r FROM connector.v_customer",
        "SELECT CASE WHEN COUNT(*) > 0 THEN 'Oui' ELSE 'Non' END::text result FROM connector.v_customer",
        "SELECT CASE WHEN COUNT(*) > 0 THEN 'Oui' ELSE ('Non') END result FROM connector.v_customer",
        "SELECT CASE WHEN ((COUNT(*)) > 0) THEN 'Oui' ELSE 'Non' END \"Réponse\" FROM connector.v_customer"})
    void aNoWrittenByTheQueryFoundNothing(String sql) {
        assertThat(nothing(sql, sql.contains("aucun") ? "Non, aucun" : "Non")).isTrue();
        assertThat(nothing(sql, "Oui")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT EXISTS (SELECT 1 FROM connector.v_customer WHERE name = 'X') AS found",
        "SELECT COUNT(*) > 0 FROM connector.v_customer WHERE name = 'X'",
        "SELECT CASE WHEN COUNT(*) > 0 THEN true ELSE false END FROM connector.v_customer WHERE name = 'X'",
        "SELECT (COUNT(*) FILTER (WHERE status = 'LATE')) > 0 AS late FROM connector.v_order"})
    void aFalseFoundNothing(String sql) {
        assertThat(nothing(sql, false)).isTrue();
        assertThat(nothing(sql, true)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT COALESCE(SUM(amount), 0) FROM connector.v_order WHERE supplier = 'SUP-009'",
        "SELECT COUNT(*)::int FROM connector.v_customer",
        "SELECT COUNT(*) FILTER (WHERE status = 'LATE') FROM connector.v_order",
        "SELECT SUM(CASE WHEN status = 'LATE' THEN 1 ELSE 0 END) FROM connector.v_order",
        "SELECT (SELECT COUNT(*) FROM connector.v_customer)",
        "SELECT ROUND(COALESCE(SUM(amount_cents), 0) / 100.0, 2) FROM connector.v_invoice WHERE customer = 'X'",
        "WITH late AS (SELECT * FROM connector.v_order WHERE status = 'LATE') SELECT COUNT(*) FROM late"})
    void aWrappedCountOfZeroFoundNothing(String sql) {
        assertThat(nothing(sql, 0L)).isTrue();
        assertThat(nothing(sql, (Object) null)).isTrue();
        assertThat(nothing(sql, 3L)).isFalse();
    }

    /** « Le solde total est-il positif ? »: a figure of the rows compared with 0 says something of them, not that none is there. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(balance) > 0 FROM connector.v_account",
        "SELECT AVG(margin) > 0 FROM connector.v_order",
        "SELECT MIN(stock) >= 1 FROM connector.v_product",
        "SELECT MAX(delay) <> 0 FROM connector.v_order",
        "SELECT SUM(amount) FILTER (WHERE paid) > 0 FROM connector.v_invoice",
        "SELECT COALESCE(SUM(balance), 0) > 0 FROM connector.v_account",
        "SELECT ROUND(SUM(balance), 2) > 0 FROM connector.v_account",
        "SELECT (SELECT SUM(balance) FROM connector.v_account) > 0",
        "SELECT SUM(CASE WHEN kind = 'credit' THEN amount ELSE -amount END) > 0 FROM connector.v_entry",
        "SELECT SUM(CASE WHEN paid THEN 1 ELSE 0 END * balance) > 0 FROM connector.v_account",
        "SELECT SUM(CASE WHEN way = 'in' THEN 1 ELSE 0 END - CASE WHEN way = 'out' THEN 1 ELSE 0 END) > 0 FROM connector.v_move",
        "SELECT COUNT(*) - SUM(expected) > 0 FROM connector.v_delivery",
        "SELECT SUM(paid) - COUNT(*) > 0 FROM connector.v_delivery",
        "SELECT COUNT(*) > 0 AND SUM(balance) > 0 FROM connector.v_account"})
    void aFigureThatIsNotPositiveIsAnAnswer(String sql) {
        assertThat(nothing(sql, false)).isFalse();
        String said = sql.replaceFirst("SELECT (.*?)( FROM connector\\.v_[a-z]+)?$", "SELECT CASE WHEN $1 THEN 'Oui' ELSE 'Non' END$2");
        assertThat(nothing(said, "Non")).as(said).isFalse();
    }

    /** No row at all: the sum is NULL, and so is its comparison. */
    @Test
    void aSumOfNoRowComparedWithZeroFoundNothing() {
        assertThat(nothing("SELECT SUM(balance) > 0 FROM connector.v_account WHERE customer = 'X'", (Object) null)).isTrue();
    }

    /** A count, however it is written, says whether something is there. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT COUNT(DISTINCT customer) > 0 FROM connector.v_order",
        "SELECT COALESCE(COUNT(*), 0) > 0 FROM connector.v_order",
        "SELECT COUNT(*)::int > 0 FROM connector.v_order",
        "SELECT (SELECT COUNT(*) FROM connector.v_order) > 0",
        "SELECT SUM(CASE WHEN status = 'LATE' THEN 1 ELSE 0 END) > 0 FROM connector.v_order",
        "SELECT (SELECT COUNT(*) > 0 FROM connector.v_order) AS found"})
    void aCountOfNoneIsNothingFound(String sql) {
        assertThat(nothing(sql, false)).isTrue();
    }

    private static final List<String> PRESENCES = List.of("COUNT(*) > 0", "COUNT(*) FILTER (WHERE late) >= 1",
        "EXISTS (SELECT 1 FROM connector.v_order WHERE late AND paid)", "(COUNT(DISTINCT customer) <> 0)");
    private static final List<String> OTHERS = List.of("BOOL_AND(approved)", "BOOL_OR(late)", "SUM(balance) > 0",
        "MAX(delay) < 5", "COUNT(*) > 5", "COUNT(*) = 0", "MIN(status) = 'PAID'", "true", "NOT BOOL_OR(late)",
        "MAX(ordered_on) >= '2026-03-01'", "MIN(status) IS NOT NULL", "MIN(status) IN ('A', 'B')", "MIN(name) LIKE 'A%'");

    private static boolean noMeansNothing(String condition) {
        // EXISTS alone is asked without a FROM: with one, it is a row per order
        String from = condition.replaceAll("EXISTS \\([^)]*\\)", "").contains("(") ? " FROM connector.v_order" : "";
        boolean asFalse = nothing("SELECT " + condition + from, false);
        for (String as : List.of(" AS found", " found", ""))
            assertThat(nothing("SELECT (" + condition + ")" + as + from, false)).as(condition + as).isEqualTo(asFalse);
        assertThat(nothing("SELECT CASE WHEN " + condition + " THEN 'Oui' ELSE 'Non' END" + from, "Non"))
            .as(condition).isEqualTo(asFalse);
        assertThat(nothing("SELECT CASE WHEN (" + condition + ") THEN true ELSE false END" + from, false))
            .as(condition).isEqualTo(asFalse);
        return asFalse;
    }

    /**
     * « Les commandes sont-elles toutes approuvées ? » is false when there are orders and one is not: nothing is there only
     * when the whole condition asks for it. Two presences joined by AND are false when one is missing, the other found.
     */
    @Test
    void aPresenceBesideAnotherConditionSaysNothingOfTheRows() {
        for (String presence : PRESENCES) {
            assertThat(noMeansNothing(presence)).as(presence).isTrue();
            for (String other : PRESENCES) {
                assertThat(noMeansNothing(presence + " OR " + other)).as(presence + " OR " + other).isTrue();
                assertThat(noMeansNothing(presence + " AND " + other)).as(presence + " AND " + other).isFalse();
            }
            for (String other : OTHERS)
                for (String with : List.of(" AND ", " OR "))
                    for (String condition : List.of(presence + with + other, other + with + presence,
                            presence + with + "(" + other + ")", "(" + other + with + presence + ") OR " + presence))
                        assertThat(noMeansNothing(condition)).as(condition).isFalse();
        }
        for (String other : OTHERS) assertThat(noMeansNothing(other)).as(other).isFalse();
    }

    /** Several tests: the « no » may be the second one's. */
    @Test
    void aNoAfterSeveralTestsIsAnAnswer() {
        assertThat(nothing("SELECT CASE WHEN COUNT(*) > 0 THEN 'Oui' WHEN BOOL_OR(late) THEN 'Peut-être' ELSE 'Non' END "
            + "FROM connector.v_order", "Non")).isFalse();
    }

    /** A « no » that states something the rows say: a threshold missed, or rows that were found. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT CASE WHEN COUNT(*) > 5 THEN 'Oui' ELSE 'Non' END FROM connector.v_customer",
        "SELECT CASE WHEN COUNT(*) > 0 THEN 'Non' ELSE 'Oui' END FROM connector.v_order WHERE status <> 'DELIVERED'",
        "SELECT CASE WHEN EXISTS (SELECT 1 FROM connector.v_order WHERE status = 'LATE') THEN 'Non' ELSE 'Oui' END",
        "SELECT CASE WHEN COUNT(*) = 0 THEN 'Oui' ELSE 'Non' END FROM connector.v_order WHERE status <> 'DELIVERED'",
        "SELECT CASE WHEN NOT EXISTS (SELECT 1 FROM connector.v_order WHERE status = 'LATE') THEN 'Oui' ELSE 'Non' END",
        "SELECT CASE WHEN SUM(paid) >= SUM(due) THEN 'Oui' ELSE 'Non' END FROM connector.v_invoice",
        "SELECT CASE WHEN stock > 0 THEN 'Oui' ELSE 'Non' END FROM connector.v_product WHERE code = 'P-1'",
        "SELECT \"answer\" FROM connector.v_form WHERE id = 'Non'"})
    void aNoTheRowsSayIsAFigure(String sql) {
        assertThat(nothing(sql, "Non")).isFalse();
    }

    /** A total of 0 is a figure however its rows' empty values are read, and so is a share of 0. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(COALESCE(balance, 0)) FROM connector.v_invoice WHERE customer = 'C-1'",
        "SELECT MAX(COALESCE(stock, 0)) FROM connector.v_product",
        "SELECT SUM(amount) / COUNT(*) FROM connector.v_order",
        "SELECT (SELECT COUNT(*) FILTER (WHERE late) / COUNT(*) FROM connector.v_order)",
        "SELECT 100.0 * COUNT(*) FILTER (WHERE late) / COUNT(*) FROM connector.v_order"})
    void aTotalOfZeroStaysAFigure(String sql) {
        assertThat(nothing(sql, 0)).isFalse();
    }

    @Test
    void aFalseThatSaysRowsWereFoundIsAFigure() {
        assertThat(nothing("SELECT CASE WHEN COUNT(*) > 0 THEN false ELSE true END FROM connector.v_order "
            + "WHERE status <> 'DELIVERED'", false)).isFalse();
        assertThat(nothing("SELECT COUNT(*) = 0 FROM connector.v_order WHERE status <> 'DELIVERED'", false)).isFalse();
    }

    @Test
    void everyValueMustBeEmpty() {
        assertThat(nothing("SELECT 'Lyon' AS city, COUNT(*) > 0 AS found FROM connector.v_customer", "Lyon", false)).isFalse();
        assertThat(nothing("SELECT COUNT(*) AS n, COUNT(*) > 0 AS found FROM connector.v_customer", 0L, false)).isTrue();
    }

    /** Fail-open, by choice: any other shape keeps the old answer. */
    @Test
    void notRead() {
        assertThat(nothing("WITH max(v) AS (SELECT count(*) FROM connector.v_order) SELECT v FROM max", 0L))
            .as("a CTE header is not a select list").isFalse();
        assertThat(nothing("SELECT COUNT(*) FROM connector.v_order WHERE supplier = 'A' "
            + "EXCEPT SELECT COUNT(*) FROM connector.v_order WHERE supplier = 'B'", 0L))
            .as("a set operation: its one row is not one aggregate's").isFalse();
        assertThat(nothing("SELECT COUNT(*), COUNT(DISTINCT city) FROM connector.v_customer", 0L))
            .as("one label, `count`, for both: the row holds one value").isFalse();
    }

}
