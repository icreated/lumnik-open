package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #2288: an Entity's column joined from a metric is its group's figure, never the row's own. Its sum is read as the
 * metric's measure is ({@link TotalForRowsGuardTest}): a question comparing rows is never answered by it. The demo
 * desk: the orders ({@code v_deskorder}: code, amount), and the customers ({@code v_customerexposure}) joining the
 * customer's open orders, the sum of their amounts.
 */
class TotalForRowsOnAJoinTest {

    private static final String ROWS_QUESTION = "Liste les codes des commandes de plus de 1500 EUR, de A à Z.";

    private static SchemaCard card(String words) {
        SchemaCard.Table rows = new SchemaCard.Table("connector.v_deskorder", "DeskOrder", List.of(
            new SchemaCard.Column("order_no", "text", "order_no"), new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("amount", "numeric", "amount")));
        SchemaCard.Table customers = new SchemaCard.Table("connector.v_customerexposure", "CustomerExposure", List.of(
            new SchemaCard.Column("code", "text", "code"), new SchemaCard.Column("name", "text", "name"),
            new SchemaCard.Column("open_amount", "numeric", "open_amount")), null, List.of(), false, List.of(), List.of(),
            List.of(), List.of(new SchemaCard.Joined("open_amount", "open_by_customer", "En cours par client",
                List.of("code"), List.of("code"), words, true)));
        return new SchemaCard("desk", List.of(rows, customers));
    }

    private static Optional<TotalForRowsGuard.Refusal> check(String sql, String question, String words) {
        SchemaCard card = card(words);
        return TotalForRowsGuard.check(SqlLexer.tokenize(sql), card, MetricReads.viewsRead(sql, card), question);
    }

    @Test
    void theOrdersOverAnAmountAreNeverTheCustomersWhoseOpenTotalIs() {
        assertThat(check("SELECT code FROM connector.v_customerexposure WHERE open_amount > 1500", ROWS_QUESTION,
            "sum(amount) (EUR)")).contains(new TotalForRowsGuard.Refusal("En cours par client", "open_amount", "amount",
                "DeskOrder"));
    }

    @Test
    void aTotalWordReadsTheJoinedSum() {
        assertThat(check("SELECT code FROM connector.v_customerexposure WHERE open_amount > 1500",
            "Quels clients ont plus de 1500 EUR de commandes en cours au total ?", "sum(amount) (EUR)")).isEmpty();
    }

    @Test
    void aJoinedCountIsNeverRefused() {
        assertThat(check("SELECT code FROM connector.v_customerexposure WHERE open_amount > 3", ROWS_QUESTION,
            "count(rows)")).isEmpty();
    }

    /** #2288: the joined metrics a query reads — a joined column named on the Entity's view it reads, and only those. */
    @Test
    void aQueryReadsTheMetricsWhoseJoinedColumnsItNames() {
        SchemaCard card = card("sum(amount) (EUR)");
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT code FROM connector.v_customerexposure WHERE open_amount > 1500"), card))
            .containsExactly("open_by_customer");
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT code, name FROM connector.v_customerexposure"), card)).isEmpty();
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT code FROM connector.v_deskorder WHERE amount > 1"), card)).isEmpty();
        // every column of the view, the joined ones with them
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT * FROM connector.v_customerexposure"), card)).containsExactly("open_by_customer");
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT c.* FROM connector.v_customerexposure c"), card)).containsExactly("open_by_customer");
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT count(*) FROM connector.v_customerexposure"), card)).isEmpty();
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT DISTINCT ON (code) * FROM connector.v_customerexposure ORDER BY code"), card))
            .containsExactly("open_by_customer");
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT ALL * FROM connector.v_customerexposure"), card)).containsExactly("open_by_customer");
        // the whole row, by its alias
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT row_to_json(c) FROM connector.v_customerexposure c"), card)).containsExactly("open_by_customer");
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT c FROM connector.v_customerexposure c"), card)).containsExactly("open_by_customer");
        assertThat(AskToSqlAgent.joinedMetricsRead(SqlLexer.tokenize(
            "SELECT c.code FROM connector.v_customerexposure c"), card)).isEmpty();
    }

    @Test
    void anotherTablesColumnOfTheSameNameIsNotTheJoinedOne() {
        assertThat(check("SELECT code FROM connector.v_deskorder WHERE amount > 1500", ROWS_QUESTION,
            "sum(amount) (EUR)")).isEmpty();
    }
}
