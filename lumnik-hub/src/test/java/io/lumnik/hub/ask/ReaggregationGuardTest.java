package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2150: a metric with no {@code by} and no grain is one row, already aggregated. Counting that row is refused before
 * it runs; a sum, a mean or an extreme of it (its own value), a metric with groups, a measure read as it is, and every
 * other table are left alone.
 */
class ReaggregationGuardTest {

    private static final String ONE_ROW = "connector.metric_open_orders";
    private static final String GROUPED = "connector.metric_by_segment";
    private static final String MONTHLY = "connector.metric_by_month";

    private static final List<SchemaCard.Column> ONE_ROW_MEASURES = List.of(
        new SchemaCard.Column("open_amount", "numeric", "open_amount"),
        new SchemaCard.Column("open_orders", "bigint", "open_orders"));

    /** The one-row metric as its card entry says it: {@code oneRow}, from the citation it was built from. */
    private static final SchemaCard CARD = card(true);

    private static SchemaCard card(boolean oneRow) {
        return new SchemaCard("desk", List.of(
            new SchemaCard.Table(ONE_ROW, "Commandes en cours", ONE_ROW_MEASURES, null, List.of(), oneRow,
                List.of("open_amount", "open_orders")),
            new SchemaCard.Table(GROUPED, "By segment", List.of(
                new SchemaCard.Column("segment", "text", "segment"),
                new SchemaCard.Column("total", "numeric", "total"))),
            new SchemaCard.Table(MONTHLY, "By month", List.of(
                new SchemaCard.Column("month", "timestamptz", "month"),
                new SchemaCard.Column("total", "numeric", "total"))),
            new SchemaCard.Table("connector.v_deskorder", "DeskOrder", List.of(
                new SchemaCard.Column("status", "text", "status"),
                new SchemaCard.Column("amount", "numeric", "amount")))));
    }

    /**
     * The citation's veto: a count at a metric view's FROM depth, a metric with groups included, takes that view off
     * the citation; a count of another table beside it does not.
     */
    @Test
    void aCountAtTheViewsDepthVetoesItsCitationOnly() {
        assertThat(counted("SELECT count(*) FROM connector.metric_by_segment")).containsExactly(GROUPED);
        assertThat(counted("SELECT segment, count(DISTINCT total) FROM connector.metric_by_segment GROUP BY segment"))
            .containsExactly(GROUPED);
        assertThat(counted("SELECT total, (SELECT count(*) FROM connector.v_deskorder) AS n "
            + "FROM connector.metric_by_segment")).isEmpty();
        assertThat(counted("SELECT total FROM connector.metric_by_segment")).isEmpty();
    }

    /** One lexing per Ask: one read gives both the refusal of a one-row count and every view a count stands over. */
    @Test
    void oneReadGivesTheRefusalAndTheCountedViews() {
        String sql = "SELECT (SELECT count(*) FROM connector.metric_open_orders) AS a, "
            + "(SELECT count(*) FROM connector.metric_by_segment) AS b";
        List<SqlLexer.Token> tokens = SqlLexer.tokenize(sql);

        ReaggregationGuard.Reading r = ReaggregationGuard.read(tokens, CARD, MetricReads.viewsRead(tokens, CARD));

        assertThat(r.refusal()).hasValueSatisfying(refusal -> assertThat(refusal.title()).isEqualTo("Commandes en cours"));
        assertThat(r.counted()).containsExactlyInAnyOrder(ONE_ROW, GROUPED);
    }

    private static Set<String> counted(String sql) {
        return read(sql, CARD).counted();
    }

    /** The guard as the Ask calls it: over the metric views the SQL reads, from one lexing. */
    private static Optional<ReaggregationGuard.Refusal> check(String sql, SchemaCard card) {
        return read(sql, card).refusal();
    }

    private static ReaggregationGuard.Reading read(String sql, SchemaCard card) {
        List<SqlLexer.Token> tokens = SqlLexer.tokenize(sql);
        return ReaggregationGuard.read(tokens, card, MetricReads.viewsRead(tokens, card));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // the capture of the bug: the projected subquery, counted
        "SELECT COUNT(*) FROM (SELECT \"open_amount\", \"open_orders\" FROM connector.\"metric_open_orders\") "
            + "AS \"metric_open_orders\"",
        "SELECT count(*) FROM connector.metric_open_orders",
        "SELECT COUNT(\"open_orders\") FROM connector.\"metric_open_orders\"",
        "SELECT count(distinct \"open_amount\") AS n FROM connector.metric_open_orders",
        "SELECT Count(m.open_orders) FROM connector.\"metric_open_orders\" AS m",
        "SELECT open_amount, count(*) OVER () FROM connector.metric_open_orders o",
        "WITH o AS (SELECT * FROM connector.metric_open_orders) SELECT count(*) FROM o",
        "SELECT count(n) FROM (SELECT open_orders AS n FROM connector.metric_open_orders) s",
        "SELECT count(1) FROM connector.metric_open_orders",
        "SELECT COUNT ( * ) FROM connector.metric_open_orders",
        "SELECT \"count\"(*) FROM connector.metric_open_orders",
        "SELECT pg_catalog.count(*) FROM connector.metric_open_orders",
        "SELECT open_orders FROM connector.metric_open_orders HAVING count(*) > 0",
        // a count nested in a subquery whose own FROM reads the metric, or in the CTE that reads it
        "SELECT status FROM connector.v_deskorder WHERE amount > (SELECT count(*) FROM connector.metric_open_orders)",
        "WITH n AS (SELECT count(*) AS c FROM connector.metric_open_orders) SELECT c FROM n",
        "SELECT round(count(*)) FROM connector.metric_open_orders",
        // the depth cannot be told: the honest side
        "SELECT open_amount, (SELECT count(*) FROM connector.v_deskorder FROM connector.metric_open_orders",
    })
    void aCountOverAOneRowMetricIsRefused(String sql) {
        assertThat(check(sql, CARD)).as(sql).contains(
            new ReaggregationGuard.Refusal("Commandes en cours", List.of("open_amount", "open_orders")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT open_orders FROM connector.metric_open_orders",
        "SELECT \"open_orders\", \"open_amount\" FROM (SELECT \"open_amount\", \"open_orders\" "
            + "FROM connector.\"metric_open_orders\") AS \"metric_open_orders\"",
        "SELECT open_orders AS count FROM connector.metric_open_orders",
        // over one row, each returns the row's own value: the metric's number, cited
        "SELECT SUM(\"open_amount\") AS \"total_amount\" FROM \"connector\".\"metric_open_orders\"",
        "SELECT avg(open_amount) FROM connector.metric_open_orders",
        "SELECT MIN(o.open_orders), max(o.open_amount) FROM connector.metric_open_orders o",
        // groups: counting them is a question of its own
        "SELECT count(*) FROM connector.metric_by_segment",
        "SELECT sum(total) FROM connector.metric_by_segment",
        // a grain is a group too
        "SELECT count(*) FROM connector.metric_by_month",
        // no metric read
        "SELECT count(*) FROM connector.v_deskorder WHERE status = 'open'",
        // a count of another table, in its own subquery, beside a read of the metric
        "SELECT open_amount, (SELECT count(*) FROM connector.v_deskorder) AS n FROM connector.metric_open_orders",
        // a name that is not a call
        "SELECT \"count\" FROM connector.v_deskorder",
    })
    void anythingElseIsLeftAlone(String sql) {
        assertThat(check(sql, CARD)).as(sql).isEmpty();
    }

    /**
     * A card that does not say the metric is one row (built before the field, or from a citation that predates it) is
     * not this guard's to judge: it is left alone, even with the same columns.
     */
    @Test
    void aCardThatDoesNotSayOneRowIsLeftAlone() {
        assertThat(check("SELECT count(*) FROM connector.metric_open_orders", card(false))).isEmpty();
    }

    /** The refusal names the measures the card declares, never every column it lists. */
    @Test
    void theRefusalNamesTheMeasuresTheCardDeclares() {
        SchemaCard card = new SchemaCard("desk", List.of(new SchemaCard.Table(ONE_ROW, "Commandes en cours", List.of(
            new SchemaCard.Column("open_amount", "numeric", "open_amount"),
            new SchemaCard.Column("as_of", "timestamptz", "as_of")), null, List.of(), true, List.of("open_amount"))));

        assertThat(check("SELECT count(*) FROM connector.metric_open_orders", card))
            .contains(new ReaggregationGuard.Refusal("Commandes en cours", List.of("open_amount")));
    }

    @Test
    void noSqlOrNoCardIsLeftAlone() {
        assertThat(check(null, CARD)).isEmpty();
        assertThat(check("", CARD)).isEmpty();
        assertThat(check("   ", CARD)).isEmpty();
        assertThat(check("SELECT count(*) FROM connector.metric_open_orders", null)).isEmpty();
    }

    @Test
    void theRefusalSaysTheMetricAndItsMeasures() {
        var refusal = new ReaggregationGuard.Refusal("Commandes en cours", List.of("open_amount", "open_orders"));
        assertThat(refusal.message("en")).isEqualTo(AskSentences.metricAlreadyAggregated("en", "Commandes en cours",
            List.of("open_amount", "open_orders")));
    }
}
