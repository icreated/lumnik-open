package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.ask.ReadonlyTransactionsProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2177: a filter's native companion follows the column's live type, never the card's. A card can be older than its
 * table (#1523), and a widening turns {@code bigint} into {@code numeric}: had the stale {@code bigint} card picked the
 * companion, {@code = 2.5} would be {@code FALSE} and {@code <= 2.5} would read {@code <= 2}, both losing the 2.5 row.
 */
@QuarkusTest
@TestProfile(ReadonlyTransactionsProfile.class)
class ViewStaleCardFilterIT {

    @Inject ViewDataReader reader;

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** The card still says bigint; the table was widened to numeric since. */
    private static final ResolvedView STALE = new ResolvedView("Stale", "connector.t_view_stale", List.of(
        new ResolvedView.Column("code", "Code", "text"),
        new ResolvedView.Column("amount", "Amount", "bigint"),
        new ResolvedView.Column("n", "N", "bigint"),
        new ResolvedView.Column("day", "Day", "date")));

    @BeforeEach
    void seed() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS connector.t_view_stale");
            st.execute("CREATE TABLE connector.t_view_stale (code text, amount numeric, n bigint, day date)");
            st.execute("INSERT INTO connector.t_view_stale VALUES ('XA', 2, 1, '2026-07-01'), ('XB', 2.5, 2, '2026-07-01'),"
                + " ('XC', 3, 3, '2026-07-01')");
        }
    }

    @AfterEach
    void drop() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS connector.t_view_stale");
        }
    }

    @Test
    void a_stale_whole_number_card_over_a_widened_column_keeps_every_row() {
        assertThat(codes("amount=2.5")).containsExactly("XB");
        assertThat(codes("amount<=2.5")).containsExactlyInAnyOrder("XA", "XB");
        assertThat(codes("amount>2.5")).containsExactly("XC");
    }

    /**
     * Filters binding two values ({@code n>=1}: today's and the bigint companion's), three ({@code day=…}: today's and a
     * BETWEEN's two) and one ({@code code~X}): the LIMIT and OFFSET binds still land after them all.
     */
    @Test
    void the_page_binds_land_after_every_filter_value() {
        List<ViewFilter> filters = List.of(ViewFilter.parse("n>=1"), ViewFilter.parse("day=2026-07-01"),
            ViewFilter.parse("code~X"));
        ViewDataReader.PageResult first = QuarkusTransaction.requiringNew().call(() ->
            reader.readPage(1L, STALE, filters, false, new ViewDataReader.Page(2, null)));
        assertThat(first.rows()).hasSize(2);
        assertThat(first.hasMore()).isTrue();
        ViewDataReader.PageResult second = QuarkusTransaction.requiringNew().call(() ->
            reader.readPage(1L, STALE, filters, false, new ViewDataReader.Page(2, first.next())));
        assertThat(second.rows()).hasSize(1);
        assertThat(second.hasMore()).isFalse();
    }

    private List<Object> codes(String filter) {
        List<Map<String, Object>> rows = QuarkusTransaction.requiringNew().call(() ->
            reader.read(1L, STALE, List.of(ViewFilter.parse(filter))).rows());
        rows.forEach(r -> assertThat(r.get("amount")).isInstanceOf(BigDecimal.class));
        return rows.stream().map(r -> r.get("code")).toList();
    }
}
