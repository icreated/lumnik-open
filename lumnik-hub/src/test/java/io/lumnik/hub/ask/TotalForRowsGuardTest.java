package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2186: a question that compares rows is never answered by a metric's per-group sum of them. The demo desk: the orders
 * ({@code v_deskorder}: code, amount) and a metric of products by code, its order value the sum of the amounts and its
 * order count. The card entry is the builder's own, so the measure's words are the ones the guard reads.
 */
class TotalForRowsGuardTest {

    private static final String METRIC_VIEW = "connector.metric_products";
    static final String ROWS_QUESTION = "Liste les codes produit des commandes de plus de 1500 EUR, de A à Z.";

    static SchemaCard card(boolean withRows) {
        String citation = "{\"title\":\"Products\",\"grouped\":true,\"measures\":["
            + "{\"column\":\"order_value\",\"unit\":\"EUR\",\"expression\":\"sum(amount)\","
            + "\"definition\":\"sum(amount), by code\"},"
            + "{\"column\":\"orders\",\"unit\":null,\"expression\":\"count(rows)\",\"definition\":\"count(rows), by code\"}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("code", "text");
        types.put("order_value", "numeric");
        types.put("orders", "bigint");
        types.put("_disputed", "bigint");
        SchemaCard.Table metric = MetricSchemaBuilder.entry("products", "Valeur commandée par produit", types, citation,
            null);
        SchemaCard.Table rows = new SchemaCard.Table("connector.v_deskorder", "DeskOrder", List.of(
            new SchemaCard.Column("order_no", "text", "order_no"), new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("amount", "numeric", "amount")));
        return new SchemaCard("desk", withRows ? List.of(rows, metric) : List.of(metric));
    }

    private static Optional<TotalForRowsGuard.Refusal> check(String sql, String question, boolean withRows) {
        return TotalForRowsGuard.check(SqlLexer.tokenize(sql), card(withRows), MetricReads.viewsRead(sql,
            card(withRows)), question);
    }

    @Test
    void theOrdersOverAnAmountAreNeverTheCodesWhoseTotalIs() {
        Optional<TotalForRowsGuard.Refusal> refusal = check("SELECT \"code\" FROM \"connector\".\"metric_products\" "
            + "WHERE \"order_value\" > 1500 ORDER BY \"code\"", ROWS_QUESTION, true);

        assertThat(refusal).contains(new TotalForRowsGuard.Refusal("Valeur commandée par produit", "order_value",
            "amount", "DeskOrder"));
        assertThat(refusal.orElseThrow().message("fr")).isEqualTo(AskSentences.totalForRows("fr",
            "Valeur commandée par produit", "order_value", "amount", "DeskOrder"));
    }

    /**
     * #2299: a sum with its own filter is still a per-group total of the rows' column: "les commandes en litige de plus
     * de 1500 EUR" read as the codes whose disputed total is over 1500 is the same wrong answer. A filter value may hold
     * brackets.
     */
    @ParameterizedTest
    @ValueSource(strings = {"sum(amount) filter (status~litige)", "sum(amount) filter (status=a (b) and amount>=10)"})
    void aFilteredSumIsReadAsTheSumOfItsColumn(String expression) {
        String citation = "{\"title\":\"Products\",\"grouped\":true,\"measures\":[{\"column\":\"disputed_value\","
            + "\"unit\":\"EUR\",\"expression\":\"" + expression + "\",\"definition\":\"" + expression + ", by code\"}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("code", "text");
        types.put("disputed_value", "numeric");
        types.put("_disputed", "bigint");
        SchemaCard card = new SchemaCard("desk", List.of(card(true).tables().getFirst(),
            MetricSchemaBuilder.entry("products", "Litiges par produit", types, citation, null)));
        String sql = "SELECT code FROM connector.metric_products WHERE disputed_value > 1500";

        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, MetricReads.viewsRead(sql, card),
            "Les codes des commandes en litige de plus de 1500 EUR")).contains(
            new TotalForRowsGuard.Refusal("Litiges par produit", "disputed_value", "amount", "DeskOrder"));
    }

    /** Every way the SQL compares the sum with a number: either side, a range, a negative bound. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT code FROM connector.metric_products WHERE order_value >= 1500",
        "SELECT code FROM connector.metric_products m WHERE 1500 < m.order_value",
        "SELECT code FROM connector.metric_products WHERE order_value BETWEEN 1500 AND 2000",
        "SELECT code FROM connector.metric_products WHERE ORDER_VALUE > 1500",
        "SELECT code FROM connector.metric_products WHERE order_value < -10",
        "SELECT code FROM connector.metric_products WHERE order_value NOT BETWEEN 0 AND 1500",
        "SELECT code FROM connector.metric_products WHERE order_value::numeric > 1500",
        "SELECT code FROM connector.metric_products WHERE order_value > (1500)",
        "SELECT code FROM connector.metric_products p WHERE p.\"order_value\" > 1500",
        "SELECT code FROM connector.metric_products m WHERE (1500) < m.order_value",
        "SELECT code FROM connector.metric_products WHERE metric_products.order_value > 1500",
        "SELECT code FROM connector.metric_products AS m WHERE m.order_value > 1500"})
    void anyComparisonOfTheSumWithANumberIsRefused(String sql) {
        assertThat(check(sql, ROWS_QUESTION, true)).as(sql).isPresent();
    }

    /** Every wording of a comparison of rows the review found unread, the symbol included. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Liste les codes produit des commandes d'au moins 1500 EUR.", "Les commandes au-dessus de 1500 EUR",
        "Which product codes have orders above 1500 EUR?", "Product codes of orders of at least 1500 EUR",
        "Product codes of orders over 1500 EUR", "Les codes des commandes > 1500 EUR",
        "Les commandes en dessous de 100 EUR", "Orders under 100 EUR"})
    void everyWordingOfARowComparisonIsRead(String question) {
        assertThat(check("SELECT code FROM connector.metric_products WHERE order_value > 1500", question, true))
            .as(question).isPresent();
    }

    /** Every word of a total the review found unread: the total is asked, the sum is read. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Quels produits ont des commandes cumulées de plus de 1500 EUR ?",
        "Quels produits ont plus de 1500 EUR de commandes en tout ?",
        "Which products have a combined order value greater than 1500?",
        "Which products have more than 1500 EUR of orders overall?"})
    void everyWordOfATotalReadsTheSum(String question) {
        assertThat(check("SELECT code FROM connector.metric_products WHERE order_value > 1500", question, true))
            .as(question).isEmpty();
    }

    /**
     * A measure named like the column it sums, the SQL reading the rows: the rows' own column is compared, the metric
     * only filters the codes. Read without the rows, the same name is the sum: refused.
     */
    @Test
    void aMeasureNamedLikeItsColumnIsTheRowsWhenTheSqlReadsThem() {
        SchemaCard card = sameName();
        String rows = "SELECT code FROM connector.v_deskorder WHERE amount > 1500 AND code IN "
            + "(SELECT code FROM connector.metric_products)";
        String sum = "SELECT code FROM connector.metric_products WHERE amount > 1500";

        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(rows), card, MetricReads.viewsRead(rows, card),
            ROWS_QUESTION)).isEmpty();
        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(sum), card, MetricReads.viewsRead(sum, card),
            ROWS_QUESTION)).isPresent();
    }

    /** A table carrying the summed column but not the metric's key is not its rows: nothing to confuse the sum with. */
    @Test
    void aTableWithoutTheKeyIsNotTheRows() {
        SchemaCard.Table invoices = new SchemaCard.Table("connector.v_invoice", "Invoice", List.of(
            new SchemaCard.Column("invoice_no", "text", "invoice_no"), new SchemaCard.Column("amount", "numeric", "amount")));
        SchemaCard card = new SchemaCard("desk", List.of(invoices, card(false).tables().getFirst()));
        String sql = "SELECT code FROM connector.metric_products WHERE order_value > 1500";

        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, MetricReads.viewsRead(sql, card),
            ROWS_QUESTION)).isEmpty();
    }

    /** Rows without a label are named by their table. */
    @Test
    void rowsWithoutALabelAreNamedByTheirTable() {
        SchemaCard.Table rows = new SchemaCard.Table("connector.t_orders", null, List.of(
            new SchemaCard.Column("code", "text", "code"), new SchemaCard.Column("amount", "numeric", "amount")));
        SchemaCard card = new SchemaCard("desk", List.of(rows, card(false).tables().getFirst()));
        String sql = "SELECT code FROM connector.metric_products WHERE order_value > 1500";

        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, MetricReads.viewsRead(sql, card),
            ROWS_QUESTION)).map(TotalForRowsGuard.Refusal::rows).contains("connector.t_orders");
    }

    /** The demo's metric with its measure named {@code amount}, the sum of the orders' {@code amount}. */
    private static SchemaCard sameName() {
        String citation = "{\"title\":\"Products\",\"grouped\":true,\"measures\":[{\"column\":\"amount\",\"unit\":\"EUR\","
            + "\"expression\":\"sum(amount)\",\"definition\":\"sum(amount), by code\"}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("code", "text");
        types.put("amount", "numeric");
        types.put("_disputed", "bigint");
        return new SchemaCard("desk", List.of(card(true).tables().getFirst(),
            MetricSchemaBuilder.entry("products", "Products", types, citation, null)));
    }

    /**
     * Silent: the question says "total"; the SQL reads the rows' own amount (no metric); it compares the count (a count
     * of rows is what "more than 3 orders" asks); it compares the sum with no number; a number beside the sum compares
     * nothing; a column of another table named like the sum, qualified by that table, is not the metric's.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "total|SELECT code FROM connector.metric_products WHERE order_value > 1500",
        "rows|SELECT DISTINCT code FROM connector.v_deskorder WHERE amount > 1500",
        "rows|SELECT code FROM connector.metric_products WHERE orders > 3",
        "rows|SELECT code FROM connector.metric_products WHERE order_value > orders",
        "rows|SELECT code FROM connector.metric_products ORDER BY order_value DESC LIMIT 1500",
        "rows|SELECT m.code FROM connector.metric_products m JOIN connector.v_other o ON o.code = m.code "
            + "WHERE o.order_value > 1500",
        "rows|SELECT m.code FROM connector.metric_products m JOIN connector.v_other o ON o.code = m.code "
            + "WHERE 1500 < o.order_value"})
    void otherwiseTheGuardIsSilent(String c) {
        String question = c.startsWith("total") ? "Quels produits ont plus de 1500 EUR de commandes au total ?"
            : ROWS_QUESTION;
        String sql = c.substring(c.indexOf('|') + 1);
        assertThat(check(sql, question, true)).as(c).isEmpty();
    }

    /** A card with no table of the rows the sum adds up: nothing to confuse it with. */
    @Test
    void withoutTheRowsOnTheCardTheSumIsRead() {
        assertThat(check("SELECT code FROM connector.metric_products WHERE order_value > 1500", ROWS_QUESTION, false))
            .isEmpty();
    }

    /** A question that compares nothing reads the sum as it is. */
    @Test
    void aQuestionWithoutAComparisonIsNotAsked() {
        assertThat(check("SELECT code FROM connector.metric_products WHERE order_value > 1500",
            "Quelle est la valeur commandée par produit ?", true)).isEmpty();
    }

    @Test
    void theSentenceNamesBothReadingsInEachLanguage() {
        assertThat(AskSentences.totalForRows("fr", "Valeur commandée par produit", "order_value", "amount", "DeskOrder"))
            .contains("« order_value »", "« Valeur commandée par produit »", "amount", "DeskOrder", "au total");
        assertThat(AskSentences.totalForRows("en", "Products", "order_value", "amount", "DeskOrder"))
            .contains("'order_value'", "'Products'", "amount", "DeskOrder", "in total");
    }
}
