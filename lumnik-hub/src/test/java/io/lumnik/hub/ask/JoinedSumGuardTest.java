package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2288: a column an Entity joins from a metric is its group's figure, the same on each of the group's rows. Added up, or
 * averaged, over rows that are not the groups, it counts each group once per row: refused. Over rows that are the groups
 * (the join meets the whole match key) it is each row's own figure.
 */
class JoinedSumGuardTest {

    private static SchemaCard card() {
        SchemaCard.Table orders = new SchemaCard.Table("connector.v_orders", "Orders", List.of(
            new SchemaCard.Column("order_no", "text", "order_no"), new SchemaCard.Column("client_code", "text",
                "client_code"), new SchemaCard.Column("amount", "numeric", "amount"), new SchemaCard.Column("open_amount", "numeric",
                "open_amount")), null, List.of(), false, List.of(), List.of(), List.of(), List.of(
            new SchemaCard.Joined("open_amount", "open_by_customer", "En cours par client", List.of("code"),
                List.of("client_code"), "sum(amount) (EUR)", false)));
        SchemaCard.Table customers = new SchemaCard.Table("connector.v_customerexposure", "CustomerExposure", List.of(
            new SchemaCard.Column("code", "text", "code"), new SchemaCard.Column("open_amount", "numeric", "open_amount")),
            null, List.of(), false, List.of(), List.of(), List.of(), List.of(
            new SchemaCard.Joined("open_amount", "open_by_customer", "En cours par client", List.of("code"),
                List.of("code"), "sum(amount) (EUR)", true)));
        return new SchemaCard("desk", List.of(orders, customers));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT code, sum(open_amount) FROM connector.v_orders GROUP BY code",
        "SELECT avg(o.open_amount) FROM connector.v_orders o",
        "SELECT SUM(\"open_amount\") FROM connector.v_orders",
        "SELECT sum(open_amount * 2) FROM connector.v_orders",
        "SELECT sum(r.open_amount) FROM (SELECT code, open_amount FROM connector.v_orders) r",
        // the function named as PostgreSQL reads a quoted name (its exact text), or qualified by its schema
        "SELECT \"sum\"(\"open_amount\") FROM connector.v_orders",
        "SELECT \"avg\"(open_amount) FROM connector.v_orders",
        "SELECT pg_catalog.sum(open_amount) FROM connector.v_orders",
        "SELECT \"pg_catalog\".\"avg\"(open_amount) FROM connector.v_orders"})
    void aGroupsFigureAddedOverRowsThatAreNotTheGroupsIsRefused(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), card())).as(sql)
            .contains(new JoinedSumGuard.Refusal("open_amount", "En cours par client", List.of("client_code")));
    }

    /** Rows that are the groups, multiplied — by a join, to themselves too, a union or a set of rows: not the groups. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT sum(c.open_amount) FROM connector.v_customerexposure c JOIN connector.v_orders o ON o.code = c.code",
        "SELECT sum(a.open_amount) FROM connector.v_customerexposure a JOIN connector.v_customerexposure b ON a.code = b.code",
        "SELECT sum(open_amount) FROM (SELECT open_amount FROM connector.v_customerexposure UNION ALL "
            + "SELECT open_amount FROM connector.v_customerexposure) x",
        "SELECT sum(open_amount) FROM connector.v_customerexposure CROSS JOIN LATERAL generate_series(1, 3)",
        "SELECT sum(open_amount) FROM connector.v_customerexposure, generate_series(1, 3)"})
    void theGroupsRowsMultipliedAreNotTheGroupsAnyMore(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), card())).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT max(open_amount) FROM connector.v_orders",
        "SELECT code, open_amount FROM connector.v_orders WHERE open_amount > 1500",
        "SELECT sum(amount) FROM connector.v_orders",
        "SELECT sum(open_amount) FROM connector.v_customerexposure",
        "SELECT count(open_amount) FROM connector.v_orders",
        // a quoted name is its exact text: "SUM" is no function PostgreSQL has
        "SELECT \"SUM\"(open_amount) FROM connector.v_orders"})
    void anythingElseIsLeftAlone(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), card())).as(sql).isEmpty();
    }

    @Test
    void theRefusalSaysWhyAndWhatToAsk() {
        assertThat(new JoinedSumGuard.Refusal("open_amount", "En cours par client", List.of("client_code")).message("fr"))
            .contains("« open_amount »", "« En cours par client »", "client_code");
    }
}
