package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.PeriodColumns;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    /**
     * #2304: the demo's metric with a periods entry, the quarter to date over its order value and its order count, and
     * a growth; its card the builder's, from the compiled citation.
     */
    private static SchemaCard periods() throws Exception {
        return periods("""
            order_value: { sum: amount, unit: EUR }
            orders: { count: rows }""", """
            trimestre:
              on: ordered_on
              period: quarter
              compare: to_date
              measures: [order_value, orders]
              formulas:
                growth: { formula: "round((order_value_current - order_value_previous) / order_value_previous * 100, 1)", unit: "%" }""");
    }

    /**
     * A metric of products by code over the orders ({@code code, amount, discount, ordered_on}) with {@code measures}
     * and {@code periods} (each as its block of YAML), beside the order rows; its card the builder's, from the
     * compiled citation.
     */
    private static SchemaCard periods(String measures, String periods) throws Exception {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: products
            spec:
              scope: desk
              title: Products
              source: { entity: deskorder }
              materialize: true
              by: [code]
              measures:
            %s  periods:
            %s""".formatted(measures.indent(4), periods.indent(4));
        Validated v = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), new EntityColumns("deskorder",
            Set.of("desk"), Map.of("code", "text", "amount", "numeric", "discount", "numeric", "ordered_on", "date"),
            Map.of(), Set.of(), "Europe/Paris"));
        Map<String, String> types = new LinkedHashMap<>();
        types.put("code", "text");
        for (String measure : v.m().measures().keySet()) types.put(measure, "numeric");
        for (PeriodColumns.PeriodColumn c : v.periods()) types.put(c.column(), c.sqlType());
        types.put("_disputed", "bigint");
        SchemaCard.Table rows = new SchemaCard.Table("connector.v_deskorder", "DeskOrder", List.of(
            new SchemaCard.Column("order_no", "text", "order_no"), new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("amount", "numeric", "amount"), new SchemaCard.Column("discount", "numeric", "discount")));
        return new SchemaCard("desk", List.of(rows, MetricSchemaBuilder.entry("products",
            "Valeur commandée par produit", types, new ObjectMapper().writeValueAsString(MetricCompiler.citation(v)),
            null)));
    }

    /**
     * #2330: a metric of products by code whose rows are the plausible promises ({@code where} reads a duration, so every
     * measure's words end with its clause), beside the order rows, which carry the two dates and never the duration.
     */
    private static SchemaCard delays() throws Exception {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: products
            spec:
              scope: desk
              title: Products
              source: { entity: deskorder }
              materialize: true
              by: [code]
              where: [retard>=0]
              durations:
                retard: { from: promised_on, to: received_on, open: coverage }
              measures:
                total_delay: { sum: retard, unit: days }
                late_value: { sum: amount, where: [retard>7], unit: EUR }
                order_value: { sum: amount, unit: EUR }
            """;
        Validated v = MetricValidator.validate(MetricManifestParser.INSTANCE.parse(yaml), new EntityColumns("deskorder",
            Set.of("desk"), Map.of("code", "text", "amount", "numeric", "promised_on", "date", "received_on", "date"),
            Map.of(), Set.of(), "Europe/Paris"));
        Map<String, String> types = new LinkedHashMap<>();
        types.put("code", "text");
        for (String measure : v.m().measures().keySet()) types.put(measure, "numeric");
        types.put("_disputed", "bigint");
        SchemaCard.Table rows = new SchemaCard.Table("connector.v_deskorder", "DeskOrder", List.of(
            new SchemaCard.Column("order_no", "text", "order_no"), new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("amount", "numeric", "amount"), new SchemaCard.Column("promised_on", "date",
                "promised_on"), new SchemaCard.Column("received_on", "date", "received_on")));
        return new SchemaCard("desk", List.of(rows, MetricSchemaBuilder.entry("products",
            "Valeur commandée par produit", types, new ObjectMapper().writeValueAsString(MetricCompiler.citation(v)),
            null)));
    }

    /**
     * #2330: a sum of a duration is no total of a column any row carries, never refused; a sum of the rows' amount is
     * still refused when its words end with a duration's clause, filtered by it or not.
     */
    @Test
    void aSumOfADurationIsNoRowTotal() throws Exception {
        SchemaCard card = delays();
        assertThat(card.tables().getLast().columns().stream().filter(c -> c.name().equals("total_delay")).findFirst()
            .orElseThrow().description()).startsWith("sum(retard) (days); retard = days from promised_on");
        assertThat(guarded(card, "total_delay > 10")).isEmpty();
        assertThat(guarded(card, "late_value > 1500")).contains(new TotalForRowsGuard.Refusal(
            "Valeur commandée par produit", "late_value", "amount", "DeskOrder"));
        assertThat(guarded(card, "order_value > 1500")).contains(new TotalForRowsGuard.Refusal(
            "Valeur commandée par produit", "order_value", "amount", "DeskOrder"));
    }

    /** The guard on {@code condition} over the metric of {@code card}, for a question about rows. */
    private static Optional<TotalForRowsGuard.Refusal> guarded(SchemaCard card, String condition) {
        String sql = "SELECT code FROM connector.metric_products WHERE " + condition;
        return TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, MetricReads.viewsRead(sql, card), ROWS_QUESTION);
    }

    /**
     * A side is the measure its own card words name, never one its name ends like: a count's side named like a sum's
     * ({@code nb_remise} beside {@code remise}) is a count, never refused; a sum's side is refused naming the column
     * its own measure sums.
     */
    @Test
    void aSideIsTheMeasureItsOwnWordsName() throws Exception {
        SchemaCard remises = periods("""
            remise: { sum: discount, unit: EUR }
            nb_remise: { count: rows }""", """
            trimestre: { on: ordered_on, period: quarter, compare: to_date, measures: [remise, nb_remise] }""");
        assertThat(guarded(remises, "trimestre_nb_remise_current > 3")).isEmpty();
        assertThat(guarded(remises, "trimestre_nb_remise_previous > 3")).isEmpty();
        assertThat(guarded(remises, "trimestre_remise_current > 1500")).contains(new TotalForRowsGuard.Refusal(
            "Valeur commandée par produit", "trimestre_remise_current", "discount", "DeskOrder"));
    }

    /** The same with an underscored entry: {@code t_q} over the count {@code ca}, beside the sum {@code q_ca}. */
    @Test
    void anUnderscoredEntryIsReadByItsWordsToo() throws Exception {
        SchemaCard underscored = periods("""
            ca: { count: rows }
            q_ca: { sum: amount, unit: EUR }""", """
            t_q: { on: ordered_on, period: quarter, compare: to_date, measures: [ca] }""");
        assertThat(guarded(underscored, "t_q_ca_current > 3")).isEmpty();
        assertThat(guarded(underscored, "q_ca > 1500")).as("the sum itself still is").contains(
            new TotalForRowsGuard.Refusal("Valeur commandée par produit", "q_ca", "amount", "DeskOrder"));
    }

    /**
     * #2304: a side of a periods entry is its measure's total over a window, never a row's: "les commandes de plus de
     * 1500 EUR ce trimestre" read as the codes whose quarter to date is over 1500 is #2186's wrong answer. Refused as
     * its measure is, named by its own column.
     */
    @ParameterizedTest
    @ValueSource(strings = {"trimestre_order_value_current", "trimestre_order_value_previous"})
    void aSideOfAPeriodsEntryIsItsMeasuresTotal(String side) throws Exception {
        SchemaCard card = periods();
        String sql = "SELECT code FROM connector.metric_products WHERE " + side + " > 1500";

        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, MetricReads.viewsRead(sql, card),
            "Les codes des commandes de plus de 1500 EUR ce trimestre")).contains(
            new TotalForRowsGuard.Refusal("Valeur commandée par produit", side, "amount", "DeskOrder"));
    }

    /** A count's side, a formula, a bound and the days are no sum of the rows' column: never refused. */
    @ParameterizedTest
    @ValueSource(strings = {"trimestre_orders_current > 3", "trimestre_growth > 10", "trimestre_days > 20",
        "trimestre_current_start > '2026-10-01'"})
    void anyOtherColumnOfTheEntryIsRead(String condition) throws Exception {
        SchemaCard card = periods();
        String sql = "SELECT code FROM connector.metric_products WHERE " + condition;

        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, MetricReads.viewsRead(sql, card),
            ROWS_QUESTION)).as(condition).isEmpty();
    }

    @Test
    void theSentenceNamesBothReadingsInEachLanguage() {
        assertThat(AskSentences.totalForRows("fr", "Valeur commandée par produit", "order_value", "amount", "DeskOrder"))
            .contains("« order_value »", "« Valeur commandée par produit »", "amount", "DeskOrder", "au total");
        assertThat(AskSentences.totalForRows("en", "Products", "order_value", "amount", "DeskOrder"))
            .contains("'order_value'", "'Products'", "amount", "DeskOrder", "in total");
    }

    /**
     * #2304: a joined side of a window — read by its measure's words, as the Entity's card writes them — is the measure's
     * total over a window, never a row's: "les commandes de plus de 1500 EUR ce trimestre" read as the families whose
     * quarter to date is over 1500 is #2186's wrong answer. Refused as a joined measure is, named by its own column;
     * the days of the window are no sum.
     */
    @Test
    void aJoinedSideOfAWindowIsItsMeasuresTotal() {
        SchemaCard.Table rows = new SchemaCard.Table("connector.v_deskorder", "DeskOrder", List.of(
            new SchemaCard.Column("order_no", "text", "order_no"), new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("amount", "numeric", "amount")));
        SchemaCard.Table products = new SchemaCard.Table("connector.v_produit", "Produit", List.of(
            new SchemaCard.Column("code", "text", "code"), new SchemaCard.Column("t_now", "numeric", "t_now"),
            new SchemaCard.Column("t_days", "numeric", "t_days")), null, List.of(), false, List.of(), List.of(),
            List.of(), List.of(
                new SchemaCard.Joined("t_now", "products", "Products", List.of("code"), List.of("code"),
                    "sum(amount) (EUR)", true),
                new SchemaCard.Joined("t_days", "products", "Products", List.of("code"), List.of("code"),
                    "the complete days in the current window", true)), List.of());
        SchemaCard card = new SchemaCard("desk", List.of(rows, products));
        String sql = "SELECT code FROM connector.v_produit WHERE t_now > 1500";
        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, Set.of(), ROWS_QUESTION)).contains(
            new TotalForRowsGuard.Refusal("Products", "t_now", "amount", "DeskOrder"));
        String days = "SELECT code FROM connector.v_produit WHERE t_days > 20";
        assertThat(TotalForRowsGuard.check(SqlLexer.tokenize(days), card, Set.of(), ROWS_QUESTION)).isEmpty();
    }
}
