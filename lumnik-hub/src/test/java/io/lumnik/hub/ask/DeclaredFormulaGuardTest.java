package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.hub.metric.MetricExpr;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2315: an Entity declares a figure as a formula; the chat reads that column and never builds its own version from the
 * formula's operands. The match is row-level, by column, on the formula's declared operands and its top operator.
 */
class DeclaredFormulaGuardTest {

    private static final String ORDERS = "connector.v_customerexposure";

    private static SchemaCard.Column col(String name) {
        return new SchemaCard.Column(name, "numeric", name);
    }

    private static SchemaCard card(SchemaCard.Composed... formulas) {
        SchemaCard.Table exposure = new SchemaCard.Table(ORDERS, "CustomerExposure", List.of(col("code"),
            col("open_amount"), col("ordered_amount"), col("part_en_cours"), col("fee"), col("region")), null, List.of(), false, List.of(), List.of(),
            List.of(), List.of(), List.of(formulas));
        SchemaCard.Table other = new SchemaCard.Table("connector.v_other", "Other", List.of(col("open_amount"),
            col("ordered_amount")));
        return new SchemaCard("desk", List.of(exposure, other));
    }

    private static SchemaCard.Composed formula(String column, String written) {
        return new SchemaCard.Composed(column, "formula(" + written + ") (%)", List.of(), written);
    }

    private static SchemaCard ratio() {
        return card(formula("part_en_cours", "round((open_amount / ordered_amount) * 100, 1)"));
    }

    private static Optional<DeclaredFormulaGuard.Refusal> check(String sql, SchemaCard card) {
        return DeclaredFormulaGuard.check(SqlLexer.tokenize(sql), card);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT code FROM connector.v_customerexposure WHERE open_amount / ordered_amount > 0.8",
        "SELECT open_amount::numeric / NULLIF(ordered_amount, 0) FROM connector.v_customerexposure",
        "SELECT 100.0 * open_amount / ordered_amount FROM connector.v_customerexposure",
        "SELECT ROUND(open_amount * 100.0 / ordered_amount, 1) FROM connector.v_customerexposure",
        "SELECT code FROM connector.v_customerexposure WHERE (open_amount / ordered_amount) * 100 > 80",
        "SELECT code, open_amount / ordered_amount AS r FROM connector.v_customerexposure ORDER BY r",
        "SELECT code FROM connector.v_customerexposure ORDER BY open_amount / ordered_amount DESC",
        "SELECT code FROM connector.v_customerexposure GROUP BY code HAVING max(open_amount / ordered_amount) > 0.8",
        "WITH r AS (SELECT code, open_amount / NULLIF(ordered_amount, 0) AS p FROM connector.v_customerexposure) "
            + "SELECT code FROM r WHERE p > 0.8",
        "SELECT code FROM (SELECT code, open_amount / ordered_amount p FROM connector.v_customerexposure) s",
        "SELECT c.code FROM connector.v_customerexposure c WHERE c.open_amount / c.ordered_amount > 0.8",
        "SELECT CAST(open_amount AS numeric) / CAST(ordered_amount AS numeric) FROM connector.v_customerexposure",
        "SELECT COALESCE(open_amount, 0) / COALESCE(NULLIF(ordered_amount, 0), 1) FROM connector.v_customerexposure",
        "SELECT TRUNC(open_amount / ordered_amount * 100) FROM connector.v_customerexposure",
        "SELECT \"open_amount\" / \"ordered_amount\" FROM connector.v_customerexposure",
        "SELECT x.code FROM connector.v_customerexposure AS x JOIN connector.v_other o ON true "
            + "WHERE x.open_amount / x.ordered_amount > 0.5",
        "SELECT code FROM connector.v_customerexposure WHERE ordered_amount > 0 AND open_amount / ordered_amount > 0.8"})
    void aFigureRebuiltFromTheFormulasOperandsIsRefused(String sql) {
        assertThat(check(sql, ratio())).as(sql).contains(new DeclaredFormulaGuard.Refusal("part_en_cours"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT code, part_en_cours FROM connector.v_customerexposure WHERE part_en_cours > 80",
        "SELECT open_amount FROM connector.v_customerexposure",
        "SELECT code FROM connector.v_customerexposure WHERE open_amount > 0",
        "SELECT open_amount + ordered_amount FROM connector.v_customerexposure",
        "SELECT ordered_amount / open_amount FROM connector.v_customerexposure",
        "SELECT open_amount - ordered_amount FROM connector.v_customerexposure",
        "SELECT open_amount / 2 FROM connector.v_customerexposure",
        "SELECT sum(open_amount) / sum(ordered_amount) FROM connector.v_customerexposure",
        "SELECT sum(open_amount) * 100.0 / NULLIF(sum(ordered_amount), 0) FROM connector.v_customerexposure",
        "SELECT code FROM connector.v_customerexposure GROUP BY code HAVING sum(open_amount) / sum(ordered_amount) > 0.8",
        "SELECT open_amount / ordered_amount FROM connector.v_other",
        "SELECT o.open_amount / o.ordered_amount FROM connector.v_customerexposure c JOIN connector.v_other o ON true",
        "SELECT code, count(*) / 2 FROM connector.v_customerexposure GROUP BY code",
        "SELECT x / open_amount / ordered_amount FROM (SELECT 1 x, open_amount, ordered_amount "
            + "FROM connector.v_customerexposure) s",
        "SELECT open_amount FROM connector.v_customerexposure WHERE ordered_amount = 0",
        "SELECT 1",
        ""})
    void anyOtherUseOfAnOperandPasses(String sql) {
        assertThat(check(sql, ratio())).as(sql).isEmpty();
    }

    @Test
    void aCardWithoutFormulasOrWithAnUnreadableOneRefusesNothing() {
        String sql = "SELECT open_amount / ordered_amount FROM connector.v_customerexposure";
        assertThat(check(sql, card())).isEmpty();
        assertThat(check(sql, card(formula("part_en_cours", "open_amount /")))).isEmpty();
        assertThat(check(sql, card(formula("part_en_cours", "")))).isEmpty();
        assertThat(check(sql, card(formula("part_en_cours", null)))).isEmpty();
        assertThat(check(sql, card(formula("part_en_cours", "open_amount")))).isEmpty();
        // a card stored before the formula was kept on it, and a metric's own periods
        assertThat(check(sql, card(new SchemaCard.Composed("part_en_cours",
            "formula(open_amount / ordered_amount) (%)", List.of(), null)))).isEmpty();
        assertThat(check(null, ratio())).isEmpty();
        assertThat(check(sql, null)).isEmpty();
    }

    @Test
    void theOperandsOfAnOrderedOperatorAreInTheirRoles() {
        SchemaCard minus = card(formula("reste", "ordered_amount - open_amount"));
        assertThat(check("SELECT ordered_amount - open_amount FROM connector.v_customerexposure", minus)).isPresent();
        assertThat(check("SELECT open_amount - ordered_amount FROM connector.v_customerexposure", minus)).isEmpty();
        assertThat(check("SELECT ordered_amount / open_amount FROM connector.v_customerexposure", minus)).isEmpty();
    }

    @Test
    void theOperandsOfAnAddingOrMultiplyingFormulaAreASet() {
        SchemaCard plus = card(formula("total", "open_amount + ordered_amount"),
            formula("produit", "open_amount * ordered_amount"));
        assertThat(check("SELECT ordered_amount + open_amount FROM connector.v_customerexposure", plus))
            .contains(new DeclaredFormulaGuard.Refusal("total"));
        assertThat(check("SELECT ordered_amount * open_amount FROM connector.v_customerexposure", plus))
            .contains(new DeclaredFormulaGuard.Refusal("produit"));
        assertThat(check("SELECT ordered_amount - open_amount FROM connector.v_customerexposure", plus)).isEmpty();
    }

    @Test
    void aFormulaOverFormulasIsMatchedOnItsDeclaredOperands() {
        SchemaCard card = card(formula("part_en_cours", "round((open_amount / ordered_amount) * 100, 1)"),
            formula("ecart", "part_en_cours - ordered_amount"));
        assertThat(check("SELECT part_en_cours - ordered_amount FROM connector.v_customerexposure", card))
            .contains(new DeclaredFormulaGuard.Refusal("ecart"));
        // the unfolded operands are not the declared ones
        assertThat(check("SELECT open_amount / ordered_amount - ordered_amount FROM connector.v_customerexposure",
            card)).contains(new DeclaredFormulaGuard.Refusal("part_en_cours"));
    }

    @Test
    void aFormulaAlreadyTimesAHundredIsMatchedTheSameWay() {
        SchemaCard card = card(formula("part", "100 * open_amount / ordered_amount"));
        assertThat(check("SELECT open_amount / ordered_amount FROM connector.v_customerexposure", card)).isPresent();
        assertThat(check("SELECT open_amount * 100.0 / ordered_amount FROM connector.v_customerexposure", card))
            .isPresent();
    }

    private static final String V = "connector.v_customerexposure";

    /** R1: an aggregate renamed to an operand's name is not the Entity's column: its quotient is a ratio of group sums. */
    @ParameterizedTest
    @ValueSource(strings = {
        "WITH t AS (SELECT region, sum(open_amount) open_amount, sum(ordered_amount) ordered_amount FROM " + V
            + " GROUP BY region) SELECT region, open_amount / ordered_amount FROM t",
        "WITH t AS (SELECT region, sum(open_amount) AS open_amount, sum(ordered_amount) AS ordered_amount FROM " + V
            + " GROUP BY region) SELECT region, open_amount / ordered_amount FROM t",
        "SELECT region, open_amount / ordered_amount FROM (SELECT region, sum(open_amount) AS open_amount, "
            + "sum(ordered_amount) AS ordered_amount FROM " + V + " GROUP BY region) s",
        "SELECT open_amount / ordered_amount FROM (SELECT code AS open_amount, code AS ordered_amount FROM " + V + ") s"})
    void anAggregateRenamedToAnOperandIsNotTheEntitysColumn(String sql) {
        assertThat(check(sql, ratio())).as(sql).isEmpty();
    }

    @Test
    void aTrivialSelfAliasStaysTheEntitysColumn() {
        assertThat(check("WITH t AS (SELECT open_amount AS open_amount, ordered_amount AS ordered_amount FROM " + V
            + ") SELECT open_amount / ordered_amount FROM t", ratio())).isPresent();
        assertThat(check("SELECT open_amount / ordered_amount FROM (SELECT c.open_amount open_amount, ordered_amount FROM "
            + V + " c) s", ratio())).isPresent();
    }

    /** R3: the guard never fails the Ask. */
    @ParameterizedTest
    @ValueSource(strings = {"SELECT round() FROM " + V, "SELECT trunc() / open_amount FROM " + V,
        "SELECT nullif() / coalesce() FROM " + V, "SELECT round(), open_amount / ordered_amount FROM " + V})
    void aCallWithoutArgumentsIsNeverAnError(String sql) {
        assertThatCode(() -> check(sql, ratio())).as(sql).doesNotThrowAnyException();
    }

    /** R4: a deep or long expression is unreadable, so it passes, and quickly. */
    @Test
    void aVeryLongOrVeryDeepExpressionPassesQuickly() {
        String chain = "a" + " + b".repeat(5000);
        String brackets = "(".repeat(2000) + "open_amount" + ")".repeat(2000);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThat(check("SELECT " + chain + " FROM " + V, ratio())).isEmpty();
            assertThat(check("SELECT " + brackets + " / ordered_amount FROM " + V, ratio())).isEmpty();
            assertThat(check("SELECT " + "-".repeat(3000) + "open_amount / ordered_amount FROM " + V, ratio())).isEmpty();
            assertThat(check("SELECT " + "abs(".repeat(2000) + "open_amount" + ")".repeat(2000) + " FROM " + V, ratio()))
                .isEmpty();
        });
    }

    /** R5: a column qualified by a derived table's alias is a known miss. */
    @Test
    void aColumnQualifiedByADerivedTableIsAKnownMiss() {
        assertThat(check("SELECT s.open_amount / s.ordered_amount FROM (SELECT * FROM " + V + ") s", ratio())).isEmpty();
    }

    /** R6: a + or * chain is a multiset of terms, in any order, and a formula's terms may be a part of it. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT open_amount + fee + ordered_amount FROM " + V,
        "SELECT ordered_amount + fee + open_amount FROM " + V,
        "SELECT fee + ordered_amount + open_amount FROM " + V,
        "SELECT open_amount + (fee + ordered_amount) FROM " + V,
        "SELECT open_amount + ordered_amount + fee + fee FROM " + V})
    void aChainContainingTheFormulasTermsIsTheFormula(String sql) {
        SchemaCard plus = card(formula("total", "open_amount + ordered_amount"));
        assertThat(check(sql, plus)).as(sql).contains(new DeclaredFormulaGuard.Refusal("total"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT open_amount * fee * ordered_amount FROM " + V, "SELECT ordered_amount * fee * open_amount FROM " + V})
    void aProductContainingTheFormulasTermsIsTheFormula(String sql) {
        SchemaCard product = card(formula("produit", "open_amount * ordered_amount"));
        assertThat(check(sql, product)).as(sql).contains(new DeclaredFormulaGuard.Refusal("produit"));
    }

    @Test
    void aChainMissingATermOrOfAnotherOperatorPasses() {
        SchemaCard plus = card(formula("total", "open_amount + ordered_amount + fee"));
        assertThat(check("SELECT open_amount + ordered_amount FROM " + V, plus)).isEmpty();
        assertThat(check("SELECT open_amount + ordered_amount + fee * 2 FROM " + V, plus)).isEmpty();
        assertThat(check("SELECT open_amount + ordered_amount * fee FROM " + V, plus)).isEmpty();
    }

    /** R7: a factor of 100 is set aside around the whole figure, never inside a divisor. */
    @Test
    void aHundredIsSetAsideAroundTheWholeQuotientOnly() {
        assertThat(check("SELECT open_amount / (ordered_amount * 100) FROM " + V, ratio())).isEmpty();
        assertThat(check("SELECT open_amount / (100 * ordered_amount) FROM " + V, ratio())).isEmpty();
        assertThat(check("SELECT open_amount * 100.0 / ordered_amount FROM " + V, ratio())).isPresent();
        assertThat(check("SELECT 100 * open_amount / ordered_amount FROM " + V, ratio())).isPresent();
        assertThat(check("SELECT open_amount / ordered_amount * 100 FROM " + V, ratio())).isPresent();
        assertThat(check("SELECT open_amount * 100 + ordered_amount FROM " + V,
            card(formula("total", "open_amount + ordered_amount")))).isEmpty();
    }

    /** R8: all the operands of a match come from one row. */
    @Test
    void aSelfJoinIsTwoRows() {
        String join = " FROM " + V + " a JOIN " + V + " b ON a.code = b.code";
        assertThat(check("SELECT a.open_amount / b.ordered_amount" + join, ratio())).isEmpty();
        assertThat(check("SELECT b.open_amount / a.ordered_amount" + join, ratio())).isEmpty();
        assertThat(check("SELECT a.open_amount / a.ordered_amount" + join, ratio())).isPresent();
        assertThat(check("SELECT b.open_amount / b.ordered_amount" + join, ratio())).isPresent();
        // unqualified over two relations of the view is no row of either
        assertThat(check("SELECT open_amount / ordered_amount" + join, ratio())).isEmpty();
        // one relation: qualified and bare operands are one row
        assertThat(check("SELECT a.open_amount / ordered_amount FROM " + V + " a", ratio())).isPresent();
    }

    /** R9: a factor 1 changes nothing, anywhere in a product. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT open_amount * 1.0 / ordered_amount FROM " + V, "SELECT 1 * open_amount / ordered_amount FROM " + V,
        "SELECT open_amount / ordered_amount * 1.00 FROM " + V, "SELECT open_amount / ordered_amount / 1 FROM " + V,
        "SELECT open_amount / (ordered_amount * 1) FROM " + V,
        "SELECT open_amount * 1.0 * 100 / ordered_amount FROM " + V,
        // #2399: nor a term of 0, added or taken away
        "SELECT (open_amount + 0) / ordered_amount FROM " + V, "SELECT open_amount / (0 + ordered_amount) FROM " + V,
        "SELECT open_amount / (ordered_amount - 0.00) FROM " + V})
    void aNeutralFactorChangesNothing(String sql) {
        assertThat(check(sql, ratio())).as(sql).contains(new DeclaredFormulaGuard.Refusal("part_en_cours"));
    }

    /**
     * The manifest's grammar ({@code MetricExprParser}) and the guard's reader of SQL are two readers of one syntax:
     * each formula the fixtures declare, written as SQL, must come out of the reader as the same figure.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "round((open_amount / ordered_amount) * 100, 1)", "ordered_amount - open_amount",
        "open_amount + ordered_amount", "open_amount * ordered_amount", "part_en_cours - ordered_amount",
        "100 * open_amount / ordered_amount", "-open_amount / (ordered_amount + 1.50)",
        "coalesce(open_amount, 0) / coalesce(ordered_amount, 1)", "greatest(open_amount, 0) - least(ordered_amount, 10)"})
    void theTwoGrammarsReadAFormulaAsTheSameFigure(String written) {
        MetricExpr declared = DeclaredFormulaGuard.declared(written);
        assertThat(declared).as(written).isNotNull();
        Set<String> operands = new HashSet<>();
        operandsOf(declared, operands);
        List<MetricExpr> read = DeclaredFormulaGuard.expressions(SqlLexer.tokenize(written),
            new DeclaredFormulaGuard.Scope(Set.of(), operands, Set.of(), Set.of(), at -> ""));
        assertThat(read).as(written).hasSize(1);
        assertThat(DeclaredFormulaGuard.key(DeclaredFormulaGuard.topped(read.get(0)))).as(written)
            .isEqualTo(DeclaredFormulaGuard.key(declared));
    }

    private static void operandsOf(MetricExpr e, Set<String> into) {
        if (e instanceof MetricExpr.MeasureRef r) into.add(r.name());
        e.children().forEach(c -> operandsOf(c, into));
    }

    @Test
    void theRefusalNamesTheColumnToReadInBothLanguages() {
        DeclaredFormulaGuard.Refusal refusal = new DeclaredFormulaGuard.Refusal("part_en_cours");
        assertThat(refusal.message("en")).contains("part_en_cours").contains("I won't run this");
        assertThat(refusal.message("fr")).contains("« part_en_cours »").contains("Je n'exécuterai pas");
    }
}
