package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #2867: a filter finds a code a CHAR column padded, and has a contract without an end on one side of each date. */
@QuarkusTest
class FilterByValueIT {

    private static final String TABLE = "connector.t_filter_value";

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void contracts() throws Exception {
        exec("DROP TABLE IF EXISTS " + TABLE);
        exec("CREATE TABLE " + TABLE + " (id int, code text, ends timestamptz, day date)");
        exec("INSERT INTO " + TABLE + " VALUES (1, 'P-1       ', 'infinity', 'infinity'), (2, 'P-1', '2026-01-01', '2026-01-01'), "
            + "(3, 'P-10', '2026-12-31', '2026-12-31'), (4, ' P-1', '-infinity', '-infinity'), (5, 'P-1 A', NULL, NULL), "
            + "(6, 'P-2" + " ".repeat(2000) + "', NULL, NULL), (7, 'far', NULL, '300000-01-01')");
    }

    @AfterEach
    void drop() throws Exception {
        exec("DROP TABLE IF EXISTS " + TABLE);
    }

    @ParameterizedTest
    @CsvSource({
        "code=P-1, text, '1,2'",
        "code=P-10, text, 3",
        "code=P-1 A, text, 5",
        "code=P-2, text, 6",
        "code=P, text, ''",
        "ends>2026-06-01, timestamp with time zone, '1,3'",
        "ends<=2026-06-01, timestamp with time zone, '2,4'",
        "day>=2026-06-01, date, '1,3,7'",
        "day<2026-06-01, date, '2,4'",
        "day=2026-01-01, date, 2",
    })
    void a_filter_keeps_the_rows_a_reader_expects(String filter, String type, String ids) throws Exception {
        ViewFilter f = ViewFilter.parse(filter);
        FilterSql.Bound bound = FilterSql.bound(f, type, type);
        assertThat(ids(bound.sql(), bound.values())).as("a view").isEqualTo(ids);
        assertThat(ids(FilterSql.inlined(f, type), List.of())).as("a metric").isEqualTo(ids);
    }

    /** A range on the column stands beside the trimmed text, for its index to serve; {@code numeric} has none. */
    @Test
    void a_code_is_found_through_the_columns_index() throws Exception {
        exec("INSERT INTO " + TABLE + " SELECT g, 'C-' || g, NULL, NULL FROM generate_series(100, 20000) g");
        exec("CREATE INDEX ON " + TABLE + " (code)");
        exec("ANALYZE " + TABLE);
        String plan = String.join("\n", Jdbc.query(adminDs, "plan", "EXPLAIN SELECT id FROM " + TABLE + " WHERE "
            + FilterSql.inlined(new ViewFilter("code", "=", "C-777"), "text"), ps -> { }, rs -> rs.getString(1)));
        assertThat(plan).containsPattern("Index Cond: \\(\\(code >= 'C-777'");
    }

    private String ids(String where, List<String> values) {
        return String.join(",", Jdbc.query(adminDs, "ids", "SELECT id::text FROM " + TABLE + " WHERE " + where + " ORDER BY id", ps -> {
            for (int i = 0; i < values.size(); i++) ps.setString(i + 1, values.get(i));
        }, rs -> rs.getString(1)));
    }

    private void exec(String sql) throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
