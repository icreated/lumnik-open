package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2177: the native companion keeps exactly the rows of the expression beside it. For every typed column, operator and operand — fractional,
 * out of range, scientific, dated, offset — over NULL, NaN, the infinities, a BC date and year 10000, the new rendering
 * and its oracle keep the same ids, bound and inlined. The oracle is {@link ReferenceFilterSql}, but for a date or a
 * timestamp column (#2867): there it is PostgreSQL's own comparison, infinity and the years a text shape refuses included. Under four session zones,
 * from UTC-11 to UTC+14: the companion of a date or a naive timestamp is a day wider than any of them.
 */
@QuarkusTest
class NativeFilterDifferentialIT {

    private static final String TABLE = "connector.t_nf_edge";
    private static final String[][] COLUMNS = {
        {"i2", "smallint"}, {"i4", "integer"}, {"i8", "bigint"}, {"n", "numeric(12,4)"}, {"nu", "numeric"},
        {"d", "date"}, {"t", "timestamp without time zone"}, {"tz", "timestamp with time zone"}, {"tx", "text"}};
    private static final String[] OPS = {"=", "<", "<=", ">", ">="};
    private static final String[] OPERANDS = {"0", "2", "2.5", "-0.5", "1e3", "1000", "1e30", "-1e30",
        "9223372036854775807.5", "-9223372036854775808.5", "32767.5", "2026-07-01", "2026-07-01 10:00",
        "2026-07-01T23:30+02:00", "2026-06-30T22:00Z", "2026-07-02", "9999-12-31", "0001-01-01",
        "0001-01-01T00:00+05:00", "9999-12-31T23:00-05:00"};
    private static final String[] ZONES = {"UTC", "Asia/Tokyo", "Pacific/Kiritimati", "Pacific/Pago_Pago"};

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void seed() throws Exception {
        drop();
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE " + TABLE + " (id serial, i2 int2, i4 int4, i8 int8, n numeric(12,4), nu numeric,"
                + " d date, t timestamp, tz timestamptz, tx text)");
            for (String v : new String[] {"0", "1", "-1", "2", "3", "999", "1000", "1001", "-1000", "32767", "-32768"}) {
                st.execute("INSERT INTO " + TABLE + " (i2, i4, i8, n, nu, tx) VALUES (" + v + "," + v + "," + v + "," + v + ","
                    + v + ",'" + v + "')");
            }
            for (String v : new String[] {"2147483647", "-2147483648"}) {
                st.execute("INSERT INTO " + TABLE + " (i4, i8, nu) VALUES (" + v + "," + v + "," + v + ")");
            }
            for (String v : new String[] {"9223372036854775807", "-9223372036854775808"}) {
                st.execute("INSERT INTO " + TABLE + " (i8, nu) VALUES (" + v + "," + v + ")");
            }
            for (String v : new String[] {"2.5", "-0.5", "1000.5", "0.0001"}) {
                st.execute("INSERT INTO " + TABLE + " (n, nu, tx) VALUES (" + v + "," + v + ",'" + v + "')");
            }
            for (String v : new String[] {"'NaN'", "'Infinity'", "'-Infinity'", "1e30"}) {
                st.execute("INSERT INTO " + TABLE + " (nu) VALUES (" + v + ")");
            }
            for (String day : new String[] {"2026-06-29", "2026-06-30", "2026-07-01", "2026-07-02", "2026-07-03"}) {
                for (String time : new String[] {"00:00", "10:00", "23:59"}) {
                    st.execute("INSERT INTO " + TABLE + " (d, t, tz, tx) VALUES ('" + day + "', '" + day + " " + time + "', '"
                        + day + " " + time + "+00', '" + day + " " + time + "')");
                }
            }
            st.execute("INSERT INTO " + TABLE + " (tz) VALUES ('2026-07-01 23:30+02'), ('2026-06-30 22:00+00')");
            for (String v : new String[] {"infinity", "-infinity"}) {
                st.execute("INSERT INTO " + TABLE + " (d, t, tz) VALUES ('" + v + "', '" + v + "', '" + v + "')");
            }
            st.execute("INSERT INTO " + TABLE + " (d, t, tz) VALUES ('0044-03-15 BC', '0044-03-15 10:00 BC', '0044-03-15 10:00+00 BC'),"
                + " ('10000-01-01', '10000-01-01 10:00', '10000-01-01 10:00+00')");
            st.execute("INSERT INTO " + TABLE + " (id) VALUES (DEFAULT)");   // a row of NULLs
        }
    }

    @AfterEach
    void drop() throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
        }
    }

    /**
     * Every typed column, operator and operand, bound and inlined. A zone moves only the temporal columns, so they run
     * under the four zones and the others under UTC. The inlined temporal filters also run as a metric runs them: in a
     * view created under the pinned UTC, then read in each zone.
     */
    @Test
    void the_native_companion_keeps_todays_rows_for_every_column_operator_operand_and_zone() throws Exception {
        int compared = 0;
        int matched = 0;
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                FilterSql.pinForInlining(c);
                List<String[]> views = new ArrayList<>();   // {where, new view, reference view}
                for (String[] col : COLUMNS) {
                    if (!temporal(col[1])) continue;
                    for (String op : OPS) for (String operand : OPERANDS) {
                        ViewFilter f = filter(col[0], op, operand, col[1]);
                        if (f == null) continue;
                        String name = "v_nf_" + views.size();
                        st.execute("CREATE VIEW connector." + name + " AS SELECT id FROM " + TABLE + " WHERE "
                            + FilterSql.inlined(f, col[1]));
                        st.execute("CREATE VIEW connector." + name + "_ref AS SELECT id FROM " + TABLE + " WHERE "
                            + oracle(f, col[1]));
                        views.add(new String[] {col[1] + " " + op + " " + operand, "connector." + name, "connector." + name + "_ref"});
                    }
                }
                for (String zone : ZONES) {
                    st.execute("SET LOCAL TimeZone = '" + zone + "'");
                    for (String[] col : COLUMNS) {
                        if (!zone.equals("UTC") && !temporal(col[1])) continue;
                        for (String op : OPS) for (String operand : OPERANDS) {
                            ViewFilter f = filter(col[0], op, operand, col[1]);
                            if (f == null) continue;
                            String where = zone + " " + col[1] + " " + op + " " + operand;
                            List<Integer> expected = ids(c, oracle(f, col[1]), List.of());
                            FilterSql.Bound bound = FilterSql.bound(f, col[1]);
                            assertThat(ids(c, bound.sql(), bound.values())).as("bound: %s", where).isEqualTo(expected);
                            assertThat(ids(c, FilterSql.inlined(f, col[1]), List.of()))
                                .as("inlined: %s", where).isEqualTo(expected);
                            compared++;
                            matched += expected.size();
                        }
                    }
                    for (String[] v : views) {
                        assertThat(viewIds(c, v[1])).as("view: %s %s", zone, v[0]).isEqualTo(viewIds(c, v[2]));
                    }
                }
                assertThat(views).as("temporal filters compared inside a view").hasSizeGreaterThan(100);
            } finally {
                c.rollback();
            }
        }
        assertThat(compared).as("filters compared").isGreaterThan(300);
        assertThat(matched).as("rows matched across them, so no comparison is vacuous").isGreaterThan(1000);
    }

    private static String oracle(ViewFilter f, String type) {
        return temporal(type) && f.temporalOperand()
            ? f.column() + "::timestamptz " + f.op() + " '" + f.value() + "'::timestamptz" : ReferenceFilterSql.inlined(f, type);
    }

    private static boolean temporal(String type) {
        return ColumnKind.ofType(type).temporal();
    }

    private static List<Integer> viewIds(Connection c, String view) throws Exception {
        return ids(c, "id IN (SELECT id FROM " + view + ")", List.of());
    }

    /** The filter as a View would accept it on a column of {@code type}, or null when the parser or the gate refuses it. */
    private static ViewFilter filter(String column, String op, String operand, String type) {
        ViewFilter f;
        try {
            f = new ViewFilter(column, op, operand);
        } catch (IllegalArgumentException refused) {
            return null;
        }
        if (f.ordering() && !ColumnKind.ofType(type).accepts(f.operandType())) return null;
        return f;
    }

    private static List<Integer> ids(Connection c, String where, List<String> values) throws Exception {
        List<Integer> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + TABLE + " WHERE " + where + " ORDER BY id")) {
            for (int i = 0; i < values.size(); i++) ps.setString(i + 1, values.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getInt(1));
            }
        }
        return out;
    }
}
