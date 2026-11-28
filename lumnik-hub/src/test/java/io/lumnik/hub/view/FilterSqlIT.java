package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.sql.TemporalText;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Both forms of a filter keep the same rows: the bound one (a {@code ?} and a bound value) and the
 * inlined one (the value written in, as a DDL must). A plain table, read over the admin datasource:
 * the point is the two SELECTs, not isolation.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FilterSqlIT {

    private static final String TABLE = "connector.filter_sql_it_probe";

    private static final List<String> VIEWS = List.of(
        "connector.filter_sql_it_v_1", "connector.filter_sql_it_v_2", "connector.filter_sql_it_v_3", "connector.filter_sql_it_v_4");

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @BeforeAll
    void seed() throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            // an aborted earlier run may have left views over the table
            for (String view : VIEWS) st.execute("DROP VIEW IF EXISTS " + view);
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("CREATE TABLE " + TABLE + " (id int, name text, amount text, qty numeric, due text, at date, ratio double precision, seen timestamptz, code character(5))");
            st.execute("INSERT INTO " + TABLE + " (id, name, amount, qty, due, at, ratio, seen) VALUES "
                + "(1, '50% off', '150', 150, '2026-09-01', '2026-09-01', 0.25, '2026-09-01T00:00:00Z'), "
                + "(2, 'a_x', '50', 50.5, '2026-07-01', '2026-07-01', 0.5, '2026-07-01T00:00:00Z'), "
                + "(3, 'axx', 'n/a', 12, 'soon', '2026-08-01', 0.75, '2026-08-01T10:00:00Z'), "
                + "(4, 'a\\b', '12', 12.0, '2026-08-01', '2026-08-01', 1e-05, '2026-08-01T11:00:00Z'), "
                + "(5, 'O''Hara', '1e3', 0, '2026-08-01T10:00:00Z', '2026-01-01', 2, '2026-08-01T10:00:00Z'), "
                + "(6, 'O''Hanlon', ' 20 ', 20, '0000-00-00', '2026-08-02', 0, '2026-08-02T00:00:00Z'), "
                // near the UTC midnight of 2026-08-01, so a zone shift changes who a temporal literal keeps
                + "(11, 'tz1', null, null, null, null, null, '2026-07-31T13:00:00Z'), "
                + "(12, 'tz2', null, null, null, null, null, '2026-07-31T23:30:00Z'), "
                + "(13, 'tz3', null, null, null, null, null, '2026-08-01T00:30:00Z'), "
                + "(14, 'a\\''b', null, null, null, null, null, '2026-08-01T11:00:00Z')");
            st.execute("UPDATE " + TABLE + " SET code = 'abc' WHERE id IN (1, 2)");
        }
    }

    @AfterAll
    void drop() throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            for (String view : VIEWS) st.execute("DROP VIEW IF EXISTS " + view);
            st.execute("DROP TABLE IF EXISTS " + TABLE);
        }
    }

    static Stream<Arguments> filters() {
        return Stream.of(
            Arguments.of("name", "~", "50%", "text"),
            Arguments.of("name", "~", "_x", "text"),
            Arguments.of("name", "~", "a\\b", "text"),
            Arguments.of("name", "~", "O'H", "text"),
            Arguments.of("name", "=", "O'Hara", "text"),
            Arguments.of("name", "~", "", "text"),
            Arguments.of("code", "=", "abc ", "character"),
            Arguments.of("code", "=", "abc", "character"),
            Arguments.of("amount", ">", "12", "text"),
            Arguments.of("due", "<=", "2026-08-01", "text"),
            Arguments.of("due", "=", "2026-08-01", "text"),
            Arguments.of("qty", "=", "12", "numeric"),
            Arguments.of("qty", ">=", "20", "numeric"),
            Arguments.of("at", "<=", "2026-08-01", "date"),
            Arguments.of("at", "=", "2026-08-01", "date"),
            Arguments.of("ratio", ">=", "0.5", "double precision"),
            Arguments.of("seen", "=", "2026-08-01T10:00:00Z", "timestamptz"));
    }

    @ParameterizedTest(name = "{0} {1} {2} ({3})")
    @MethodSource("filters")
    void inlinedFilterMatchesTheBoundOne(String column, String op, String value, String pgType) throws Exception {
        ViewFilter f = new ViewFilter(column, op, value);
        String select = "SELECT id FROM " + TABLE + " WHERE ";
        List<Integer> viaBound = new ArrayList<>();
        List<Integer> viaInlined = new ArrayList<>();
        try (Connection c = adminDs.getConnection()) {
            // as real DDL runs: in a transaction, under the readers' pins
            c.setAutoCommit(false);
            FilterSql.pinForInlining(c);
            try (PreparedStatement bound = c.prepareStatement(select + FilterSql.bound(f, pgType).sql() + " ORDER BY id");
                 Statement inlined = c.createStatement()) {
                List<String> values = FilterSql.bound(f, pgType).values();
                for (int i = 0; i < values.size(); i++) bound.setString(i + 1, values.get(i));
                try (ResultSet rs = bound.executeQuery()) {
                    while (rs.next()) viaBound.add(rs.getInt(1));
                }
                try (ResultSet rs = inlined.executeQuery(select + FilterSql.inlined(f, pgType) + " ORDER BY id")) {
                    while (rs.next()) viaInlined.add(rs.getInt(1));
                }
            }
            c.rollback();
        }
        assertThat(viaInlined).isEqualTo(viaBound);
        // The seed is built so that most filters keep something: an empty pair would prove nothing.
        assertThat(viaBound).as("rows kept by the bound form").isNotEmpty();
    }

    /** The three filters of the view test: a date on a timestamptz, an instant, a pattern holding a backslash and a quote. */
    private static List<ViewFilter> viewFilters() {
        return List.of(new ViewFilter("seen", "<=", "2026-08-01"),
            new ViewFilter("seen", "=", "2026-08-01T11:00:00Z"),
            new ViewFilter("name", "~", "\\'"));
    }

    /** CREATE VIEW over {@code f} from a session that disagrees with the readers (Auckland, backslash escapes on). */
    private void createView(String view, ViewFilter f, String pgType, boolean pin) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            try {
                try (Statement st = c.createStatement()) {
                    st.execute("SET TimeZone = 'Pacific/Auckland'");
                    st.execute("SET standard_conforming_strings = off");
                }
                c.setAutoCommit(false);
                if (pin) FilterSql.pinForInlining(c);
                try (Statement st = c.createStatement()) {
                    st.execute("CREATE OR REPLACE VIEW " + view + " AS SELECT id FROM " + TABLE + " WHERE "
                        + FilterSql.inlined(f, pgType));
                }
                c.commit();
            } finally {
                // the pooled connection must not carry the foreign session on, whatever happened
                if (!c.getAutoCommit()) c.rollback();
                c.setAutoCommit(true);
                try (Statement st = c.createStatement()) {
                    st.execute("RESET TimeZone");
                    st.execute("RESET standard_conforming_strings");
                }
            }
        }
    }

    /** What a reader (UTC, in a transaction) sees: the view's ids, and the bound twin's. */
    private List<List<Integer>> readInUtc(String view, ViewFilter f, String pgType) throws Exception {
        List<Integer> viaView = new ArrayList<>();
        List<Integer> viaBound = new ArrayList<>();
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            TemporalText.utcSession(c);
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT id FROM " + view + " ORDER BY id")) {
                while (rs.next()) viaView.add(rs.getInt(1));
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + TABLE + " WHERE " + FilterSql.bound(f, pgType).sql() + " ORDER BY id")) {
                List<String> values = FilterSql.bound(f, pgType).values();
                for (int i = 0; i < values.size(); i++) ps.setString(i + 1, values.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) viaBound.add(rs.getInt(1));
                }
            }
            c.rollback();
        }
        return List.of(viaView, viaBound);
    }

    @Test
    void inlinedViewKeepsTheBoundRowsAcrossSessions() throws Exception {
        List<ViewFilter> filters = viewFilters();
        String[] types = {"timestamptz", "timestamptz", "text"};
        for (int i = 0; i < filters.size(); i++) {
            String view = VIEWS.get(i);
            createView(view, filters.get(i), types[i], true);
            List<List<Integer>> read = readInUtc(view, filters.get(i), types[i]);
            assertThat(read.get(0)).as("view of " + filters.get(i)).isEqualTo(read.get(1)).isNotEmpty();
        }
        // Control: the same date-only filter created WITHOUT the pin resolves in Auckland, so it keeps other rows.
        String control = VIEWS.get(3);
        createView(control, filters.get(0), types[0], false);
        List<List<Integer>> read = readInUtc(control, filters.get(0), types[0]);
        assertThat(read.get(0)).as("unpinned view").isNotEqualTo(read.get(1));
    }
}
